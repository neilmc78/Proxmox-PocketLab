package dev.pocketlab.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.pocketlab.ui.LocalNav
import dev.pocketlab.ui.Routes
import dev.pocketlab.ui.components.Divider
import dev.pocketlab.ui.components.Health
import dev.pocketlab.ui.components.LabCard
import dev.pocketlab.ui.components.NavRow
import dev.pocketlab.ui.components.SectionTitle
import dev.pocketlab.ui.components.StatusLabel
import dev.pocketlab.ui.theme.LocalTones

@Composable
fun HostsScreen() {
    val nav = LocalNav.current
    val t = LocalTones.current
    val cfg = labConfig()
    val snap = labSnapshot()
    val viaTailscale by dev.pocketlab.net.Reach.away.collectAsState()
    RefreshList {
        item {
            dev.pocketlab.ui.components.ScreenTitle("Hosts")
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(onClick = { nav.navigate(Routes.editCluster()) }, Modifier.weight(1f)) { Icon(Icons.Outlined.Add, null); Text(" Proxmox") }
                OutlinedButton(onClick = { nav.navigate(Routes.editHost()) }, Modifier.weight(1f)) { Icon(Icons.Outlined.Add, null); Text(" SSH host") }
            }
        }
        cfg.clusters.forEach { cl ->
            item(key = cl.id) {
                val st = snap.clusters[cl.id]
                val nodes = st?.nodes.orEmpty()
                dev.pocketlab.ui.components.DashHeader(cl.name, fact = if (nodes.isEmpty()) null else "${nodes.count { it.online }} of ${nodes.size} online")
                LabCard(Modifier.padding(bottom = 10.dp)) {
                    NavRow("Cluster settings", "${cl.tokenId} · " + (if (cl.id in viaTailscale) "${cl.awayUrl} · via Tailscale" else cl.baseUrl), icon = Icons.Outlined.Hub,
                        onClick = { nav.navigate(Routes.editCluster(cl.id)) },
                        trailing = { StatusLabel(if (st?.error == null) Health.OK else Health.BAD, if (st?.error == null) "OK" else "Error") })
                }
                if (st != null) nodes.forEach { n -> NodeCard(cl.id, n, st) }
            }
        }
        item {
            dev.pocketlab.ui.components.DashHeader("SSH hosts", fact = cfg.hosts.size.takeIf { it > 0 }?.let { n ->
                "${cfg.hosts.count { snap.hosts[it.id]?.let { s -> s.loaded && s.error == null && !s.promptOnly } == true }} of $n connected" })
            if (cfg.hosts.isEmpty()) LabCard { Text("None yet. SSH hosts give you terminals, Docker containers and node consoles.", Modifier.padding(16.dp), color = t.textDim) }
            cfg.hosts.forEach { h ->
                SshHostCard(h, snap.hosts[h.id], "${h.username}@${h.address}" + (if (h.id in viaTailscale) " · via Tailscale" else ""))
            }
        }
    }
}
