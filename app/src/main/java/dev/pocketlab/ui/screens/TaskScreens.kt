package dev.pocketlab.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import dev.pocketlab.proxmox.PveTask
import dev.pocketlab.ui.LocalNav
import dev.pocketlab.ui.LocalSnackbar
import dev.pocketlab.ui.Routes
import dev.pocketlab.ui.components.Divider
import dev.pocketlab.ui.components.ErrorCard
import dev.pocketlab.ui.components.Health
import dev.pocketlab.ui.components.LabCard
import dev.pocketlab.ui.components.NavRow
import dev.pocketlab.ui.components.StatusLabel
import dev.pocketlab.ui.components.TopBar
import dev.pocketlab.ui.components.color
import dev.pocketlab.ui.theme.LocalTones
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** What a Proxmox task type means, in words. Unknown types show as they are. */
fun taskLabel(type: String): String = when (type) {
    "vzdump" -> "Backup"
    "qmstart", "vzstart" -> "Start"
    "qmstop", "vzstop" -> "Stop"
    "qmshutdown", "vzshutdown" -> "Shut down"
    "qmreboot", "vzreboot" -> "Reboot"
    "qmreset" -> "Reset"
    "qmsuspend", "vzsuspend", "qmpause" -> "Pause"
    "qmresume", "vzresume" -> "Resume"
    "qmsnapshot", "vzsnapshot" -> "Snapshot"
    "qmrollback", "vzrollback" -> "Roll back"
    "qmdelsnapshot", "vzdelsnapshot" -> "Delete snapshot"
    "qmcreate", "vzcreate" -> "Create"
    "qmdestroy", "vzdestroy" -> "Destroy"
    "qmclone", "vzclone" -> "Clone"
    "qmigrate", "vzmigrate" -> "Migrate"
    "qmrestore", "vzrestore" -> "Restore"
    "qmtemplate", "vztemplate" -> "Convert to template"
    "qmmove", "move_volume" -> "Move disk"
    "resize", "qmresize" -> "Resize disk"
    "vncproxy", "vncshell", "termproxy", "spiceproxy" -> "Console"
    "aptupdate" -> "Update package list"
    "startall" -> "Start all guests"
    "stopall" -> "Stop all guests"
    "srvstart" -> "Start service"
    "srvstop" -> "Stop service"
    "srvrestart" -> "Restart service"
    "srvreload" -> "Reload service"
    "download" -> "Download"
    "imgdel" -> "Delete image"
    "zfscreate", "lvmcreate", "lvmthincreate", "dircreate" -> "Create storage"
    else -> type
}

private fun PveTask.health() = when { running -> Health.WARN; ok -> Health.OK; else -> Health.BAD }

private fun PveTask.statusText(now: Long) = when {
    running -> "Running · ${dur(now - start)}"
    status == "OK" -> "OK · ${dur(end - start)}"
    ok -> "${status!!.lowercase().replaceFirstChar { it.uppercase() }} · ${dur(end - start)}"
    else -> status ?: "Failed"
}

/** Seconds ago, in words: "just now", "12 min ago", "5 h ago" under two days, then days. */
fun taskAgo(s: Long) = when { s < 60 -> "just now"; s < 3_600 -> "${s / 60} min ago"; s < 172_800 -> "${s / 3_600} h ago"; else -> "${s / 86_400} days ago" }

private fun dur(s: Long) = when { s < 60 -> "${s.coerceAtLeast(0)} s"; s < 3_600 -> "${s / 60} min"; else -> "${s / 3_600} h ${s % 3_600 / 60} min" }

/** "Backup · VM 202 docker-vm" from the guests Proxmox listed. */
@Composable
fun taskTitle(task: PveTask): String {
    val g = labSnapshot().clusters[task.clusterId]?.guests?.firstOrNull { it.vmid == task.vmid }
    val target = when {
        g != null -> "${g.type.label} ${g.vmid} ${g.name}"
        task.id != null -> task.id
        else -> task.node
    }
    return "${taskLabel(task.type)} · $target"
}

/** One row: what, on what, when, by whom and how it ended. */
@Composable
fun TaskRow(task: PveTask, now: Long) {
    val nav = LocalNav.current
    val meta = listOf(taskAgo(now - task.start), task.node, task.user).joinToString(" · ")
    // A failure's message is the useful part: it goes under the title in full, not squeezed into the corner.
    NavRow(taskTitle(task), if (task.failed) "${task.status}\n$meta" else meta,
        onClick = { nav.navigate(Routes.taskLog(task.clusterId, task.node, task.upid)) },
        trailing = { StatusLabel(task.health(), if (task.failed) "Failed" else task.statusText(now)) })
}

/** Overview's compact line: dot, what and on what, how long ago; a failure's message under it. */
@Composable
fun TaskLine(task: PveTask, now: Long) {
    val nav = LocalNav.current
    dev.pocketlab.ui.components.DotRow(taskTitle(task), task.health().color(),
        trailing = if (task.running) "running" else taskAgo(now - task.start),
        detail = if (task.failed) task.status else null,
        onClick = { nav.navigate(Routes.taskLog(task.clusterId, task.node, task.upid)) })
}

/** Overview → Recent tasks → View all. */
@Composable
fun TasksScreen() {
    val nav = LocalNav.current
    val t = LocalTones.current
    val snap = labSnapshot()
    var filter by remember { mutableStateOf("All") }
    val all = snap.clusters.values.flatMap { it.tasks }.sortedByDescending { it.start }
    val shown = when (filter) {
        "Failed" -> all.filter { it.failed }
        "Running" -> all.filter { it.running }
        "Backups" -> all.filter { it.type == "vzdump" }
        else -> all
    }
    val now = System.currentTimeMillis() / 1000
    RefreshList {
        item {
            TopBar("Tasks", onBack = { nav.popBackStack() })
            Row(Modifier.horizontalScroll(rememberScrollState()).padding(bottom = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("All", "Failed", "Running", "Backups").forEach { f ->
                    val n = when (f) { "Failed" -> all.count { it.failed }; "Running" -> all.count { it.running }; else -> null }
                    FilterChip(filter == f, { filter = f }, label = { Text(if (n != null && n > 0) "$f $n" else f) })
                }
            }
            LabCard {
                if (shown.isEmpty()) Text(if (all.isEmpty()) "No tasks yet, or the token can't read them." else "None.", Modifier.padding(16.dp), color = t.textDim)
                shown.take(200).forEachIndexed { i, task ->
                    if (i > 0) Divider()
                    TaskRow(task, now)
                }
            }
        }
    }
}

/** A task's log, followed while it runs. */
@Composable
fun TaskLogScreen(clusterId: String, node: String, upid: String) {
    val nav = LocalNav.current
    val t = LocalTones.current
    val ctx = LocalContext.current
    val snackbar = LocalSnackbar.current
    val scope = rememberCoroutineScope()
    val task = labSnapshot().clusters[clusterId]?.tasks?.firstOrNull { it.upid == upid }
    var lines by remember { mutableStateOf<List<String>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(upid) {
        while (true) {
            val c = lab.client(clusterId) ?: break
            val done = try {
                val (l, finished) = c.taskLog(node, upid)
                lines = l; error = null; finished
            } catch (e: Exception) { error = e.message ?: e.javaClass.simpleName; true }
            if (done) break
            delay(2_000)
        }
    }
    Column(Modifier.fillMaxSize()) {
        TopBar(task?.let { taskTitle(it) } ?: "Task log", onBack = { nav.popBackStack() }) {
            IconButton(onClick = {
                (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("task log", lines.orEmpty().joinToString("\n")))
                scope.launch { snackbar.showSnackbar("Log copied") }
            }, enabled = !lines.isNullOrEmpty()) { Icon(Icons.Outlined.ContentCopy, "Copy log") }
        }
        if (task != null) Column(Modifier.padding(horizontal = 16.dp)) {
            val now = System.currentTimeMillis() / 1000
            StatusLabel(task.health(), task.statusText(now))
            Text("$node · ${task.user} · " + java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT).format(java.util.Date(task.start * 1000)),
                color = t.textDim, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(bottom = 8.dp))
        }
        error?.let { Column(Modifier.padding(16.dp)) { ErrorCard(it) } }
        when (val l = lines) {
            null -> if (error == null) Text("Loading…", color = t.textDim, modifier = Modifier.padding(16.dp))
            else -> SelectionContainer {
                LazyColumn(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
                    items(l) { line ->
                        Text(line, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall,
                            color = if (line.startsWith("ERROR") || line.contains("TASK ERROR")) t.bad else t.text)
                    }
                }
            }
        }
    }
}
