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
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Backup
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.pocketlab.data.BackupRules
import dev.pocketlab.proxmox.GuestType
import dev.pocketlab.proxmox.PveBackup
import dev.pocketlab.proxmox.PveException
import dev.pocketlab.proxmox.PveGuest
import dev.pocketlab.ui.components.Divider
import dev.pocketlab.ui.components.Health
import dev.pocketlab.ui.components.LabCard
import dev.pocketlab.ui.components.SectionTitle
import dev.pocketlab.ui.components.Sheet
import dev.pocketlab.ui.components.StatusLabel
import dev.pocketlab.ui.components.bytes
import dev.pocketlab.ui.theme.LocalTones
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

/** Guest page → Backups: the last backup and whether it worked, recent ones, and Back up now. */
@Composable
fun BackupsSection(g: PveGuest) {
    val t = LocalTones.current
    val snap = labSnapshot()
    val runs by lab.backupRuns.collectAsState()
    val state = snap.backups[g.clusterId]
    val run = runs[g.key]
    val restore = lab.restoreRuns.collectAsState().value[g.key]
    var sheet by remember { mutableStateOf(false) }
    var restoreOf by remember { mutableStateOf<PveBackup?>(null) }
    var confirmReplace by remember { mutableStateOf<PveBackup?>(null) }
    val snackbar = dev.pocketlab.ui.LocalSnackbar.current
    val scope = rememberCoroutineScope()
    val now = System.currentTimeMillis() / 1000

    SectionTitle("Backups") {
        TextButton(onClick = { sheet = true }, enabled = g.template.not()) { Icon(Icons.Outlined.Backup, null); androidx.compose.foundation.layout.Spacer(Modifier.width(8.dp)); Text("Back up now") }
    }
    LabCard {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(BACKUPS_EXPLAINED, color = t.textDim, style = MaterialTheme.typography.bodySmall)
            val gb = state?.let { BackupRules.forGuest(it, g) }
            restore?.let { r ->
                val what = if (r.replace) "${g.name}" else "new guest ${r.vmid}"
                when {
                    r.exit == null -> Running("Restoring the backup from ${dateText(r.backupTime)} to $what…")
                    r.ok -> StatusLabel(Health.OK, "Restored the backup from ${dateText(r.backupTime)} to $what")
                    else -> StatusLabel(Health.BAD, "Restore failed: ${r.exit}")
                }
            }
            // This phone's run first: it's what you just asked for.
            when {
                run != null && run.exit == null -> Running("Backing up to ${run.storage} · started ${BackupRules.agoText(now - run.started / 1000)}")
                gb?.running != null -> Running("Backup running · started ${BackupRules.agoText(now - gb.running.start)}")
                run != null && run.ok -> StatusLabel(Health.OK, "Backup finished · ${run.storage}")
                run != null -> StatusLabel(Health.BAD, "Backup failed: ${run.exit}")
            }
            when {
                state == null -> Text("Reading backups…", color = t.textDim)
                state.error != null -> Text("Couldn't read backups: ${state.error}", color = t.textDim, style = MaterialTheme.typography.bodySmall)
                gb == null -> {}
                gb.lastFailure != null -> StatusLabel(Health.BAD, "Last backup failed ${BackupRules.agoText(now - gb.lastFailure.start)}: ${gb.lastFailure.status}")
                gb.latest == null -> StatusLabel(Health.WARN, "No backups found")
                now - gb.latest!!.ctime > BackupRules.STALE_DAYS * 86_400L ->
                    StatusLabel(Health.WARN, "Last backup ${BackupRules.agoText(now - gb.latest!!.ctime)} · ${bytes(gb.latest!!.size)} · ${gb.latest!!.storage}")
                else -> StatusLabel(Health.OK, "Last backup ${BackupRules.agoText(now - gb.latest!!.ctime)} · ${bytes(gb.latest!!.size)} · ${gb.latest!!.storage}")
            }
        }
        BackupsList(gb = state?.let { BackupRules.forGuest(it, g) }, onRestore = { restoreOf = it })
    }
    if (sheet) BackupNowSheet(g) { sheet = false }
    restoreOf?.let { b -> RestoreSheet(g, b, onReplace = { restoreOf = null; confirmReplace = b }, onDismiss = { restoreOf = null }) }
    confirmReplace?.let { b ->
        dev.pocketlab.ui.components.ConfirmSheet(
            title = "Replace with backup?", target = g.name, targetSub = "${g.type.label} ${g.vmid} · backup from ${dateText(b.ctime)}",
            explanation = "Everything on ${g.name} now, its disks and its settings, is discarded and replaced by this backup. Anything changed since ${dateText(b.ctime)} is lost. This can't be undone.",
            confirmLabel = "Replace ${g.name}", destructive = true,
            onConfirm = {
                confirmReplace = null
                scope.launch {
                    val msg = try { lab.startRestore(g, b, replace = true); "Restoring ${g.name}" }
                        catch (e: PveException) { if (e.status == 403) "The token isn't allowed to restore: it needs VM.Backup (Settings → How to set up)" else "Restore failed: ${e.message}" }
                        catch (e: Exception) { "Restore failed: ${e.message}" }
                    snackbar.showSnackbar(msg)
                }
            },
            onDismiss = { confirmReplace = null },
        )
    }
}

/** Shown on the Backups card, so a backup and a snapshot aren't mistaken for each other. */
const val BACKUPS_EXPLAINED = "Full copies kept on backup storage. They survive a dead disk or a deleted guest. Tap one to restore it."
const val SNAPSHOTS_EXPLAINED = "Saved states on the guest's own disk: instant to take and roll back to, but lost if that disk dies. A snapshot isn't a backup."

private fun dateText(sec: Long) = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(sec * 1000))

/** Restore [b]: over [g] (after a confirm, see [onReplace]) or as a new guest. */
@Composable
fun RestoreSheet(g: PveGuest, b: PveBackup, onReplace: () -> Unit, onDismiss: () -> Unit) {
    val t = LocalTones.current
    val snackbar = dev.pocketlab.ui.LocalSnackbar.current
    val scope = rememberCoroutineScope()
    var asNew by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var starting by remember { mutableStateOf(false) }
    Sheet(onDismiss) {
        Text("Restore backup", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Text("${g.name} · ${dateText(b.ctime)} · ${bytes(b.size)} · ${b.storage}", color = t.textDim)
        Spacer(Modifier.height(14.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(!asNew, { asNew = false; error = null }, label = { Text("Replace ${g.name}") })
            FilterChip(asNew, { asNew = true; error = null }, label = { Text("As a new guest") })
        }
        Spacer(Modifier.height(8.dp))
        if (!asNew) {
            Text("${g.name} is overwritten with this backup: its disks and settings now are discarded.", color = t.textDim, style = MaterialTheme.typography.bodySmall)
            if (g.running) Text("Shut ${g.name} down first: Proxmox won't restore over a running ${g.type.label}.",
                color = t.warn, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 6.dp))
        } else {
            Text("Restored next to ${g.name} with the next free ID, on ${g.node}, to the storage it was backed up from. " +
                "It isn't started, and it has the same network settings: change its IP before running it alongside ${g.name}.",
                color = t.textDim, style = MaterialTheme.typography.bodySmall)
        }
        error?.let { e ->
            Spacer(Modifier.height(10.dp))
            SelectionContainer { Text(e, color = t.bad, style = MaterialTheme.typography.bodySmall) }
        }
        Spacer(Modifier.height(16.dp))
        if (!asNew) {
            Button(onClick = onReplace, enabled = !g.running, modifier = Modifier.fillMaxWidth(),
                colors = androidx.compose.material3.ButtonDefaults.buttonColors(containerColor = t.bad)) { Text("Replace ${g.name}…") }
        } else {
            Button(onClick = {
                starting = true
                scope.launch {
                    try {
                        val id = lab.startRestore(g, b, replace = false)
                        onDismiss()
                        snackbar.showSnackbar("Restoring as $id")
                    } catch (e: PveException) {
                        error = if (e.status == 403) "The token isn't allowed to create guests. Restoring as a new guest needs VM.Allocate, " +
                            "which also lets it delete guests. If you want that, on the Proxmox host run:\n\n" + BackupRules.restoreNewFix()
                            else e.message
                    } catch (e: Exception) {
                        error = e.message ?: e.javaClass.simpleName
                    } finally { starting = false }
                }
            }, enabled = !starting, modifier = Modifier.fillMaxWidth()) { Text(if (starting) "Starting…" else "Restore as a new guest") }
        }
    }
}

@Composable
private fun Running(text: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
        Spacer(Modifier.width(10.dp))
        Text(text, color = LocalTones.current.text)
    }
}

@Composable
private fun BackupsList(gb: dev.pocketlab.data.GuestBackups?, onRestore: (PveBackup) -> Unit) {
    val t = LocalTones.current
    val list = gb?.recent?.take(5).orEmpty()
    list.forEach { b ->
        Divider()
        Row(Modifier.fillMaxWidth().clickable { onRestore(b) }.padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(dateText(b.ctime), color = t.text)
                Text(listOfNotNull(bytes(b.size), b.storage, if (b.protected) "protected" else null,
                    when (b.verified) { true -> "verified"; false -> "verify failed"; null -> null }, b.notes).joinToString(" · "),
                    color = t.textDim, style = MaterialTheme.typography.bodySmall)
            }
            Text("Restore", color = MaterialTheme.colorScheme.primary)
        }
    }
    val more = (gb?.recent?.size ?: 0) - list.size
    if (more > 0) Text("+ $more older", color = t.textDim, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(start = 16.dp, bottom = 12.dp))
}

private data class Mode(val api: String, val label: String, val explain: String)

private fun modesFor(g: PveGuest) = listOf(
    Mode("snapshot", "Snapshot", if (g.type == GuestType.QEMU) "No downtime. The usual choice." else "No downtime. Needs storage that supports snapshots (LVM-thin, ZFS, Ceph); otherwise Proxmox falls back to suspend."),
    Mode("suspend", "Suspend", "Pauses ${g.name} briefly while the backup is taken."),
    Mode("stop", "Stop", "Shuts ${g.name} down for the backup and starts it again: the most consistent copy."),
)

/** Where to and how, then start it. The run is followed in the background; this sheet closes at once. */
@Composable
fun BackupNowSheet(g: PveGuest, onDismiss: () -> Unit) {
    val t = LocalTones.current
    val snackbar = dev.pocketlab.ui.LocalSnackbar.current
    val scope = rememberCoroutineScope()
    val targets = labSnapshot().backups[g.clusterId]?.targets?.get(g.node).orEmpty()
    var target by remember { mutableStateOf(targets.firstOrNull()) }
    val modes = modesFor(g)
    var mode by remember { mutableStateOf(modes.first()) }
    var error by remember { mutableStateOf<String?>(null) }
    var starting by remember { mutableStateOf(false) }
    val tokenId = labConfig().clusters.firstOrNull { it.id == g.clusterId }?.tokenId.orEmpty()

    Sheet(onDismiss) {
        Text("Back up ${g.name}", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Text("${g.type.label} ${g.vmid} · ${g.node}", color = t.textDim)
        Spacer(Modifier.height(14.dp))
        if (targets.isEmpty()) {
            Text("${g.node} has no storage that holds backups, or the token can't see it. Add one in Proxmox (Datacenter → Storage, content \"VZDump backup file\").",
                color = t.textDim)
            return@Sheet
        }
        Text("Storage", color = t.text)
        Row(Modifier.padding(vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            targets.take(4).forEach { s -> FilterChip(target == s, { target = s }, label = { Text(s.name) }) }
        }
        Text("Mode", color = t.text)
        Row(Modifier.padding(vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            modes.forEach { m -> FilterChip(mode == m, { mode = m }, label = { Text(m.label) }) }
        }
        Text(mode.explain, color = t.textDim, style = MaterialTheme.typography.bodySmall)
        error?.let { e ->
            Spacer(Modifier.height(10.dp))
            SelectionContainer { Text(e, color = t.bad, style = MaterialTheme.typography.bodySmall) }
        }
        Spacer(Modifier.height(16.dp))
        Button(onClick = {
            val tg = target ?: return@Button
            starting = true
            scope.launch {
                try {
                    lab.startBackup(g, tg, mode.api)
                    onDismiss()
                    snackbar.showSnackbar("Backup of ${g.name} started")
                } catch (e: PveException) {
                    error = if (e.status == 403) "The token isn't allowed to make backups. On the Proxmox host, run:\n\n" + BackupRules.permissionFix(tokenId)
                        else e.message
                } catch (e: Exception) {
                    error = e.message ?: e.javaClass.simpleName
                } finally { starting = false }
            }
        }, enabled = target != null && !starting, modifier = Modifier.fillMaxWidth()) {
            Text(if (starting) "Starting…" else "Back up to ${target?.name}")
        }
        if (error?.contains("pveum") == true) Text("Long-press the commands to copy them.", color = t.textDim, style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Default, modifier = Modifier.padding(top = 6.dp))
    }
}
