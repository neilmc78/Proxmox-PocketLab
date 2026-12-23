package dev.pocketlab.ui.screens

import android.content.Context
import android.content.ContextWrapper
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Fingerprint
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Upload
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import dev.pocketlab.data.AppConfig
import dev.pocketlab.data.SettingsFile
import dev.pocketlab.security.AppLock
import dev.pocketlab.ui.LocalSnackbar
import dev.pocketlab.ui.components.ConfirmSheet
import dev.pocketlab.ui.components.Divider
import dev.pocketlab.ui.components.NavRow
import dev.pocketlab.ui.components.Sheet
import dev.pocketlab.ui.theme.LocalTones
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private fun Context.fragmentActivity(): FragmentActivity? {
    var c: Context? = this
    while (c is ContextWrapper) { if (c is FragmentActivity) return c; c = c.baseContext }
    return null
}

/** Covers the app while it's locked. The app stays composed underneath, so unlocking returns to where you were. */
@Composable
fun LockGate(content: @Composable () -> Unit) {
    val cfg = labConfig()
    val locked by AppLock.locked.collectAsState()
    Box(Modifier.fillMaxSize()) {
        content()
        if (cfg.appLock && locked) LockScreen()
    }
}

@Composable
private fun LockScreen() {
    val t = LocalTones.current
    val ctx = LocalContext.current
    var error by remember { mutableStateOf<String?>(null) }
    fun ask() {
        val activity = ctx.fragmentActivity() ?: return
        runCatching {
            AppLock.prompt(activity, "Unlock Pocketlab", "Confirm it's you") { ok, why -> if (ok) AppLock.unlock() else error = why }
        }.onFailure { error = it.message }
    }
    LaunchedEffect(Unit) { ask() }
    // Opaque and swallowing touches: nothing behind it can be seen or tapped.
    Column(
        Modifier.fillMaxSize().background(t.bg)
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
    ) {
        Icon(Icons.Outlined.Lock, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(56.dp))
        Spacer(Modifier.height(16.dp))
        Text("Pocketlab is locked", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, color = t.text)
        error?.let { Text(it, color = t.textDim, modifier = Modifier.padding(top = 8.dp)) }
        Spacer(Modifier.height(24.dp))
        Button(onClick = { error = null; ask() }) { Icon(Icons.Outlined.Fingerprint, null); Spacer(Modifier.width(8.dp)); Text("Unlock") }
    }
}

/** Settings → Security: the lock switch. Turning it on asks for the fingerprint first, so it can't lock you out. */
@Composable
fun AppLockRow() {
    val t = LocalTones.current
    val ctx = LocalContext.current
    val snackbar = LocalSnackbar.current
    val scope = rememberCoroutineScope()
    val cfg = labConfig()
    Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Fingerprint lock")
            Text("Asks for your fingerprint (or the phone's PIN) when you open the app, and after a minute in the background.",
                color = t.textDim, style = MaterialTheme.typography.bodySmall)
        }
        Spacer(Modifier.width(12.dp))
        Switch(cfg.appLock, onCheckedChange = { on ->
            if (!on) { lab.store.update { it.copy(appLock = false) }; AppLock.setEnabled(false); return@Switch }
            val reason = AppLock.unavailableReason(ctx)
            val activity = ctx.fragmentActivity()
            if (reason != null || activity == null) { scope.launch { snackbar.showSnackbar(reason ?: "Can't ask for a fingerprint here") }; return@Switch }
            AppLock.prompt(activity, "Turn on fingerprint lock", "Confirm it's you") { ok, why ->
                if (ok) { lab.store.update { it.copy(appLock = true) }; AppLock.setEnabled(true) }
                else if (why != null) scope.launch { snackbar.showSnackbar(why) }
            }
        })
    }
}

/** Settings → Settings backup: export to a passphrase-protected file, import from one. */
@Composable
fun SettingsBackupRows() {
    val ctx = LocalContext.current
    val snackbar = LocalSnackbar.current
    val scope = rememberCoroutineScope()
    var exportSheet by remember { mutableStateOf(false) }
    var importText by remember { mutableStateOf<String?>(null) }
    var pendingExport by remember { mutableStateOf<String?>(null) }

    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val text = pendingExport
        pendingExport = null
        if (uri == null || text == null) return@rememberLauncherForActivityResult
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching { ctx.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(text.toByteArray()) } }.isSuccess
            }
            snackbar.showSnackbar(if (ok) "Settings exported" else "Couldn't write the file")
        }
    }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val text = withContext(Dispatchers.IO) {
                runCatching { ctx.contentResolver.openInputStream(uri)!!.use { it.readBytes().takeIf { b -> b.size < 4_000_000 }?.toString(Charsets.UTF_8) } }.getOrNull()
            }
            if (text == null) snackbar.showSnackbar("Couldn't read that file") else importText = text
        }
    }

    NavRow("Export settings", "Clusters, hosts, keys and snippets in one file, locked with a passphrase you choose",
        icon = Icons.Outlined.Upload, onClick = { exportSheet = true }, trailing = {})
    Divider()
    NavRow("Import settings", "Restore from an exported file. Replaces what's here.",
        icon = Icons.Outlined.Download, onClick = { open.launch(arrayOf("application/json", "application/octet-stream", "text/plain", "*/*")) }, trailing = {})

    if (exportSheet) ExportSheet(onDismiss = { exportSheet = false }) { text ->
        exportSheet = false
        pendingExport = text
        save.launch("pocketlab-settings-" + java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.ROOT).format(java.util.Date()) + ".json")
    }
    importText?.let { text -> ImportSheet(text, outer = scope, onDismiss = { importText = null }) }
}

@Composable
private fun PassField(value: String, label: String, onChange: (String) -> Unit) =
    OutlinedTextField(value, onChange, Modifier.fillMaxWidth(), label = { Text(label) }, singleLine = true,
        visualTransformation = PasswordVisualTransformation(), keyboardOptions = SecretKeyboard)

@Composable
private fun ExportSheet(onDismiss: () -> Unit, onReady: (String) -> Unit) {
    val t = LocalTones.current
    val scope = rememberCoroutineScope()
    var pass by remember { mutableStateOf("") }
    var again by remember { mutableStateOf("") }
    var working by remember { mutableStateOf(false) }
    val tooShort = pass.length < SettingsFile.MIN_PASSPHRASE
    val mismatch = again.isNotEmpty() && again != pass
    Sheet(onDismiss) {
        Text("Export settings", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(8.dp))
        Text("The file holds your API tokens and SSH private keys, encrypted with this passphrase. Keep the passphrase somewhere safe: without it the file can't be opened, by you or anyone.",
            color = t.textDim, style = MaterialTheme.typography.bodySmall)
        Spacer(Modifier.height(12.dp))
        PassField(pass, "Passphrase (at least ${SettingsFile.MIN_PASSPHRASE} characters)") { pass = it }
        Spacer(Modifier.height(8.dp))
        PassField(again, "Passphrase again") { again = it }
        if (mismatch) Text("The two don't match.", color = t.bad, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp))
        Spacer(Modifier.height(16.dp))
        Button(onClick = {
            working = true
            scope.launch {
                val cfg = lab.store.config.value
                val text = withContext(Dispatchers.Default) { SettingsFile.export(cfg, pass.toCharArray()) }
                working = false
                onReady(text)
            }
        }, enabled = !tooShort && again == pass && !working, modifier = Modifier.fillMaxWidth()) {
            Text(if (working) "Encrypting…" else "Choose where to save")
        }
    }
}

@Composable
private fun ImportSheet(text: String, outer: kotlinx.coroutines.CoroutineScope, onDismiss: () -> Unit) {
    val t = LocalTones.current
    val snackbar = LocalSnackbar.current
    val scope = rememberCoroutineScope()
    var pass by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var working by remember { mutableStateOf(false) }
    var opened by remember { mutableStateOf<AppConfig?>(null) }

    opened?.let { imported ->
        ConfirmSheet(
            title = "Replace your settings?", target = "Settings file", targetSub = SettingsFile.summary(imported),
            explanation = "Everything here now (${SettingsFile.summary(lab.store.config.value)}) is replaced by the file's contents. Open terminal sessions are closed.",
            confirmLabel = "Replace settings", destructive = true,
            onConfirm = {
                // This phone's own choices stay: its lock and screenshot settings aren't the old phone's business.
                lab.store.update { cur -> imported.copy(appLock = cur.appLock, allowScreenshots = cur.allowScreenshots) }
                dev.pocketlab.ssh.TerminalSessions.sessions.value.forEach { dev.pocketlab.ssh.TerminalSessions.close(it.id) }
                lab.forgetConnections()
                // The settings screen's scope: this sheet is gone by the time the refresh finishes.
                outer.launch { snackbar.showSnackbar("Settings imported"); lab.refresh(wait = true) }
            },
            onDismiss = onDismiss,
        )
        return
    }
    Sheet(onDismiss) {
        Text("Import settings", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(12.dp))
        PassField(pass, "Passphrase") { pass = it; error = null }
        error?.let { Text(it, color = t.bad, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp)) }
        Spacer(Modifier.height(16.dp))
        Button(onClick = {
            working = true
            scope.launch {
                try { opened = withContext(Dispatchers.Default) { SettingsFile.import(text, pass.toCharArray()) } }
                catch (e: Exception) { error = e.message ?: "Couldn't open the file" }
                finally { working = false }
            }
        }, enabled = pass.isNotEmpty() && !working, modifier = Modifier.fillMaxWidth()) { Text(if (working) "Opening…" else "Open") }
        TextButton(onClick = onDismiss, Modifier.fillMaxWidth()) { Text("Cancel") }
    }
}
