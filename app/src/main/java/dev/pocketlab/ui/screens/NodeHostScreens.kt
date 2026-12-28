package dev.pocketlab.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.pocketlab.proxmox.RrdPoint
import dev.pocketlab.ui.LocalNav
import dev.pocketlab.ui.Routes
import dev.pocketlab.ui.components.Divider
import dev.pocketlab.ui.components.ErrorCard
import dev.pocketlab.ui.components.Health
import dev.pocketlab.ui.components.KeyValueRow
import dev.pocketlab.ui.components.LabCard
import dev.pocketlab.ui.components.SectionTitle
import dev.pocketlab.ui.components.StatusLabel
import dev.pocketlab.ui.components.TimeChart
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import dev.pocketlab.ui.components.TopBar
import dev.pocketlab.ui.components.TrustDialog
import dev.pocketlab.ui.components.UsageBar
import dev.pocketlab.ui.components.bytes
import dev.pocketlab.ui.components.pct
import dev.pocketlab.ui.components.uptime
import dev.pocketlab.ui.theme.LocalTones

/**
 * Proxmox RRD history for a screen, refetched every minute (the "hour" series has one point per
 * minute) while the app is in the foreground, so the graph moves with time.
 */
@Composable
internal fun rememberLiveRrd(vararg keys: Any?, fetch: suspend () -> List<RrdPoint>?): List<RrdPoint> {
    var rrd by remember(*keys) { mutableStateOf<List<RrdPoint>>(emptyList()) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val live = dev.pocketlab.ui.LocalLivePolling.current
    LaunchedEffect(*keys) {
        if (!live) { runCatching { fetch() }.getOrNull()?.let { rrd = it }; return@LaunchedEffect }
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                runCatching { fetch() }.getOrNull()?.let { rrd = it }
                delay(60_000)
            }
        }
    }
    return rrd
}

/**
 * Times and values from [rrd] via [pick], plus the live value from the 15 s poll as the newest point
 * when it's newer than the last RRD sample, so the right-hand end tracks what's happening now.
 */
internal fun liveSeries(rrd: List<RrdPoint>, now: Long, live: Double?, pick: (RrdPoint) -> Double?): Pair<List<Long>, List<Double>> {
    val pts = rrd.mapNotNull { p -> pick(p)?.let { p.time to it } }.toMutableList()
    if (live != null && (pts.lastOrNull()?.first ?: 0) < now - 15) pts += now to live
    return pts.map { it.first } to pts.map { it.second }
}

@Composable
fun NodeScreen(clusterId: String, nodeName: String) {
    val nav = LocalNav.current
    val t = LocalTones.current
    val st = labSnapshot().clusters[clusterId]
    val node = st?.nodes?.firstOrNull { it.name == nodeName }
    val guests = st?.guests?.filter { it.node == nodeName }.orEmpty()
    val rrd = rememberLiveRrd(clusterId, nodeName) { lab.client(clusterId)?.nodeRrd(nodeName) }
    val sshHost = hostForNode(clusterId, nodeName)

    RefreshList(onRefresh = { lab.refreshCluster(clusterId) }) {
        item {
            TopBar(nodeName, onBack = { nav.popBackStack() })
            if (node == null) { Text("Loading…", color = t.textDim); return@item }
            val up = guests.count { it.running && !it.template }
            dev.pocketlab.ui.components.SummaryCard(
                title = null,
                subtitle = if (node.online) "${uptime(node.uptime)} · $up of ${guests.count { !it.template }} guests running" else "Offline",
                subtitleColor = if (node.online) t.textDim else t.bad,
                pill = if (node.online) "Online" else "Offline", pillColor = if (node.online) t.ok else t.bad,
                rings = if (!node.online) emptyList() else listOf(
                    dev.pocketlab.ui.components.Ring("CPU", node.cpu.toFloat(), "${node.maxCpu} threads"),
                    dev.pocketlab.ui.components.Ring("Memory", if (node.maxMem > 0) node.mem.toFloat() / node.maxMem else null,
                        dev.pocketlab.ui.components.usedOfTotal(node.mem, node.maxMem)),
                    dev.pocketlab.ui.components.Ring("Disk", if (node.maxDisk > 0) node.disk.toFloat() / node.maxDisk else null,
                        dev.pocketlab.ui.components.usedOfTotal(node.disk, node.maxDisk)),
                ),
            )
            if (node.online) Spacer(Modifier.height(12.dp))
            if (node.online) LabCard {
                Column(Modifier.padding(16.dp)) {
                    val now = System.currentTimeMillis() / 1000
                    val memFrac = node.mem.toDouble() / node.maxMem.coerceAtLeast(1)
                    val cpu = liveSeries(rrd, now, node.cpu) { it.cpu }
                    val mem = liveSeries(rrd, now, memFrac) { p -> p.mem?.let { m -> p.maxMem?.takeIf { it > 0 }?.let { m / it } } }
                    Text("CPU ${pct(node.cpu)}", fontWeight = FontWeight.Bold)
                    TimeChart(cpu.first, cpu.second, { pct(cpu.second[it]) }, "Last hour", Modifier.fillMaxWidth(), height = 56.dp, max = 1.0)
                    Spacer(Modifier.height(10.dp))
                    Text("Memory ${pct(memFrac)} · ${bytes(node.mem)} of ${bytes(node.maxMem)}", fontWeight = FontWeight.Bold)
                    TimeChart(mem.first, mem.second, { "${pct(mem.second[it])} · ${bytes((mem.second[it] * node.maxMem).toLong())}" },
                        "Last hour", Modifier.fillMaxWidth(), height = 56.dp, max = 1.0)
                }
            }
            Spacer(Modifier.height(12.dp))
            if (sshHost != null) Button(onClick = { openTerminal(nav, t, nodeName, sshHost) }, Modifier.fillMaxWidth()) {
                Icon(Icons.Outlined.Terminal, null); Text("  Node shell (${sshHost.username}@${sshHost.address})")
            }
            if (sshHost != null) TmuxMissingCard(sshHost)
            if (sshHost != null) PackageUpdatesCard(sshHost)
            if (sshHost == null) OutlinedButton(onClick = { nav.navigate(Routes.editHost()) }, Modifier.fillMaxWidth()) {
                Text("Add an SSH host for this node to get a shell")
            }
        }
        item {
            SectionTitle("Guests")
            LabCard {
                if (guests.isEmpty()) Text("No VMs or containers.", Modifier.padding(16.dp), color = t.textDim)
                guests.forEachIndexed { i, g ->
                    if (i > 0) Divider()
                    WorkloadRow(g.name, "${g.type.label} ${g.vmid}" + g.tags.joinToString("") { " · $it" },
                        guestMetrics(g),
                        g.health(), g.statusText()) { nav.navigate(Routes.guest(clusterId, nodeName, g.type.api, g.vmid)) }
                }
            }
        }
        if (node != null && (node.maxDisk > 0 || node.storages.isNotEmpty())) item {
            SectionTitle("Storage")
            LabCard {
                var first = true
                // "local" is usually a folder on the root disk: same numbers, so the root disk row would repeat it.
                val rootIsStorage = node.storages.any { it.total == node.maxDisk && it.used == node.disk }
                if (node.maxDisk > 0 && !rootIsStorage) {
                    StorageRow("Root disk", "Node's own filesystem", node.disk, node.maxDisk)
                    first = false
                }
                node.storages.forEach { s ->
                    if (!first) Divider()
                    first = false
                    StorageRow(s.name, listOfNotNull(s.type.ifBlank { null }, "shared".takeIf { s.shared }, "unavailable".takeIf { !s.available }).joinToString(" · "),
                        s.used, s.total.takeIf { s.available } ?: 0)
                }
            }
        }
    }
}

/** Name and type on the left, "used of total" and a bar on the right; turns warning at 90%. */
@Composable
private fun StorageRow(name: String, detail: String, used: Long, total: Long) {
    val t = LocalTones.current
    Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(name, fontWeight = FontWeight.SemiBold)
                if (detail.isNotBlank()) Text(detail, color = t.textDim, style = MaterialTheme.typography.bodySmall)
            }
            if (total > 0) Text("${bytes(used)} of ${bytes(total)} · ${pct(used.toDouble() / total)}",
                color = if (used.toDouble() / total >= DISK_WARN) t.warn else t.textDim, style = MaterialTheme.typography.bodyMedium)
        }
        if (total > 0) { Spacer(Modifier.height(8.dp)); UsageBar((used.toDouble() / total).toFloat(), Modifier.fillMaxWidth()) }
    }
}

@Composable
fun HostScreen(hostId: String) {
    val nav = LocalNav.current
    val t = LocalTones.current
    val host = labConfig().hosts.firstOrNull { it.id == hostId }
    val st = labSnapshot().hosts[hostId]
    LaunchedEffect(hostId) { if (st == null) lab.refreshHost(hostId) }
    if (host == null) { TopBar("Host", onBack = { nav.popBackStack() }); return }

    RefreshList(onRefresh = { lab.refreshHost(hostId) }) {
        item {
            TopBar(host.name, onBack = { nav.popBackStack() }) {
                IconButton(onClick = { nav.navigate(Routes.editHost(hostId)) }) { Icon(Icons.Outlined.Edit, "Edit") }
            }
            val (pill, pillColor) = when {
                st == null || !st.loaded -> "Connecting…" to t.textDim
                st.error != null -> "Unreachable" to t.bad
                else -> "Connected" to t.ok
            }
            val stats = st?.stats
            dev.pocketlab.ui.components.SummaryCard(
                title = null,
                subtitle = "${host.username}@${host.address}:${host.port}",
                extra = listOfNotNull(stats?.uptimeSec?.let { uptime(it) }, stats?.load?.let { "load $it" }).joinToString(" · ").ifBlank { null },
                pill = pill, pillColor = pillColor,
                rings = if (stats == null) emptyList() else listOf(
                    dev.pocketlab.ui.components.Ring("CPU", stats.cpu?.toFloat(), stats.load?.let { "load ${it.substringBefore(' ')}" } ?: "now"),
                    dev.pocketlab.ui.components.Ring("Memory", stats.memFraction?.toFloat(),
                        if (stats.memUsed != null && stats.memTotal != null) dev.pocketlab.ui.components.usedOfTotal(stats.memUsed, stats.memTotal) else "–"),
                ),
            )
            Spacer(Modifier.height(4.dp))
            st?.hostKey?.let { hk ->
                var show by remember { mutableStateOf(false) }
                ErrorCard(if (hk.mismatch) "Host key changed!" else "Host key not trusted yet", "Review" to { show = true })
                if (show) TrustDialog(if (hk.mismatch) "Host key changed" else "Trust host key?", "${host.address} presents:", hk.fingerprint, hk.mismatch,
                    onTrust = {
                        lab.store.update { c -> c.copy(hosts = c.hosts.map { if (it.id == hostId) it.copy(hostKeyFingerprint = hk.fingerprint) else it }) }
                        lab.forgetConnections()
                    }, onDismiss = { show = false })
            }
            if (st?.error != null && st.hostKey == null) ErrorCard(st.error)
            Spacer(Modifier.height(12.dp))
            Button(onClick = { openTerminal(nav, t, host.name, host) }, Modifier.fillMaxWidth()) { Icon(Icons.Outlined.Terminal, null); Text("  Open terminal") }
            TmuxMissingCard(host)
            PackageUpdatesCard(host)
        }
        if (host.dockerEnabled) item {
            SectionTitle("Containers")
            st?.dockerError?.let { ErrorCard(it, if (st.dockerMissing) "Turn off" to { lab.turnOffDocker(hostId) } else null) }
            val cs = st?.containers.orEmpty()
            LabCard {
                if (cs.isEmpty()) Text(if (st?.dockerError != null) "Docker unavailable." else "No containers.", Modifier.padding(16.dp), color = t.textDim)
                cs.forEachIndexed { i, c ->
                    if (i > 0) Divider()
                    WorkloadRow(c.name, listOfNotNull("Container ${c.shortId}", c.composeProject?.let { "$it / ${c.composeService}" }).joinToString(" · "),
                        c.image, c.healthState(), c.statusText()) { nav.navigate(Routes.container(hostId, c.id)) }
                }
            }
        }
    }
}

/**
 * Installs tmux on SSH hosts, outside any screen, so leaving the page doesn't cut off apt halfway.
 * [state]: host id → null while installing, or the failure text.
 */
object TmuxInstall {
    private val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)
    val state = kotlinx.coroutines.flow.MutableStateFlow<Map<String, String?>>(emptyMap())

    fun start(host: dev.pocketlab.data.SshHost, onDone: suspend (Boolean) -> Unit) {
        if (state.value.containsKey(host.id) && state.value[host.id] == null) return
        state.value = state.value + (host.id to null)
        scope.launch {
            val root = host.username == "root"
            val r = runCatching { dev.pocketlab.ssh.SshPool.exec(host, lab.config.keys, dev.pocketlab.ssh.Tmux.installCommand(root), timeoutSec = 300) }
            val ok = r.getOrNull()?.exit == 0
            if (ok) {
                runCatching { lab.refreshHost(host.id) }
                state.value = state.value - host.id
            } else {
                val why = r.exceptionOrNull()?.message
                    ?: r.getOrNull()?.let { (it.stderr.ifBlank { it.stdout }).lines().filter { l -> l.isNotBlank() }.takeLast(3).joinToString("\n") }
                state.value = state.value + (host.id to "Couldn't install it" + (why?.takeIf { it.isNotBlank() }?.let { ": $it" } ?: ".") +
                    (if (root) " Or run on the host: apt install tmux" else " A non-root user needs passwordless sudo, or run: sudo apt install tmux"))
            }
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { runCatching { onDone(ok) } }
        }
    }
}

/**
 * "tmux isn't on this host", with a button that installs it over SSH. Shown only when keeping
 * sessions with tmux is on and the last stats check found it missing.
 */
@Composable
internal fun TmuxMissingCard(host: dev.pocketlab.data.SshHost) {
    val t = LocalTones.current
    val snackbar = dev.pocketlab.ui.LocalSnackbar.current
    val cfg = labConfig()
    val missing = labSnapshot().hosts[host.id]?.stats?.tmux == false
    val installs by TmuxInstall.state.collectAsState()
    val busy = installs.containsKey(host.id) && installs[host.id] == null
    val failed = installs[host.id]
    if (!cfg.useTmux || (!missing && !busy && failed == null)) return
    Spacer(Modifier.height(12.dp))
    LabCard {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("tmux isn't installed", fontWeight = FontWeight.SemiBold)
            Text("Without it, a terminal on ${host.name} (and any LXC or VM console opened through it) ends when the connection drops. " +
                "With it, Reconnect picks up where you were.",
                color = t.textDim, style = MaterialTheme.typography.bodySmall)
            failed?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            Button(enabled = !busy, onClick = {
                TmuxInstall.start(host) { ok -> if (ok) snackbar.showSnackbar("tmux installed on ${host.name}") }
            }) { Text(if (busy) "Installing…" else "Install tmux") }
        }
    }
}

/**
 * "14 updates available" for an SSH host (a Proxmox node's own, for the node page), with a button
 * that runs the upgrade in a terminal, where apt shows what changes and asks first. Nothing shown
 * when it's up to date or not an apt system.
 */
@Composable
internal fun PackageUpdatesCard(host: dev.pocketlab.data.SshHost) {
    val nav = LocalNav.current
    val t = LocalTones.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val u = labSnapshot().updates[host.id] ?: return
    val n = u.count ?: return
    if (n <= 0) return
    Spacer(Modifier.height(12.dp))
    LabCard {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(if (n == 1) "1 update available" else "$n updates available", fontWeight = FontWeight.SemiBold)
            Text("Packages apt would upgrade on ${host.name}, as of its last package list refresh · checked ${updatesAgo(u.checkedAt)}",
                color = t.textDim, style = MaterialTheme.typography.bodySmall)
            u.error?.let { Text("Last check failed: $it", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { scope.launch { lab.refreshUpdates(host.id) } }) { Text("Check again") }
                Button(onClick = {
                    openTerminal(nav, t, "${host.name} upgrade", host,
                        dev.pocketlab.ssh.PackageUpdatesProbe.upgradeCommand(root = host.username == "root"))
                }) { Text("Upgrade in terminal") }
            }
        }
    }
}

private fun updatesAgo(at: Long): String {
    val min = ((System.currentTimeMillis() - at) / 60_000).coerceAtLeast(0)
    return when { min < 1 -> "just now"; min < 60 -> "$min min ago"; else -> "${min / 60} h ago" }
}
