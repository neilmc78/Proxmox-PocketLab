package dev.pocketlab.data

import dev.pocketlab.docker.Container
import dev.pocketlab.docker.DockerClient
import dev.pocketlab.net.UntrustedCertificateException
import dev.pocketlab.net.untrustedCert
import dev.pocketlab.proxmox.ProxmoxClient
import dev.pocketlab.proxmox.PveGuest
import dev.pocketlab.proxmox.PveNode
import dev.pocketlab.ssh.HostKeyException
import dev.pocketlab.ssh.HostStats
import dev.pocketlab.ssh.HostStatsProbe
import dev.pocketlab.ssh.SshPool
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class ClusterState(
    val nodes: List<PveNode> = emptyList(),
    val guests: List<PveGuest> = emptyList(),
    val error: String? = null,
    val untrusted: UntrustedCertificateException? = null,
    val loaded: Boolean = false,
    /** Recent tasks, newest first; empty if the token can't read them. */
    val tasks: List<dev.pocketlab.proxmox.PveTask> = emptyList(),
)

data class HostState(
    val stats: HostStats? = null,
    val containers: List<Container> = emptyList(),
    val error: String? = null,
    val dockerError: String? = null,
    /** Docker is switched on for this host but isn't installed there: offer to switch it off. */
    val dockerMissing: Boolean = false,
    val hostKey: HostKeyException? = null,
    val loaded: Boolean = false,
    /** The host asks for its password each time, so it isn't polled (no stats, no Docker). */
    val promptOnly: Boolean = false,
)

data class LabSnapshot(
    val clusters: Map<String, ClusterState> = emptyMap(),
    val hosts: Map<String, HostState> = emptyMap(),
    val updatedAt: Long = 0,
    val refreshing: Boolean = false,
    /** Cluster id → backups; refreshed every few minutes, not on every poll. */
    val backups: Map<String, BackupState> = emptyMap(),
    /** SSH host id → pending package updates; checked every half hour, not on every poll. */
    val updates: Map<String, PendingUpdates> = emptyMap(),
)

/** [count]: packages an upgrade would change (null: not an apt system). */
data class PendingUpdates(val count: Int?, val checkedAt: Long, val error: String? = null)

/** Polls every configured cluster and host. One instance for the app. */
class Lab(val store: SecureStore) {
    private val _snap = MutableStateFlow(LabSnapshot())
    val snapshot: StateFlow<LabSnapshot> = _snap.asStateFlow()
    private val mutex = Mutex()
    private val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)

    private val _runs = MutableStateFlow<Map<String, BackupRun>>(emptyMap())
    /** Guest key → backup started from this phone. */
    val backupRuns: StateFlow<Map<String, BackupRun>> = _runs.asStateFlow()
    private val _restores = MutableStateFlow<Map<String, RestoreRun>>(emptyMap())
    /** Restores started from this phone, by the guest they were started from. */
    val restoreRuns: StateFlow<Map<String, RestoreRun>> = _restores.asStateFlow()
    private val backupLoading = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    val config get() = store.config.value

    fun client(clusterId: String) = config.clusters.firstOrNull { it.id == clusterId }?.let(::ProxmoxClient)
    /** A stored SSH host, or an LXC Docker host made from one ([AppConfig.lxcDockerHosts]). */
    fun host(hostId: String) = config.allHosts().firstOrNull { it.id == hostId }
    fun docker(hostId: String) = host(hostId)?.let { DockerClient(it, config.keys) }

    /** Bumped whenever a single target is refreshed, so an older full refresh doesn't overwrite it. */
    private val versions = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private fun bump(id: String) { versions.merge(id, 1L, Long::plus) }

    /**
     * Polls everything in parallel. Each target fails on its own (SSH execs have hard deadlines and
     * HTTP calls a call timeout), so one wedged host can't hold up the rest. [wait] = true (pull to
     * refresh) waits for an in-flight poll instead of silently doing nothing.
     */
    suspend fun refresh(wait: Boolean = false) {
        if (wait) mutex.lock() else if (!mutex.tryLock()) return
        try {
            _snap.update { it.copy(refreshing = true) }
            val cfg = config
            val started = HashMap(versions)
            coroutineScope {
                val c = cfg.clusters.map { cl -> async { cl to loadCluster(cl) } }
                val h = cfg.allHosts().map { host -> async { host to loadHost(host, cfg.keys) } }
                val clusters = c.awaitAll()
                val hosts = h.awaitAll()
                _snap.update { cur ->
                    val now = config
                    // Only apply results whose target is unchanged since we started and that no
                    // single-target refresh has superseded meanwhile; drop removed targets.
                    fun fresh(id: String) = versions[id] == started[id]
                    LabSnapshot(
                        clusters = now.clusters.associate { cl ->
                            val r = clusters.firstOrNull { it.first.id == cl.id }
                            cl.id to (if (r != null && r.first == cl && fresh(cl.id)) r.second else cur.clusters[cl.id] ?: ClusterState())
                        },
                        hosts = now.allHosts().associate { ho ->
                            val r = hosts.firstOrNull { it.first.id == ho.id }
                            ho.id to (if (r != null && r.first == ho && fresh(ho.id)) r.second else cur.hosts[ho.id] ?: HostState())
                        },
                        updatedAt = System.currentTimeMillis(),
                        refreshing = false,
                        backups = cur.backups.filterKeys { id -> now.clusters.any { it.id == id } },
                        updates = cur.updates.filterKeys { id -> now.hosts.any { it.id == id } },
                    )
                }
            }
            // Backups change slowly and cost several calls per node: every few minutes is plenty.
            val now = System.currentTimeMillis()
            cfg.clusters.forEach { cl ->
                if (now - (_snap.value.backups[cl.id]?.loadedAt ?: 0) > BACKUP_REFRESH_MS) scope.launch { refreshBackups(cl.id) }
            }
            // Pending package updates: hosts that answered this round, every half hour.
            cfg.hosts.filter { h -> h.pctVmid == null && _snap.value.hosts[h.id]?.stats != null }.forEach { h ->
                if (now - (_snap.value.updates[h.id]?.checkedAt ?: 0) > UPDATES_REFRESH_MS) scope.launch { refreshUpdates(h.id) }
            }
        } finally {
            _snap.update { it.copy(refreshing = false) }
            mutex.unlock()
        }
    }

    /**
     * The quick refresh between full ones: just CPU, memory, disk and status, one Proxmox call per
     * cluster and one stats command per SSH host. Docker, tasks and backups wait for [refresh].
     * Skipped while a full refresh runs; targets that are erroring are left to it too.
     */
    suspend fun refreshLive() {
        if (!mutex.tryLock()) return
        try {
            val cfg = config
            val started = HashMap(versions)
            coroutineScope {
                val c = cfg.clusters.filter { _snap.value.clusters[it.id]?.let { st -> st.loaded && st.error == null } == true }
                    .map { cl -> async { cl to runCatching { ProxmoxClient(cl).resources() }.getOrNull() } }
                val h = cfg.hosts.filter { h -> h.pctVmid == null && _snap.value.hosts[h.id]?.let { it.loaded && it.error == null && !it.promptOnly } == true }
                    .map { host -> async { host to runCatching { HostStatsProbe.probe(host, cfg.keys) }.getOrNull() } }
                val clusters = c.awaitAll()
                val hosts = h.awaitAll()
                _snap.update { cur ->
                    fun fresh(id: String) = versions[id] == started[id]
                    cur.copy(
                        clusters = cur.clusters.mapValues { (id, st) ->
                            val r = clusters.firstOrNull { it.first.id == id }?.second
                            if (r != null && fresh(id)) st.copy(nodes = r.first, guests = r.second) else st
                        },
                        hosts = cur.hosts.mapValues { (id, st) ->
                            val r = hosts.firstOrNull { it.first.id == id }?.second
                            if (r != null && fresh(id)) st.copy(stats = r) else st
                        },
                        updatedAt = System.currentTimeMillis(),
                    )
                }
            }
        } finally {
            mutex.unlock()
        }
    }

    suspend fun refreshCluster(id: String) {
        val cl = config.clusters.firstOrNull { it.id == id } ?: return
        val st = loadCluster(cl)
        bump(id)
        _snap.update { it.copy(clusters = it.clusters + (id to st)) }
    }

    suspend fun refreshHost(id: String) {
        val h = host(id) ?: return
        val st = loadHost(h, config.keys)
        bump(id)
        _snap.update { it.copy(hosts = it.hosts + (id to st)) }
    }

    /** Re-reads one cluster's backups (skipped while a read is already running). */
    private val updatesLoading = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<String, Boolean>())

    /** Counts [hostId]'s pending package updates now. */
    suspend fun refreshUpdates(hostId: String) {
        val h = config.hosts.firstOrNull { it.id == hostId } ?: return
        if (!updatesLoading.add(hostId)) return
        try {
            val r = runCatching { SshPool.exec(h, config.keys, dev.pocketlab.ssh.PackageUpdatesProbe.SCRIPT, timeoutSec = 90) }
            val now = System.currentTimeMillis()
            val st = r.fold(
                { PendingUpdates(dev.pocketlab.ssh.PackageUpdatesProbe.parse(it.stdout), now) },
                { PendingUpdates(_snap.value.updates[hostId]?.count, now, it.message ?: it.javaClass.simpleName) })
            _snap.update { it.copy(updates = it.updates + (hostId to st)) }
        } finally { updatesLoading.remove(hostId) }
    }

    /** [refreshBackups], unless they were loaded within the last few minutes. */
    suspend fun refreshBackupsIfStale(clusterId: String) {
        if (System.currentTimeMillis() - (_snap.value.backups[clusterId]?.loadedAt ?: 0) > BACKUP_REFRESH_MS) refreshBackups(clusterId)
    }

    suspend fun refreshBackups(clusterId: String) {
        val cl = config.clusters.firstOrNull { it.id == clusterId } ?: return
        val nodes = _snap.value.clusters[clusterId]?.nodes?.filter { it.online }?.map { it.name }.orEmpty()
        if (nodes.isEmpty() || !backupLoading.add(clusterId)) return
        try {
            val st = loadBackups(ProxmoxClient(cl), nodes)
            _snap.update { it.copy(backups = it.backups + (clusterId to st)) }
        } finally { backupLoading.remove(clusterId) }
    }

    private suspend fun loadBackups(c: ProxmoxClient, nodes: List<String>): BackupState = coroutineScope {
        val perNode = nodes.map { n ->
            async { n to (runCatching { c.backupTargets(n) } to runCatching { c.backupTasks(n) }) }
        }.awaitAll()
        val targets = perNode.associate { (n, r) -> n to r.first.getOrDefault(emptyList()) }
        // A shared storage (NFS, PBS) is listed under every node: read it once.
        val reads = targets.flatMap { (n, ts) -> ts.map { n to it } }.distinctBy { (n, t) -> if (t.shared) t.name else "$n/${t.name}" }
        val files = reads.map { (n, t) -> async { runCatching { c.backups(n, t.name) } } }.awaitAll()
        val errors = perNode.mapNotNull { it.second.first.exceptionOrNull() } + files.mapNotNull { it.exceptionOrNull() }
        val backups = files.flatMap { it.getOrDefault(emptyList()) }
        val tasks = perNode.flatMap { it.second.second.getOrDefault(emptyList()) }
        BackupState(
            backups = backups.distinctBy { it.volid + "@" + it.storage }, tasks = tasks, targets = targets,
            error = if (backups.isEmpty() && tasks.isEmpty() && errors.isNotEmpty()) errors.first().message ?: errors.first().javaClass.simpleName else null,
            loadedAt = System.currentTimeMillis(),
        )
    }

    /**
     * Starts a backup now and follows it until it finishes (checked every few seconds, for up to
     * six hours), then re-reads the cluster's backups. Throws if Proxmox refuses to start it.
     */
    suspend fun startBackup(g: PveGuest, target: dev.pocketlab.proxmox.BackupTarget, mode: String) {
        val c = client(g.clusterId) ?: throw java.io.IOException("Cluster not found")
        val upid = c.backupNow(g, target, mode)
        _runs.update { it + (g.key to BackupRun(upid, g.node, target.name, System.currentTimeMillis())) }
        scope.launch {
            var exit: String? = null
            val deadline = System.currentTimeMillis() + 6 * 3_600_000L
            var misses = 0
            while (exit == null && System.currentTimeMillis() < deadline) {
                kotlinx.coroutines.delay(4_000)
                // Off the network (out of range, Tailscale off) is not a result: keep asking.
                runCatching { c.taskExit(g.node, upid) }.onSuccess { exit = it; misses = 0 }.onFailure { misses++ }
                if (misses > 450) break
            }
            _runs.update { m -> m[g.key]?.takeIf { it.upid == upid }?.let { m + (g.key to it.copy(exit = exit ?: "Lost track of it: check the task log")) } ?: m }
            refreshBackups(g.clusterId)
        }
    }

    /** Restores [b] over [g] ([replace]) or as a new guest; followed until it finishes. Returns the guest ID. */
    suspend fun startRestore(g: PveGuest, b: dev.pocketlab.proxmox.PveBackup, replace: Boolean): Int {
        val c = client(g.clusterId) ?: throw java.io.IOException("Cluster not found")
        val vmid = if (replace) g.vmid else c.nextVmid()
        val upid = c.restore(g, b, vmid, replace)
        _restores.update { it + (g.key to RestoreRun(upid, b.ctime, vmid, replace)) }
        scope.launch {
            var exit: String? = null
            val deadline = System.currentTimeMillis() + 6 * 3_600_000L
            var misses = 0
            while (exit == null && System.currentTimeMillis() < deadline) {
                kotlinx.coroutines.delay(4_000)
                runCatching { c.taskExit(g.node, upid) }.onSuccess { exit = it; misses = 0 }.onFailure { misses++ }
                if (misses > 450) break
            }
            _restores.update { m -> m[g.key]?.takeIf { it.upid == upid }?.let { m + (g.key to it.copy(exit = exit ?: "Lost track of it: check the task log")) } ?: m }
            refreshCluster(g.clusterId)
        }
        return vmid
    }

    private suspend fun loadCluster(cl: ProxmoxCluster): ClusterState = try {
        val c = ProxmoxClient(cl)
        coroutineScope {
            val tasks = async { runCatching { c.tasks() }.getOrDefault(emptyList()) }
            val (nodes, guests) = c.resources()
            ClusterState(nodes, guests, loaded = true, tasks = tasks.await())
        }
    } catch (e: Exception) {
        ClusterState(error = e.untrustedCert()?.let { "Certificate not trusted" } ?: e.message ?: e.javaClass.simpleName,
            untrusted = e.untrustedCert(), loaded = true)
    }

    private suspend fun loadHost(h: SshHost, keys: List<SshKey>): HostState {
        // A host that asks for its password each time can't be polled: it connects only when you open a shell.
        if (h.authType == SshAuthType.PROMPT && h.password == null) return HostState(loaded = true, promptOnly = true)
        // Reachability is decided by connecting, not by whether the stats script parses.
        try {
            SshPool.client(h, keys)
        } catch (e: HostKeyException) {
            return HostState(error = e.message, hostKey = e, loaded = true)
        } catch (e: Exception) {
            return HostState(error = dev.pocketlab.ssh.sshErrorMessage(e, h.address, h.port), loaded = true)
        }
        return coroutineScope {
            // An LXC Docker host shares the node's connection; its own CPU/memory come from Proxmox.
            val stats = async { if (h.pctVmid != null) null else runCatching { HostStatsProbe.probe(h, keys) }.getOrNull() }
            val docker = async {
                if (!h.dockerEnabled) emptyList<Container>() to null
                else try { DockerClient(h, keys).list() to null } catch (e: Exception) { emptyList<Container>() to e }
            }
            val (containers, dockerErr) = docker.await()
            HostState(stats.await(), containers, dockerError = dockerErr?.let { it.message ?: it.javaClass.simpleName },
                dockerMissing = dockerErr is dev.pocketlab.docker.DockerMissingException, loaded = true)
        }
    }

    fun forgetConnections() = SshPool.dropAll()

    /** Stops looking for Docker on this host: its own switch, or for an LXC reached through its node, that LXC's. */
    fun turnOffDocker(hostId: String) {
        store.update { c ->
            c.copy(
                hosts = c.hosts.map { if (it.id == hostId) it.copy(dockerEnabled = false) else it },
                lxcDocker = c.lxcDocker.filterNot { AppConfig.lxcDockerId(it.clusterId, it.vmid) == hostId },
            )
        }
        _snap.update { s -> s.copy(hosts = s.hosts[hostId]?.let { s.hosts + (hostId to it.copy(containers = emptyList(), dockerError = null, dockerMissing = false)) } ?: s.hosts) }
    }

    companion object {
        const val BACKUP_REFRESH_MS = 5 * 60_000L
        const val UPDATES_REFRESH_MS = 30 * 60_000L
    }

    /** For UI tests only. */
    internal fun setSnapshotForTest(s: LabSnapshot) { _snap.value = s }
}
