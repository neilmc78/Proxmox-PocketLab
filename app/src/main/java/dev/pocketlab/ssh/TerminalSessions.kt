package dev.pocketlab.ssh

import android.os.Looper
import androidx.compose.ui.graphics.Color
import dev.pocketlab.data.SshHost
import dev.pocketlab.data.SshKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import android.os.Handler
import java.util.concurrent.atomic.AtomicInteger
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.connection.channel.direct.Session
import org.connectbot.terminal.TerminalEmulator
import org.connectbot.terminal.TerminalEmulatorFactory
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.Executors

sealed interface TermState {
    data object Connecting : TermState
    data object Connected : TermState
    data class HostKey(val error: HostKeyException) : TermState
    data class Closed(val reason: String?) : TermState
}

/**
 * One interactive SSH session bound to a terminal emulator. Lives in [TerminalSessions], not in a
 * screen, so it survives navigation and rotation. Uses its own SSH connection so a dropped pooled
 * connection never kills an open shell (and vice versa).
 */
class TerminalSession(
    val title: String,
    val host: SshHost,
    private val keys: List<SshKey>,
    /** Command to run instead of a login shell (e.g. `qm terminal 202`). */
    val command: String?,
    fg: Color, bg: Color,
    /** tmux session to run in (and reattach to on reconnect); null for a plain shell. */
    val tmuxName: String? = null,
) {
    val id: String = UUID.randomUUID().toString()
    /** The keys this session logs in with, to end its tmux session after it's closed. */
    internal val keysForCleanup: List<SshKey> get() = keys
    private val _state = MutableStateFlow<TermState>(TermState.Connecting)
    val state: StateFlow<TermState> = _state.asStateFlow()

    private val writer = Executors.newSingleThreadExecutor { r -> Thread(r, "term-writer").apply { isDaemon = true } }

    /** One live connection attempt. A new connect or a close bumps [generation]; stale attempts tear themselves down. */
    private class Conn(val client: SSHClient, val resize: (Int, Int) -> Unit, val out: OutputStream)
    private val generation = AtomicInteger(0)
    @Volatile private var conn: Conn? = null
    @Volatile private var job: Job? = null
    @Volatile private var disposed = false
    @Volatile private var cols = 80
    @Volatile private var rows = 24

    val emulator: TerminalEmulator = TerminalEmulatorFactory.create(
        looper = Looper.getMainLooper(),
        initialRows = rows, initialCols = cols,
        defaultForeground = fg, defaultBackground = bg,
        onKeyboardInput = { bytes -> send(bytes) },
        onResize = { d ->
            cols = d.columns; rows = d.rows
            exec { conn?.resize?.invoke(d.columns, d.rows) }
        },
        autoDetectUrls = true,
    )

    private fun exec(block: () -> Unit) {
        if (disposed) return
        runCatching { writer.execute { runCatching(block) } }
    }

    fun send(bytes: ByteArray) = exec { conn?.out?.apply { write(bytes); flush() } }

    /** A Proxmox node's own shell (not an LXC console or a guest's terminal on it). */
    val isNodeShell: Boolean get() = host.proxmoxNode != null && host.pctVmid == null && command == null

    /**
     * Types [text] at the prompt as a paste (bracketed when the shell asks for it, so a multi-line
     * script isn't run line by line as it arrives), then presses Enter if [enter].
     */
    fun type(text: String, enter: Boolean) {
        val body = text.replace("\r\n", "\n").trimEnd('\n')
        if (body.isEmpty()) return
        emulator.pasteText(body)
        if (enter) emulator.dispatchKey(0, org.connectbot.terminal.VTermKey.ENTER)
    }

    fun connect(scope: CoroutineScope) {
        if (disposed) return
        val myGen = generation.incrementAndGet()
        job?.cancel()
        conn?.client?.let { c -> exec { c.close() } }
        conn = null
        _state.value = TermState.Connecting
        job = scope.launch(Dispatchers.IO) {
            var client: SSHClient? = null
            try {
                val c = SshPool.open(host, keys)
                client = c
                if (generation.get() != myGen) return@launch // closed or superseded while connecting
                val s = c.startSession()
                s.allocatePTY("xterm-256color", cols, rows, 0, 0, emptyMap())
                val input: java.io.InputStream
                val command = tmuxName?.let { Tmux.wrap(it, command) } ?: command
                if (command == null) {
                    val sh = s.startShell()
                    conn = Conn(c, { w, h -> sh.changeWindowDimensions(w, h, 0, 0) }, sh.outputStream)
                    input = sh.inputStream
                } else {
                    val cmd = s.exec(command)
                    conn = Conn(c, { w, h -> (cmd as? Session.Shell)?.changeWindowDimensions(w, h, 0, 0) }, cmd.outputStream)
                    input = cmd.inputStream
                }
                if (generation.get() != myGen) return@launch
                _state.value = TermState.Connected
                val buf = ByteArray(16 * 1024)
                while (generation.get() == myGen) {
                    val n = input.read(buf)
                    if (n < 0) break
                    emulator.writeInput(buf, 0, n)
                }
                if (generation.get() == myGen) _state.value = TermState.Closed("Session ended")
            } catch (e: HostKeyException) {
                if (generation.get() == myGen) _state.value = TermState.HostKey(e)
            } catch (e: Exception) {
                if (generation.get() == myGen) _state.value = TermState.Closed(e.message ?: e.javaClass.simpleName)
            } finally {
                runCatching { client?.close() }
                if (generation.get() == myGen) conn = null
            }
        }
    }

    fun close(reason: String = "Disconnected") {
        generation.incrementAndGet()
        job?.cancel()
        val c = conn?.client
        conn = null
        // Closing the client unblocks the reader; do it off the main thread.
        if (c != null) Thread { runCatching { c.close() } }.apply { isDaemon = true }.start()
        _state.update { if (it is TermState.Closed) it else TermState.Closed(reason) }
    }

    /** Final teardown: connection, writer thread, and the emulator's native state. */
    fun dispose() {
        close()
        disposed = true
        writer.shutdown()
        // Let any screen still showing this emulator leave composition before freeing native memory.
        Handler(Looper.getMainLooper()).postDelayed({ runCatching { emulator.close() } }, 2_000)
    }
}

/**
 * Runs a terminal inside tmux so it outlives the connection: reconnecting reattaches to the same
 * session with everything still running. Falls back to the plain shell or command (with a note)
 * where tmux isn't installed. Wrapped in sh -c so it works whatever the login shell is.
 */
object Tmux {
    fun wrap(name: String, command: String?): String {
        val run = command?.let { " " + q(it) } ?: ""
        val fallback = command?.let { "exec sh -c " + q(it) } ?: "exec \"\${SHELL:-/bin/sh}\" -l"
        // Create the session if it isn't there (an existing one is just reattached), then attach. Before
        // attaching, tell tmux not to use the alternate screen for xterm clients: its output then
        // scrolls into the app's own scrollback, so swiping up scrolls back (the app's terminal has no
        // mouse support for tmux's own scrolling). Added once per tmux server, never duplicated.
        val script = "if command -v tmux >/dev/null 2>&1; then " +
            "tmux new-session -d -s ${q(name)}$run 2>/dev/null; " +
            "tmux show -sv terminal-overrides 2>/dev/null | grep -qF 'smcup@' || tmux set -sa terminal-overrides ',xterm*:smcup@:rmcup@'; " +
            "exec tmux attach -t ${q("=$name")}; " +
            "else printf '%s\\r\\n' 'tmux is not installed here: this session ends if the connection drops (apt install tmux to keep it).'; $fallback; fi"
        return "sh -c " + q(script)
    }

    /**
     * Installs tmux with whichever package manager the host has (apt on Proxmox), through sudo -n
     * when not root. Tries without refreshing the package lists first: on a Proxmox node without a
     * subscription the enterprise repo makes `apt-get update` complain even when the rest works.
     */
    fun installCommand(root: Boolean): String {
        // sudo drops the environment, so the non-interactive flag goes on the command itself.
        val s = if (root) "env DEBIAN_FRONTEND=noninteractive " else "sudo -n env DEBIAN_FRONTEND=noninteractive "
        val script =
            "if command -v apt-get >/dev/null 2>&1; then ${s}apt-get install -y tmux || { ${s}apt-get update; ${s}apt-get install -y tmux; }; " +
            "elif command -v dnf >/dev/null 2>&1; then ${s}dnf install -y tmux; " +
            "elif command -v apk >/dev/null 2>&1; then ${s}apk add tmux; " +
            "else echo 'No apt, dnf or apk here: install tmux by hand.' >&2; exit 1; fi"
        return "sh -c " + q(script)
    }

    /** Ends one tmux session by its exact name (=: no prefix matching onto another session). */
    fun killCommand(name: String) = "tmux kill-session -t ${q("=$name")} 2>/dev/null; true"

    /** "pocketlab-tkep2-console": letters, digits and dashes only (tmux treats . and : specially). */
    fun baseName(title: String) =
        "pocketlab-" + title.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(40).ifEmpty { "shell" }

    private fun q(s: String) = "'" + s.replace("'", "'\\''") + "'"
}

object TerminalSessions {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _sessions = MutableStateFlow<List<TerminalSession>>(emptyList())
    val sessions: StateFlow<List<TerminalSession>> = _sessions.asStateFlow()

    fun open(title: String, host: SshHost, keys: List<SshKey>, command: String?, fg: Color, bg: Color, tmux: Boolean = false): TerminalSession {
        // Same target opened twice in the app: a second tmux session, not a mirror of the first.
        // After the app restarts, the first one opened takes the plain name back and reattaches.
        val tmuxName = if (!tmux) null else Tmux.baseName(title).let { base ->
            val taken = _sessions.value.mapNotNull { it.tmuxName }.toSet()
            generateSequence(1) { it + 1 }.map { if (it == 1) base else "$base-$it" }.first { it !in taken }
        }
        val s = TerminalSession(title, host, keys, command, fg, bg, tmuxName)
        _sessions.update { it + s }
        s.connect(scope)
        KeepAlive.sync(_sessions.value.size)
        return s
    }

    fun reconnect(s: TerminalSession) = s.connect(scope)

    fun get(id: String) = _sessions.value.firstOrNull { it.id == id }

    /**
     * Closes a terminal. [endShell] (the user closing it on purpose) also ends its tmux session on the
     * server: otherwise every closed terminal would leave a detached shell running there for good.
     * Timeouts, imports and "Disconnect all" leave it, so the session can be picked up again.
     */
    fun close(id: String, endShell: Boolean = false) {
        timedOut -= id
        val s = _sessions.value.firstOrNull { it.id == id }
        if (endShell && s?.tmuxName != null) {
            val host = s.host; val keys = s.keysForCleanup; val name = s.tmuxName
            // Its own connection: "Close all connections" drops the pooled ones right after this.
            scope.launch {
                runCatching {
                    SshPool.open(host, keys).use { c ->
                        c.startSession().use { ss -> ss.exec(Tmux.killCommand(name)).join(15, java.util.concurrent.TimeUnit.SECONDS) }
                    }
                }
            }
        }
        s?.dispose()
        _sessions.update { list -> list.filterNot { it.id == id } }
        KeepAlive.sync(_sessions.value.size)
    }

    fun closeAll() = _sessions.value.map { it.id }.forEach(::close)

    @Volatile private var timeoutJob: Job? = null
    /** Sessions the background timeout disconnected: they reconnect when the app comes back. */
    private val timedOut = java.util.Collections.synchronizedSet(HashSet<String>())

    /**
     * The app went to the background: after [minutes] (0 = never), disconnect every open terminal
     * and stop the keep-alive service. With tmux the shells keep running on the server.
     */
    fun wentToBackground(minutes: Int) {
        timeoutJob?.cancel()
        if (minutes <= 0 || _sessions.value.isEmpty()) return
        timeoutJob = scope.launch {
            kotlinx.coroutines.delay(minutes * 60_000L)
            disconnectForTimeout(minutes)
        }
    }

    internal fun disconnectForTimeout(minutes: Int) {
        _sessions.value.forEach { s ->
            if (s.state.value !is TermState.Closed) {
                timedOut += s.id
                s.close("Disconnected after $minutes min in the background")
            }
        }
        KeepAlive.sync(0)
    }

    /** Back in the app: cancel the timer, and reconnect what it disconnected. */
    fun cameToForeground() {
        timeoutJob?.cancel()
        timeoutJob = null
        val again = synchronized(timedOut) { timedOut.toList().also { timedOut.clear() } }
        again.forEach { id -> get(id)?.let(::reconnect) }
        if (again.isNotEmpty()) KeepAlive.sync(_sessions.value.size)
    }

    /** Starts or updates the keep-alive notification; set by the app (none in unit tests). */
    object KeepAlive { @Volatile var sync: (Int) -> Unit = {} }
}
