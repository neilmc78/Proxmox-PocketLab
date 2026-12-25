package dev.pocketlab.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Clear
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.pocketlab.proxmox.GuestType
import dev.pocketlab.proxmox.PveGuest
import dev.pocketlab.ui.LocalNav
import dev.pocketlab.ui.Routes
import dev.pocketlab.ui.components.Divider
import dev.pocketlab.ui.components.ErrorCard
import dev.pocketlab.ui.components.Health
import dev.pocketlab.ui.components.LabCard
import dev.pocketlab.ui.components.StatusLabel
import dev.pocketlab.ui.components.color
import dev.pocketlab.ui.components.pct
import dev.pocketlab.ui.theme.LocalTones

@Composable
fun WorkloadsScreen(initialFilter: String) {
    val nav = LocalNav.current
    val snap = labSnapshot()
    val cfg = labConfig()
    val t = LocalTones.current
    var query by rememberSaveable { mutableStateOfString("") }
    var filter by rememberSaveable { mutableStateOfString(initialFilter) }
    val q = query.trim().lowercase()

    fun guestMatches(g: PveGuest) = (filter == "All" || (filter == "VM" && g.type == GuestType.QEMU) || (filter == "LXC" && g.type == GuestType.LXC)) &&
        (q.isEmpty() || g.name.lowercase().contains(q) || g.vmid.toString().contains(q) || g.node.lowercase().contains(q) || g.tags.any { it.lowercase().contains(q) })

    RefreshList {
        item {
            dev.pocketlab.ui.components.ScreenTitle("Workloads")
            OutlinedTextField(
                value = query, onValueChange = { query = it }, modifier = Modifier.fillMaxWidth(), singleLine = true,
                placeholder = { Text("Search by name, VMID, node or tag") },
                leadingIcon = { Icon(Icons.Outlined.Search, null) },
                trailingIcon = { if (query.isNotEmpty()) IconButton(onClick = { query = "" }) { Icon(Icons.Outlined.Clear, "Clear") } },
                shape = RoundedCornerShape(28.dp),
                colors = androidx.compose.material3.OutlinedTextFieldDefaults.colors(
                    unfocusedContainerColor = t.surface, focusedContainerColor = t.surface, unfocusedBorderColor = t.outline.copy(alpha = 0.35f)),
            )
            Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("All", "VM", "LXC", "Docker").forEach { f ->
                    FilterChip(selected = filter == f, onClick = { filter = f }, label = { Text(f) })
                }
            }
        }

        if (filter != "Docker") cfg.clusters.forEach { cl ->
            val st = snap.clusters[cl.id] ?: return@forEach
            val visible = st.guests.filter(::guestMatches)
            item(key = "cl-${cl.id}") {
                Row(Modifier.padding(top = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(cl.name, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.width(10.dp))
                    CountPill(visible.size)
                }
                Text("Proxmox · ${cl.baseUrl.removePrefix("https://").substringBefore('/')}", color = t.textDim,
                    style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(bottom = 10.dp))
                if (st.error != null) ErrorCard(st.error, "Fix" to { nav.navigate(Routes.editCluster(cl.id)) })
                // Nodes visible but no guests at all almost always means the token lacks VM.Audit on /vms.
                else if (st.loaded && st.nodes.isNotEmpty() && st.guests.isEmpty())
                    ErrorCard(noGuestsHint(cl.tokenId))
            }
            st.nodes.forEach { node ->
                val ng = visible.filter { it.node == node.name }
                if (ng.isEmpty() && q.isNotEmpty()) return@forEach
                item(key = "n-${cl.id}-${node.name}") {
                    LabCard(Modifier.padding(bottom = 12.dp)) {
                        NodeHeaderRow(node.name, node.online) { nav.navigate(Routes.node(cl.id, node.name)) }
                        ng.forEach { g ->
                            Divider()
                            WorkloadRow(
                                title = g.name,
                                subtitle = buildString {
                                    append("${g.type.label} ${g.vmid}")
                                    if (g.template) append(" · template")
                                    g.tags.forEach { append(" · $it") }
                                },
                                metrics = guestMetrics(g),
                                health = g.health(), status = g.statusText(),
                            ) { nav.navigate(Routes.guest(g.clusterId, g.node, g.type.api, g.vmid)) }
                        }
                    }
                }
            }
        }

        if (filter == "All" || filter == "Docker") cfg.allHosts().filter { it.dockerEnabled }.forEach { h ->
            val st = snap.hosts[h.id] ?: return@forEach
            val cs = st.containers.filter { c ->
                q.isEmpty() || c.name.lowercase().contains(q) || c.image.lowercase().contains(q) || (c.composeProject?.lowercase()?.contains(q) == true)
            }
            if (cs.isEmpty() && (q.isNotEmpty() || st.dockerError == null && st.error == null)) return@forEach
            item(key = "h-${h.id}") {
                Row(Modifier.padding(top = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(h.name, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.width(10.dp))
                    CountPill(cs.size)
                }
                Text(if (h.pctVmid != null) "Docker · in LXC ${h.pctVmid}, via ${h.address}" else "Docker · over SSH", color = t.textDim, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(bottom = 10.dp))
                st.error?.let { ErrorCard(it) } ?: st.dockerError?.let {
                    ErrorCard(it, if (st.dockerMissing) "Turn off" to { lab.turnOffDocker(h.id) } else null)
                }
                if (cs.isNotEmpty()) LabCard(Modifier.padding(bottom = 12.dp)) {
                    cs.forEachIndexed { i, c ->
                        if (i > 0) Divider()
                        WorkloadRow(
                            title = c.name,
                            subtitle = listOfNotNull("Container ${c.shortId}", c.composeProject?.let { "$it / ${c.composeService}" }).joinToString(" · "),
                            metrics = c.image, health = c.healthState(), status = c.statusText(),
                        ) { nav.navigate(Routes.container(h.id, c.id)) }
                    }
                }
            }
        }
    }
}

/**
 * What to run when a token sees nodes but no guests. For the pocketlab@pve setup it's the missing
 * VM.Audit in PocketlabPower (older setup commands left it out). For any other token: grant VM.Audit
 * on /vms to the token itself if it has Privilege Separation (the web UI's default), else to its user.
 */
internal fun noGuestsHint(tokenId: String): String {
    val base = "No VMs or containers visible. If this node has some, the API token can't see them: it needs VM.Audit on /vms. Fix in the node Shell: "
    if (tokenId.startsWith("$PVE_USER!")) return base + "pveum role modify PocketlabPower --append 1 --privs VM.Audit"
    val user = tokenId.substringBefore('!')
    return base + "pveum acl modify /vms --tokens '$tokenId' --roles PVEAuditor " +
        "(token made in the web UI with Privilege Separation), or pveum acl modify /vms --users '$user' --roles PVEAuditor (without it)."
}

@Composable
private fun CountPill(n: Int) {
    Text("$n", Modifier.clip(CircleShape).background(LocalTones.current.surfaceHigh).padding(horizontal = 10.dp, vertical = 4.dp),
        style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
}

@Composable
fun WorkloadRow(title: String, subtitle: String, metrics: String?, health: Health, status: String, onClick: () -> Unit) {
    val t = LocalTones.current
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(start = 18.dp, end = 8.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically) {
        dev.pocketlab.ui.components.StatusDot(health.color())
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f),
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(status, style = MaterialTheme.typography.bodyMedium, color = health.color())
            }
            Spacer(Modifier.height(2.dp))
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = t.textDim, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (metrics != null) Text(metrics, style = MaterialTheme.typography.bodySmall, color = t.textDim, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = t.textDim)
    }
}

/** A node's heading inside its card: laid out like the guest rows under it, so the statuses line up. */
@Composable
private fun NodeHeaderRow(name: String, online: Boolean, onClick: () -> Unit) {
    val t = LocalTones.current
    val h = if (online) Health.OK else Health.BAD
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(start = 18.dp, end = 8.dp, top = 14.dp, bottom = 14.dp),
        verticalAlignment = Alignment.CenterVertically) {
        dev.pocketlab.ui.components.StatusDot(h.color())
        Spacer(Modifier.width(14.dp))
        Text(name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
        Text(if (online) "Online" else "Offline", style = MaterialTheme.typography.bodyMedium, color = h.color())
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = t.textDim)
    }
}

private fun mutableStateOfString(v: String) = androidx.compose.runtime.mutableStateOf(v)

/** Disk or storage this full gets a warning. */
const val DISK_WARN = 0.9

/** The one-line usage shown under a guest in lists: CPU, memory and, for LXCs, root disk. */
fun guestMetrics(g: PveGuest): String? {
    if (!g.running) return null
    return "CPU ${pct(g.cpu)}   Mem ${pct(g.mem.toDouble() / g.maxMem.coerceAtLeast(1))}" + (g.diskFraction?.let { "   Disk ${pct(it)}" } ?: "")
}
