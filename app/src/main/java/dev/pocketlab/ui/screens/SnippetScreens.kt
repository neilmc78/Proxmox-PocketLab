package dev.pocketlab.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.pocketlab.data.Snippet
import dev.pocketlab.data.SnippetScope
import dev.pocketlab.ssh.TerminalSession
import dev.pocketlab.ui.LocalNav
import dev.pocketlab.ui.LocalSnackbar
import dev.pocketlab.ui.Routes
import dev.pocketlab.ui.components.Divider
import dev.pocketlab.ui.components.LabCard
import dev.pocketlab.ui.components.TopBar
import dev.pocketlab.ui.theme.LocalTones
import kotlinx.coroutines.launch

private fun copyToClipboard(ctx: Context, text: String) =
    (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("command", text))

private fun scopeLabel(s: SnippetScope) = when (s) {
    SnippetScope.EVERYWHERE -> "Everywhere"
    SnippetScope.NODES -> "Proxmox nodes"
    SnippetScope.NOT_NODES -> "Not on nodes"
}

/** Terminal → snippets: tap types the command (and presses Enter if the snippet says so); long-press for more. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SnippetsSheet(session: TerminalSession, onDismiss: () -> Unit) {
    val nav = LocalNav.current
    val cfg = labConfig()
    val node = session.isNodeShell
    val shown = cfg.snippets.filter { it.offeredOn(node) }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        SnippetList(shown,
            onType = { sn, enter -> session.type(sn.command, enter); onDismiss() },
            onEdit = { sn -> onDismiss(); nav.navigate(Routes.editSnippet(sn.id)) },
            onManage = { onDismiss(); nav.navigate("snippets") },
            hiddenCount = cfg.snippets.size - shown.size)
    }
}

/** The sheet's contents, separate so tests can show it without a live terminal. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun SnippetList(
    snippets: List<Snippet>,
    onType: (Snippet, Boolean) -> Unit,
    onEdit: (Snippet) -> Unit,
    onManage: () -> Unit,
    hiddenCount: Int = 0,
) {
    val t = LocalTones.current
    val ctx = LocalContext.current
    val snackbar = LocalSnackbar.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    Column(Modifier.fillMaxWidth().padding(bottom = 16.dp)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Snippets", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            TextButton(onClick = onManage) { Text("Manage") }
        }
        Text("Tap to type it · ⏎ runs straight away · hold for more", color = t.textDim, style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(horizontal = 20.dp))
        if (snippets.isEmpty()) Text(if (hiddenCount > 0) "None for this shell. $hiddenCount only show on other kinds of shell." else "No snippets yet. Add some in Manage.",
            color = t.textDim, modifier = Modifier.padding(20.dp))
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 520.dp).padding(top = 8.dp)) {
            items(snippets, key = { it.id }) { sn ->
                var menu by remember { mutableStateOf(false) }
                Box {
                    Row(Modifier.fillMaxWidth().combinedClickable(onClick = { onType(sn, sn.runNow) }, onLongClick = { menu = true })
                        .padding(horizontal = 20.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(sn.name, color = t.text, fontWeight = FontWeight.Medium)
                            Text(sn.command, color = t.textDim, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall,
                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                        if (sn.runNow) Text("⏎", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold, modifier = Modifier.padding(start = 12.dp))
                    }
                    DropdownMenu(menu, { menu = false }) {
                        if (sn.runNow) DropdownMenuItem({ Text("Type without running") }, onClick = { menu = false; onType(sn, false) })
                        else DropdownMenuItem({ Text("Run now") }, onClick = { menu = false; onType(sn, true) })
                        DropdownMenuItem({ Text("Copy") }, onClick = {
                            menu = false; copyToClipboard(ctx, sn.command)
                            scope.launch { snackbar.showSnackbar("Copied") }
                        })
                        DropdownMenuItem({ Text("Edit") }, onClick = { menu = false; onEdit(sn) })
                    }
                }
            }
        }
    }
}

/** Settings → Snippets: order, add, edit. */
@Composable
fun SnippetsScreen() {
    val nav = LocalNav.current
    val t = LocalTones.current
    val cfg = labConfig()
    var confirmRestore by remember { mutableStateOf(false) }
    fun move(i: Int, by: Int) = lab.store.update { c ->
        val l = c.snippets.toMutableList()
        val j = i + by
        if (j in l.indices) { val x = l[i]; l[i] = l[j]; l[j] = x }
        c.copy(snippets = l)
    }
    RefreshList(onRefresh = {}) {
        item {
            TopBar("Snippets", onBack = { nav.popBackStack() })
            Text("Quick commands and scripts for the terminal: open one from the ⚡ at the top of a session. They're stored encrypted with the rest of the app's data.",
                color = t.textDim, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(bottom = 12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(onClick = { nav.navigate(Routes.editSnippet()) }, Modifier.weight(1f)) {
                    Icon(Icons.Outlined.Add, null); Spacer(Modifier.width(6.dp)); Text("Add snippet")
                }
                OutlinedButton(onClick = { confirmRestore = true }, Modifier.weight(1f)) { Text("Add starters") }
            }
            Spacer(Modifier.padding(6.dp))
            LabCard {
                if (cfg.snippets.isEmpty()) Text("No snippets.", Modifier.padding(16.dp), color = t.textDim)
                cfg.snippets.forEachIndexed { i, sn ->
                    if (i > 0) Divider()
                    Row(Modifier.fillMaxWidth().clickable { nav.navigate(Routes.editSnippet(sn.id)) }
                        .padding(start = 16.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(sn.name, color = t.text, fontWeight = FontWeight.Medium)
                            Text(sn.command.lineSequence().first() + (if (sn.command.contains('\n')) " …" else ""),
                                color = t.textDim, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                            val tags = listOfNotNull(if (sn.runNow) "Runs on tap" else null, if (sn.scope != SnippetScope.EVERYWHERE) scopeLabel(sn.scope) else null)
                            if (tags.isNotEmpty()) Text(tags.joinToString(" · "), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelSmall)
                        }
                        IconButton(onClick = { move(i, -1) }, enabled = i > 0) { Icon(Icons.Outlined.KeyboardArrowUp, "Move ${sn.name} up") }
                        IconButton(onClick = { move(i, 1) }, enabled = i < cfg.snippets.lastIndex) { Icon(Icons.Outlined.KeyboardArrowDown, "Move ${sn.name} down") }
                    }
                }
            }
        }
    }
    if (confirmRestore) AlertDialog(
        onDismissRequest = { confirmRestore = false },
        title = { Text("Add starters?") },
        text = { Text("Adds the built-in commands you don't already have (matched by command). Nothing is removed or changed.") },
        confirmButton = { TextButton(onClick = {
            confirmRestore = false
            lab.store.update { c ->
                val have = c.snippets.map { it.command.trim() }.toSet()
                val ids = c.snippets.map { it.id }.toSet()
                // An edited starter keeps its id, so a re-added original gets a fresh one (ids are list keys).
                c.copy(snippets = c.snippets + Snippet.starters().filter { it.command.trim() !in have }
                    .map { if (it.id in ids) it.copy(id = java.util.UUID.randomUUID().toString()) else it })
            }
        }) { Text("Add") } },
        dismissButton = { TextButton(onClick = { confirmRestore = false }) { Text("Cancel") } },
    )
}

/** Add or edit one snippet. */
@Composable
fun EditSnippetScreen(id: String?) {
    val nav = LocalNav.current
    val t = LocalTones.current
    val cfg = labConfig()
    val existing = cfg.snippets.firstOrNull { it.id == id }
    var name by remember { mutableStateOf(existing?.name ?: "") }
    var command by remember { mutableStateOf(existing?.command ?: "") }
    var runNow by remember { mutableStateOf(existing?.runNow ?: false) }
    var scope by remember { mutableStateOf(existing?.scope ?: SnippetScope.EVERYWHERE) }
    var confirmDelete by remember { mutableStateOf(false) }
    val valid = command.isNotBlank()

    Column(Modifier.fillMaxSize().imePadding().navigationBarsPadding()) {
        TopBar(if (existing == null) "Add snippet" else "Edit snippet", onBack = { nav.popBackStack() })
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), label = { Text("Name") }, singleLine = true,
                placeholder = { Text("e.g. Restart Jellyfin") },
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences))
            OutlinedTextField(command, { command = it }, Modifier.fillMaxWidth().heightIn(min = 140.dp).testTag("snippet-command"),
                label = { Text("Command or script") }, placeholder = { Text("systemctl restart jellyfin") },
                textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, capitalization = KeyboardCapitalization.None))
            Text("Several lines are fine: they're pasted as one block, so nothing runs until it's all there.",
                color = t.textDim, style = MaterialTheme.typography.bodySmall)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Run immediately", color = t.text)
                    Text("Press Enter after typing it. Leave off for anything you'd want to check first.",
                        color = t.textDim, style = MaterialTheme.typography.bodySmall)
                }
                Switch(runNow, { runNow = it })
            }
            Text("Show on", color = t.text)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SnippetScope.entries.forEach { s -> FilterChip(scope == s, { scope = s }, label = { Text(scopeLabel(s)) }) }
            }
            Text(when (scope) {
                SnippetScope.EVERYWHERE -> "Every terminal."
                SnippetScope.NODES -> "Only a Proxmox node's own shell, e.g. pct and qm commands."
                SnippetScope.NOT_NODES -> "Containers, VMs and other hosts, not a node's own shell."
            }, color = t.textDim, style = MaterialTheme.typography.bodySmall)
            Button(onClick = {
                val sn = (existing ?: Snippet(name = "", command = "")).copy(
                    name = name.trim().ifEmpty { command.trim().lineSequence().first().take(40) },
                    command = command.trimEnd(), runNow = runNow, scope = scope)
                lab.store.update { c ->
                    c.copy(snippets = if (existing == null) c.snippets + sn else c.snippets.map { if (it.id == sn.id) sn else it })
                }
                nav.popBackStack()
            }, enabled = valid, modifier = Modifier.fillMaxWidth()) { Text("Save") }
            if (existing != null) TextButton(onClick = { confirmDelete = true }, Modifier.fillMaxWidth()) {
                Text("Delete snippet", color = t.bad)
            }
        }
    }
    if (confirmDelete && existing != null) AlertDialog(
        onDismissRequest = { confirmDelete = false },
        title = { Text("Delete ${existing.name}?") },
        confirmButton = { TextButton(onClick = {
            confirmDelete = false
            lab.store.update { c -> c.copy(snippets = c.snippets.filterNot { it.id == existing.id }) }
            nav.popBackStack()
        }) { Text("Delete", color = t.bad) } },
        dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
    )
}
