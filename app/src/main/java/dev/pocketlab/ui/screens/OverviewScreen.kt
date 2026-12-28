package dev.pocketlab.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.outlined.HelpOutline
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.MonitorHeart
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.pocketlab.ui.LocalNav
import dev.pocketlab.ui.Routes
import dev.pocketlab.ui.components.bytes
import dev.pocketlab.ui.components.pct
import dev.pocketlab.ui.components.Divider
import dev.pocketlab.ui.components.Health
import dev.pocketlab.ui.components.LabCard
import dev.pocketlab.ui.components.Metric
import dev.pocketlab.ui.components.NavRow
import dev.pocketlab.ui.components.SectionTitle
import dev.pocketlab.ui.components.Sheet
import dev.pocketlab.ui.components.StatusLabel
import dev.pocketlab.ui.components.ago
import dev.pocketlab.ui.components.color
import dev.pocketlab.ui.components.DashHeader
import dev.pocketlab.ui.components.DotRow
import dev.pocketlab.ui.components.MachineCard
import dev.pocketlab.ui.components.Pill
import dev.pocketlab.ui.components.Ring
import dev.pocketlab.ui.components.SummaryCard
import dev.pocketlab.ui.components.uptime
import dev.pocketlab.ui.components.usedOfTotal
import dev.pocketlab.ui.theme.LocalTones

private data class Attention(val title: String, val detail: String, val health: Health, val route: String)

@Composable
fun OverviewScreen() {
    val nav = LocalNav.current
    val snap = labSnapshot()
    val cfg = labConfig()
    val t = LocalTones.current
    var addSheet by remember { mutableStateOf(false) }

    val allNodes = snap.clusters.values.flatMap { it.nodes }
    val guests = snap.clusters.values.flatMap { it.guests }.filter { !it.template }
    val containers = snap.hosts.values.flatMap { it.containers }
    val reporting = allNodes.count { it.online } + snap.hosts.values.count { it.stats != null }
    val totalHosts = allNodes.size + cfg.hosts.size
    val running = guests.count { it.running } + containers.count { it.running }

    val updates by dev.pocketlab.data.Updates.state.collectAsState()
    val uri = androidx.compose.ui.platform.LocalUriHandler.current
    val attention = buildList {
        cfg.clusters.forEach { cl ->
            val st = snap.clusters[cl.id]
            if (st?.error != null) add(Attention(cl.name, st.error, Health.BAD, Routes.editCluster(cl.id)))
            st?.nodes?.filter { !it.online }?.forEach { add(Attention(it.name, "Node offline", Health.BAD, Routes.node(cl.id, it.name))) }
            st?.nodes?.filter { it.online && it.maxMem > 0 && it.mem.toDouble() / it.maxMem > 0.92 }
                ?.forEach { add(Attention(it.name, "Memory above 92%", Health.WARN, Routes.node(cl.id, it.name))) }
            // Storage counted once even when shared (an NFS share is listed under every node).
            st?.nodes?.filter { it.online }?.flatMap { n -> n.storages.map { n.name to it } }?.distinctBy { (n, s) -> if (s.shared) s.name else "$n/${s.name}" }
                ?.filter { (_, s) -> (s.fraction ?: 0.0) >= DISK_WARN }
                ?.forEach { (n, s) -> add(Attention(s.name, "Storage ${pct(s.fraction!!)} full · ${bytes(s.used)} of ${bytes(s.total)}", Health.WARN, Routes.node(cl.id, n))) }
            snap.backups[cl.id]?.let { b ->
                dev.pocketlab.data.BackupRules.problems(b, st?.guests.orEmpty(), System.currentTimeMillis() / 1000).forEach { p ->
                    add(Attention(p.guest?.name ?: p.node, p.text, if (p.failed) Health.BAD else Health.WARN,
                        p.guest?.let { Routes.guest(cl.id, it.node, it.type.api, it.vmid) } ?: Routes.node(cl.id, p.node)))
                }
            }
            st?.guests?.filter { (it.diskFraction ?: 0.0) >= DISK_WARN }?.forEach {
                add(Attention(it.name, "Disk ${pct(it.diskFraction!!)} full · ${bytes(it.disk)} of ${bytes(it.maxDisk)}", Health.WARN, Routes.guest(cl.id, it.node, it.type.api, it.vmid)))
            }
        }
        cfg.allHosts().forEach { h ->
            val st = snap.hosts[h.id]
            // LXC Docker hosts have no host page of their own: their problems open Workloads → Docker.
            val page = if (h.pctVmid != null) Routes.workloads("Docker") else Routes.host(h.id)
            if (st?.error != null) add(Attention(h.name, st.error, Health.BAD, page))
            else if (st?.dockerMissing == true) add(Attention(h.name, "Docker isn't installed: open to turn it off", Health.WARN, page))
            else if (st?.dockerError != null) add(Attention(h.name, "Docker: ${st.dockerError}", Health.WARN, page))
            st?.containers?.filter { it.healthState() == Health.BAD }?.forEach {
                add(Attention(it.name, it.status, Health.BAD, Routes.container(h.id, it.id)))
            }
        }
    }

    RefreshList {
        item {
            Row(Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.Dns, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(30.dp))
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text("Pocketlab", fontSize = 26.sp, fontWeight = FontWeight.SemiBold)
                    Text(
                        if (totalHosts == 0) "Nothing connected yet" else "$reporting of $totalHosts hosts reporting · ${ago(snap.updatedAt)}",
                        color = t.textDim, style = MaterialTheme.typography.bodySmall,
                    )
                }
                FilledTonalIconButton(onClick = { addSheet = true }) { Icon(Icons.Outlined.Add, "Add") }
            }
        }

        lab.store.problem.value?.let { msg -> item { Spacer(Modifier.height(16.dp)); dev.pocketlab.ui.components.ErrorCard(msg) } }

        if (cfg.clusters.isEmpty() && cfg.hosts.isEmpty()) {
            item {
                Spacer(Modifier.height(24.dp))
                LabCard {
                    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("Connect your lab", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                        Text("Add a Proxmox cluster with an API token, and SSH hosts for terminals and Docker. Everything is stored encrypted on this phone and talks to your servers directly; there is no cloud service.",
                            color = t.textDim)
                        TextButton(onClick = { nav.navigate("guide") }, contentPadding = PaddingValues(0.dp)) {
                            Icon(Icons.AutoMirrored.Outlined.HelpOutline, null); Text("  How to set up, step by step")
                        }
                        Button(onClick = { nav.navigate(Routes.editCluster()) }, Modifier.fillMaxWidth()) { Text("Add Proxmox cluster") }
                        OutlinedButton(onClick = { nav.navigate(Routes.editHost()) }, Modifier.fillMaxWidth()) { Text("Add SSH host") }
                    }
                }
            }
            return@RefreshList
        }

        // One summary card per Proxmox cluster: rings for the whole cluster.
        cfg.clusters.forEach { cl ->
            val st = snap.clusters[cl.id]
            item(key = "cluster-${cl.id}") {
                Spacer(Modifier.height(12.dp))
                ClusterCard(cl.name, st) { nav.navigate("hosts") }
            }
        }

        item {
            DashHeader("Needs attention", link = "How to set up") { nav.navigate("guide") }
            // Proxmox nodes with no SSH host yet: the next setup step, until it's done.
            val noSsh = cfg.clusters.flatMap { cl -> snap.clusters[cl.id]?.nodes.orEmpty().filter { cfg.nodeHost(cl.id, it.name) == null } }
            val update = (updates as? dev.pocketlab.data.Updates.State.Available)?.latest
            if (update != null) LabCard {
                DotRow("Pocketlab ${update.version} is available", MaterialTheme.colorScheme.primary,
                    detail = "Tap for the release and download", onClick = { uri.openUri(update.url) })
            }
            if (update != null) androidx.compose.foundation.layout.Spacer(Modifier.height(10.dp))
            if (noSsh.isEmpty() && attention.isEmpty()) {
                LabCard { DotRow("All good", t.ok, detail = "Nothing needs attention right now") }
            } else LabCard {
                attention.forEachIndexed { i, a ->
                    if (i > 0) Divider()
                    DotRow(a.title, a.health.color(), detail = a.detail, onClick = { nav.navigate(a.route) })
                }
                noSsh.forEachIndexed { i, n ->
                    if (i > 0 || attention.isNotEmpty()) Divider()
                    DotRow("Now set up SSH for ${n.name}", MaterialTheme.colorScheme.primary,
                        detail = "Node shell, VM/LXC consoles and Docker in LXCs", onClick = { nav.navigate(Routes.editHost()) })
                }
            }
        }

        if (allNodes.isNotEmpty()) item {
            DashHeader("Nodes", fact = "${allNodes.count { it.online }} of ${allNodes.size} online")
            cfg.clusters.forEach { cl ->
                val st = snap.clusters[cl.id] ?: return@forEach
                st.nodes.forEach { n -> NodeCard(cl.id, n, st) }
            }
        }

        val tasks = snap.clusters.values.flatMap { it.tasks }.sortedByDescending { it.start }
        if (tasks.isNotEmpty()) item {
            DashHeader("Recent tasks", link = "See all") { nav.navigate("tasks") }
            val now = System.currentTimeMillis() / 1000
            LabCard {
                tasks.take(4).forEachIndexed { i, task ->
                    if (i > 0) Divider()
                    TaskLine(task, now)
                }
            }
        }

        if (cfg.hosts.isNotEmpty()) item {
            val ok = cfg.hosts.count { snap.hosts[it.id]?.let { st -> st.loaded && st.error == null && !st.promptOnly } == true }
            DashHeader("SSH hosts", fact = "$ok of ${cfg.hosts.size} connected")
            cfg.hosts.forEach { h -> SshHostCard(h, snap.hosts[h.id]) }
        }

        if (containers.isNotEmpty()) item {
            DashHeader("Services", link = "See all") { nav.navigate(Routes.workloads("Docker")) }
            LabCard {
                containers.sortedBy { it.healthState().ordinal }.take(6).forEachIndexed { i, c ->
                    if (i > 0) Divider()
                    DotRow(c.name, c.healthState().color(), trailing = c.statusText(),
                        detail = c.composeProject?.let { "$it / ${c.composeService}" } ?: c.image,
                        onClick = { nav.navigate(Routes.container(c.hostId, c.id)) })
                }
            }
        }
    }

    if (addSheet) Sheet({ addSheet = false }) {
        Text("Add", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(12.dp))
        LabCard {
            NavRow("Proxmox cluster", "API token, VMs and containers", onClick = { addSheet = false; nav.navigate(Routes.editCluster()) })
            Divider()
            NavRow("SSH host", "Terminal, Docker, node consoles", onClick = { addSheet = false; nav.navigate(Routes.editHost()) })
        }
    }
}

/** A Proxmox node: uptime, running/stopped guests, CPU and RAM. Overview and Hosts. */
@Composable
fun NodeCard(clusterId: String, n: dev.pocketlab.proxmox.PveNode, st: dev.pocketlab.data.ClusterState) {
    val nav = LocalNav.current
    val t = LocalTones.current
    val here = st.guests.filter { it.node == n.name && !it.template }
    val up = here.count { it.running }
    val pending = dev.pocketlab.ui.screens.labSnapshot().let { snap ->
        labConfig().nodeHost(clusterId, n.name)?.let { snap.updates[it.id]?.count }?.takeIf { it > 0 }
    }
    MachineCard(
        name = n.name,
        status = if (!n.online) "Offline" else uptime(n.uptime) + (pending?.let { " · $it update${if (it == 1) "" else "s"}" } ?: ""),
        statusColor = if (n.online) t.textDim else t.bad,
        icon = Icons.Outlined.Dns,
        right1 = if (here.isEmpty()) null else "$up running", right1Color = if (up > 0) t.ok else t.textDim,
        right2 = (here.size - up).takeIf { it > 0 }?.let { "$it stopped" },
        cpu = if (n.online) n.cpu.toFloat() else null,
        mem = if (n.online && n.maxMem > 0) n.mem.toFloat() / n.maxMem else null,
    ) { nav.navigate(Routes.node(clusterId, n.name)) }
}

/** An SSH host: status (or [address]), running/stopped containers, CPU and RAM. */
@Composable
fun SshHostCard(h: dev.pocketlab.data.SshHost, st: dev.pocketlab.data.HostState?, address: String? = null) {
    val nav = LocalNav.current
    val t = LocalTones.current
    val up = st?.containers?.count { it.running } ?: 0
    val down = (st?.containers?.size ?: 0) - up
    MachineCard(
        name = h.name,
        status = when {
            st == null || !st.loaded -> "Connecting…"
            st.promptOnly -> "Password on connect"
            st.error != null -> "Unreachable"
            address != null -> address
            else -> st.stats?.uptimeSec?.let { uptime(it) } ?: "Connected"
        },
        statusColor = if (st?.error != null) t.bad else t.textDim,
        icon = Icons.Outlined.Terminal,
        right1 = if (up + down == 0) null else "$up running", right1Color = if (up > 0) t.ok else t.textDim,
        right2 = down.takeIf { it > 0 }?.let { "$it stopped" },
        cpu = st?.stats?.cpu?.toFloat(), mem = st?.stats?.memFraction?.toFloat(),
    ) { nav.navigate(Routes.host(h.id)) }
}

/** A cluster at a glance: name, node and guest counts, and rings for CPU, memory and storage. */
@Composable
private fun ClusterCard(name: String, st: dev.pocketlab.data.ClusterState?, onClick: () -> Unit) {
    val t = LocalTones.current
    val online = st?.nodes.orEmpty().filter { it.online }
    val guests = st?.guests.orEmpty().filter { !it.template }
    val up = guests.count { it.running }
    val threads = online.sumOf { it.maxCpu }
    val cpu = if (threads > 0) (online.sumOf { it.cpu * it.maxCpu } / threads).toFloat() else null
    val memUsed = online.sumOf { it.mem }; val memTotal = online.sumOf { it.maxMem }
    // Shared storage (NFS, Ceph…) is listed under every node: count it once.
    val stores = online.flatMap { it.storages }.filter { it.available && it.total > 0 }.distinctBy { if (it.shared) it.name else "${it.node}/${it.name}" }
    val diskUsed = stores.sumOf { it.used }; val diskTotal = stores.sumOf { it.total }
    val broken = st?.error != null && st.nodes.isEmpty()
    SummaryCard(
        title = name,
        subtitle = when {
            st == null || (!st.loaded && st.error == null) -> "Loading…"
            broken -> st.error!!
            else -> listOfNotNull(
                "${st.nodes.size} node" + if (st.nodes.size == 1) "" else "s",
                "$up running", (guests.size - up).takeIf { it > 0 }?.let { "$it stopped" },
            ).joinToString(" · ")
        },
        subtitleColor = if (broken) t.bad else t.textDim,
        pill = if (st != null && st.nodes.isNotEmpty()) (if (st.nodes.size > 1) "Cluster" else "Standalone") else null,
        rings = if (online.isEmpty()) emptyList() else listOf(
            Ring("CPU", cpu, "$threads threads"),
            Ring("Memory", if (memTotal > 0) memUsed.toFloat() / memTotal else null, usedOfTotal(memUsed, memTotal)),
            Ring("Storage", if (diskTotal > 0) diskUsed.toFloat() / diskTotal else null, usedOfTotal(diskUsed, diskTotal)),
        ),
        onClick = onClick,
    )
}

@Composable
fun HostRow(name: String, health: Health, status: String, cpu: Float?, mem: Float?, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 18.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 2)
            Spacer(Modifier.height(2.dp))
            StatusLabel(health, status)
        }
        Metric("CPU", cpu, Modifier.width(72.dp))
        Spacer(Modifier.width(12.dp))
        Metric("Mem", mem, Modifier.width(72.dp))
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = LocalTones.current.textDim)
    }
}
