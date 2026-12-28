package dev.pocketlab.proxmox

import dev.pocketlab.data.ProxmoxCluster
import dev.pocketlab.net.HttpClients
import dev.pocketlab.net.untrustedCert
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import java.io.IOException
import java.net.URLEncoder

enum class GuestType(val api: String, val label: String) { QEMU("qemu", "VM"), LXC("lxc", "LXC") }

data class PveNode(
    val clusterId: String,
    val name: String,
    val online: Boolean,
    val cpu: Double,
    val maxCpu: Int,
    val mem: Long,
    val maxMem: Long,
    val uptime: Long,
    /** The node's root filesystem. */
    val disk: Long = 0,
    val maxDisk: Long = 0,
    /** Storages this node sees (needs Datastore.Audit, which PVEAuditor has); empty without it. */
    val storages: List<PveStorage> = emptyList(),
)

/** One storage as seen from one node: local-lvm, an NFS share (shared = true, listed on each node), … */
data class PveStorage(
    val name: String,
    val node: String,
    val type: String,
    val used: Long,
    val total: Long,
    val shared: Boolean,
    val available: Boolean,
) {
    val fraction: Double? get() = if (available && total > 0) used.toDouble() / total else null
}

data class PveGuest(
    val clusterId: String,
    val node: String,
    val type: GuestType,
    val vmid: Int,
    val name: String,
    val status: String,
    val cpu: Double,
    val maxCpu: Int,
    val mem: Long,
    val maxMem: Long,
    val uptime: Long,
    val tags: List<String>,
    val template: Boolean,
    /** Bytes used / size of the root disk. Proxmox reports usage for running LXCs only: a VM's is always 0. */
    val disk: Long = 0,
    val maxDisk: Long = 0,
) {
    val running get() = status == "running"
    /** Root disk usage, when Proxmox knows it (running LXCs). */
    val diskFraction: Double? get() = if (type == GuestType.LXC && running && maxDisk > 0) disk.toDouble() / maxDisk else null
    val key get() = "$clusterId/$node/${type.api}/$vmid"
}

data class RrdPoint(val time: Long, val cpu: Double?, val mem: Double?, val maxMem: Double?)
data class Snapshot(val name: String, val description: String, val time: Long?, val parent: String?)

/** One Proxmox task (start, backup, snapshot, console, …) from the cluster's task list. */
data class PveTask(
    val clusterId: String,
    val node: String,
    val upid: String,
    val type: String,
    /** What it acted on: usually a VMID, sometimes a storage or service name; null for node-wide tasks. */
    val id: String?,
    val user: String,
    /** Unix seconds. */
    val start: Long,
    val end: Long,
    /** "OK", "WARNINGS: n", an error, or null while running. */
    val status: String?,
) {
    val running get() = status == null || end == 0L
    val ok get() = status == "OK" || status?.startsWith("WARNINGS") == true
    val failed get() = !running && !ok
    val vmid get() = id?.toIntOrNull()
}

/** A backup file (vzdump archive, or a snapshot on Proxmox Backup Server). */
data class PveBackup(
    val vmid: Int,
    val node: String,
    val storage: String,
    val volid: String,
    /** Unix seconds. */
    val ctime: Long,
    val size: Long,
    val notes: String? = null,
    /** PBS verification: true ok, false failed, null not verified. */
    val verified: Boolean? = null,
    val protected: Boolean = false,
)

/** One vzdump task: a single guest's (vmid set) or a whole job's (vmid null, several guests). */
data class PveBackupTask(
    val node: String,
    val vmid: Int?,
    val upid: String,
    /** Unix seconds. */
    val start: Long,
    val end: Long,
    /** "OK", "WARNINGS: n", an error message, or null while it runs. */
    val status: String?,
) {
    val running get() = status == null || end == 0L
    val ok get() = status == "OK" || status?.startsWith("WARNINGS") == true
    val failed get() = !running && !ok
}

/** A storage a node can write backups to. */
data class BackupTarget(val name: String, val type: String, val shared: Boolean)

class PveException(val status: Int, message: String) : IOException(message)

class ProxmoxClient(private val cluster: ProxmoxCluster) {
    private val http = HttpClients.forPin(cluster.pinnedCertSha256)
    private val json = Json { ignoreUnknownKeys = true }
    /** For the first of two addresses: give up on it quickly so the away address isn't kept waiting. */
    private val fastHttp by lazy { http.newBuilder().connectTimeout(dev.pocketlab.net.Reach.FAST_CONNECT_MS.toLong(), java.util.concurrent.TimeUnit.MILLISECONDS).build() }

    private fun auth(b: Request.Builder) =
        b.header("Authorization", "PVEAPIToken=${cluster.tokenId}=${cluster.tokenSecret}")

    /**
     * Home address first, or the away one if that answered last. Moves on only when the request
     * never reached Proxmox (or, with a pinned certificate, a different server answered), so an
     * action is never sent twice.
     */
    private suspend fun call(method: String, path: String, form: Map<String, String> = emptyMap()): JsonElement =
        withContext(Dispatchers.IO) {
            val tries = dev.pocketlab.net.Reach.order(cluster.id, cluster.baseUrl, cluster.awayUrl?.trim()?.takeIf { it.isNotEmpty() })
            var lastError: Exception? = null
            for ((i, attempt) in tries.withIndex()) {
                val (baseUrl, viaAway) = attempt
                val last = i == tries.lastIndex
                try {
                    val r = callAt(if (last) http else fastHttp, baseUrl, method, path, form)
                    if (tries.size > 1) dev.pocketlab.net.Reach.answered(cluster.id, viaAway)
                    return@withContext r
                } catch (e: PveException) {
                    throw e                                             // Proxmox answered
                } catch (e: java.io.IOException) {
                    val wrongServer = cluster.pinnedCertSha256 != null && e.untrustedCert() != null
                    if (last || !(dev.pocketlab.net.Reach.unreachable(e) || wrongServer)) throw e
                    lastError = e
                }
            }
            throw lastError ?: java.io.IOException("No address to connect to")
        }

    private fun callAt(client: okhttp3.OkHttpClient, baseUrl: String, method: String, path: String, form: Map<String, String>): JsonElement {
            val url = (baseUrl.trimEnd('/') + "/api2/json" + path).toHttpUrl()
            val rb = auth(Request.Builder().url(url))
            when (method) {
                "GET" -> rb.get()
                else -> rb.method(method, FormBody.Builder().apply { form.forEach { (k, v) -> add(k, v) } }.build())
            }
            return client.newCall(rb.build()).execute().use { resp ->
                val body = resp.body.string()
                if (!resp.isSuccessful) {
                    val msg = when (resp.code) {
                        401 -> "Authentication failed: check the API token ID and secret"
                        403 -> "Permission denied: the token lacks rights for this (${resp.message})"
                        else -> "HTTP ${resp.code}: ${resp.message}"
                    }
                    throw PveException(resp.code, msg)
                }
                json.parseToJsonElement(body).jsonObject["data"] ?: JsonNull
            }
        }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    suspend fun version(): String =
        call("GET", "/version").jsonObject.str("version") ?: "?"

    suspend fun resources(): Pair<List<PveNode>, List<PveGuest>> {
        val arr = call("GET", "/cluster/resources").jsonArray
        val nodes = mutableListOf<PveNode>()
        val guests = mutableListOf<PveGuest>()
        val storages = mutableListOf<PveStorage>()
        for (e in arr) {
            val o = e.jsonObject
            when (o.str("type")) {
                "node" -> nodes += PveNode(
                    clusterId = cluster.id,
                    name = o.str("node") ?: "?",
                    online = o.str("status") == "online",
                    cpu = o.dbl("cpu"), maxCpu = o.lng("maxcpu").toInt(),
                    mem = o.lng("mem"), maxMem = o.lng("maxmem"), uptime = o.lng("uptime"),
                    disk = o.lng("disk"), maxDisk = o.lng("maxdisk"),
                )
                "storage" -> storages += PveStorage(
                    name = o.str("storage") ?: "?",
                    node = o.str("node") ?: "?",
                    type = o.str("plugintype") ?: "",
                    used = o.lng("disk"), total = o.lng("maxdisk"),
                    shared = o.lng("shared") == 1L,
                    available = o.str("status") == "available",
                )
                "qemu", "lxc" -> guests += PveGuest(
                    clusterId = cluster.id,
                    node = o.str("node") ?: "?",
                    type = if (o.str("type") == "qemu") GuestType.QEMU else GuestType.LXC,
                    vmid = o.lng("vmid").toInt(),
                    name = o.str("name") ?: "#${o.lng("vmid")}",
                    status = o.str("status") ?: "unknown",
                    cpu = o.dbl("cpu"), maxCpu = o.lng("maxcpu").toInt(),
                    mem = o.lng("mem"), maxMem = o.lng("maxmem"), uptime = o.lng("uptime"),
                    tags = o.str("tags")?.split(';', ',', ' ')?.filter { it.isNotBlank() } ?: emptyList(),
                    template = o.lng("template") == 1L,
                    disk = o.lng("disk"), maxDisk = o.lng("maxdisk"),
                )
            }
        }
        val byNode = storages.sortedBy { it.name }.groupBy { it.node }
        return nodes.map { it.copy(storages = byNode[it.name].orEmpty()) }.sortedBy { it.name } to guests.sortedWith(compareBy({ it.node }, { it.vmid }))
    }

    private fun gp(g: PveGuest) = "/nodes/${enc(g.node)}/${g.type.api}/${g.vmid}"

    suspend fun config(g: PveGuest): Map<String, String> =
        call("GET", "${gp(g)}/config").jsonObject
            .mapValues { (_, v) -> (v as? JsonPrimitive)?.contentOrNull ?: v.toString() }

    /**
     * /cluster/resources reports a paused VM as "running"; only status/current's qmpstatus tells.
     * Returns the guest with status "paused" when QEMU is paused or suspended.
     */
    suspend fun withLiveStatus(g: PveGuest): PveGuest {
        if (g.type != GuestType.QEMU || !g.running) return g
        val qmp = call("GET", "${gp(g)}/status/current").jsonObject.str("qmpstatus")
        return if (qmp == "paused" || qmp == "suspended") g.copy(status = "paused") else g
    }

    suspend fun rrd(g: PveGuest): List<RrdPoint> =
        call("GET", "${gp(g)}/rrddata?timeframe=hour&cf=AVERAGE").jsonArray.map {
            val o = it.jsonObject
            RrdPoint(o.lng("time"), o.dblOrNull("cpu"), o.dblOrNull("mem"), o.dblOrNull("maxmem"))
        }

    suspend fun nodeRrd(node: String): List<RrdPoint> =
        call("GET", "/nodes/${enc(node)}/rrddata?timeframe=hour&cf=AVERAGE").jsonArray.map {
            val o = it.jsonObject
            RrdPoint(o.lng("time"), o.dblOrNull("cpu"), o.dblOrNull("memused"), o.dblOrNull("memtotal"))
        }

    /** Starts a power action and waits for its task to finish. Returns the task's exit status. */
    suspend fun power(g: PveGuest, action: String): String {
        val upid = call("POST", "${gp(g)}/status/$action").jsonPrimitive()
        return waitTask(g.node, upid)
    }

    suspend fun snapshots(g: PveGuest): List<Snapshot> =
        call("GET", "${gp(g)}/snapshot").jsonArray.map {
            val o = it.jsonObject
            Snapshot(o.str("name") ?: "?", o.str("description") ?: "", o.lng("snaptime").takeIf { t -> t > 0 }, o.str("parent"))
        }.filter { it.name != "current" }.sortedByDescending { it.time ?: 0 }

    suspend fun createSnapshot(g: PveGuest, name: String, description: String, withRam: Boolean): String {
        val form = buildMap {
            put("snapname", name)
            if (description.isNotBlank()) put("description", description)
            if (g.type == GuestType.QEMU && withRam) put("vmstate", "1")
        }
        val upid = call("POST", "${gp(g)}/snapshot", form).jsonPrimitive()
        return waitTask(g.node, upid)
    }

    suspend fun rollback(g: PveGuest, snap: String): String {
        val upid = call("POST", "${gp(g)}/snapshot/${enc(snap)}/rollback").jsonPrimitive()
        return waitTask(g.node, upid)
    }

    /** Recent tasks across the cluster, newest first (Proxmox keeps the last few hundred here). */
    suspend fun tasks(): List<PveTask> =
        call("GET", "/cluster/tasks").jsonArray.map { it.jsonObject }.map { o ->
            PveTask(cluster.id, o.str("node") ?: "?", o.str("upid") ?: "?", o.str("type") ?: "?", o.str("id")?.takeIf { it.isNotBlank() },
                o.str("user") ?: "", o.lng("starttime"), o.lng("endtime"), o.str("status")?.takeIf { it.isNotBlank() && it != "running" })
        }.sortedByDescending { it.start }

    /** A task's log lines (up to [limit]), and whether it has finished. */
    suspend fun taskLog(node: String, upid: String, limit: Int = 5_000): Pair<List<String>, Boolean> {
        val lines = call("GET", "/nodes/${enc(node)}/tasks/${enc(upid)}/log?start=0&limit=$limit").jsonArray
            .map { it.jsonObject.str("t") ?: "" }
        val st = call("GET", "/nodes/${enc(node)}/tasks/${enc(upid)}/status").jsonObject
        return lines to (st.str("status") == "stopped")
    }

    /** Storages on [node] that hold backups and are active. */
    suspend fun backupTargets(node: String): List<BackupTarget> =
        call("GET", "/nodes/${enc(node)}/storage?content=backup&enabled=1").jsonArray.map { it.jsonObject }
            .filter { it.lng("active") == 1L }
            .map { BackupTarget(it.str("storage") ?: "?", it.str("type") ?: "", it.lng("shared") == 1L) }
            .sortedBy { it.name }

    suspend fun backups(node: String, storage: String): List<PveBackup> =
        call("GET", "/nodes/${enc(node)}/storage/${enc(storage)}/content?content=backup").jsonArray.map { it.jsonObject }
            .filter { it.lng("vmid") > 0 }
            .map { o ->
                PveBackup(
                    vmid = o.lng("vmid").toInt(), node = node, storage = storage, volid = o.str("volid") ?: "?",
                    ctime = o.lng("ctime"), size = o.lng("size"), notes = o.str("notes")?.takeIf { it.isNotBlank() },
                    verified = (o["verification"] as? JsonObject)?.str("state")?.let { it == "ok" },
                    protected = o.lng("protected") == 1L,
                )
            }

    /** Recent vzdump tasks on [node], newest first, running ones included. */
    suspend fun backupTasks(node: String, limit: Int = 200): List<PveBackupTask> =
        call("GET", "/nodes/${enc(node)}/tasks?typefilter=vzdump&source=all&limit=$limit").jsonArray.map { it.jsonObject }
            .map { o ->
                PveBackupTask(node, o.str("id")?.toIntOrNull(), o.str("upid") ?: "?", o.lng("starttime"), o.lng("endtime"),
                    o.str("status")?.takeIf { it.isNotBlank() && it != "running" })
            }
            .sortedByDescending { it.start }

    /**
     * Starts a backup of one guest and returns its task id without waiting: backups take minutes.
     * [mode]: snapshot (no downtime), suspend or stop.
     */
    suspend fun backupNow(g: PveGuest, target: BackupTarget, mode: String): String {
        val form = buildMap {
            put("vmid", g.vmid.toString())
            put("storage", target.name)
            put("mode", mode)
            if (target.type != "pbs") put("compress", "zstd")
            put("notes-template", "{{guestname}} (Pocketlab)")
        }
        return call("POST", "/nodes/${enc(g.node)}/vzdump", form).jsonPrimitive()
    }

    /** The lowest unused guest ID in the cluster. */
    suspend fun nextVmid(): Int = call("GET", "/cluster/nextid").jsonPrimitive().trim('"').toInt()

    /**
     * Restores [b] onto [g]'s node: over [g] itself ([replace], Proxmox refuses while it runs), or as a
     * new guest [vmid] with fresh MAC addresses. Disks go back to the storages they were on. Returns the
     * task's UPID. The restored guest is not started.
     */
    suspend fun restore(g: PveGuest, b: PveBackup, vmid: Int, replace: Boolean): String =
        call("POST", "/nodes/${enc(g.node)}/${g.type.api}", restoreForm(g.type, b.volid, vmid, replace)).jsonPrimitive()

    /** A task's state: null while it runs, else its exit status ("OK", or the error). */
    suspend fun taskExit(node: String, upid: String): String? {
        val st = call("GET", "/nodes/${enc(node)}/tasks/${enc(upid)}/status").jsonObject
        return if (st.str("status") == "stopped") st.str("exitstatus") ?: "unknown" else null
    }

    private suspend fun waitTask(node: String, upid: String): String {
        repeat(240) {
            val st = call("GET", "/nodes/${enc(node)}/tasks/${enc(upid)}/status").jsonObject
            if (st.str("status") == "stopped") return st.str("exitstatus") ?: "unknown"
            delay(500)
        }
        return "still running (check Proxmox task log)"
    }

    private fun JsonElement.jsonPrimitive(): String = (this as? JsonPrimitive)?.contentOrNull ?: toString()
}

private fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.contentOrNull
private fun JsonObject.dbl(k: String): Double = dblOrNull(k) ?: 0.0
private fun JsonObject.dblOrNull(k: String): Double? = (this[k] as? JsonPrimitive)?.doubleOrNull
private fun JsonObject.lng(k: String): Long = (this[k] as? JsonPrimitive)?.let { it.longOrNull ?: it.doubleOrNull?.toLong() } ?: 0L
@Suppress("unused") private fun JsonElement.arr(): JsonArray = jsonArray

/** The create-call form that restores [volid] (VMs take it as archive, containers as ostemplate + restore). */
internal fun restoreForm(type: GuestType, volid: String, vmid: Int, replace: Boolean): Map<String, String> = buildMap {
    put("vmid", vmid.toString())
    if (type == GuestType.LXC) { put("ostemplate", volid); put("restore", "1") } else put("archive", volid)
    if (replace) put("force", "1") else put("unique", "1")
}
