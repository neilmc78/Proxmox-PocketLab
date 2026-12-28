package dev.pocketlab

import dev.pocketlab.data.AppConfig
import dev.pocketlab.data.Lab
import dev.pocketlab.data.ProxmoxCluster
import dev.pocketlab.data.SecureStore
import dev.pocketlab.data.SshHost
import dev.pocketlab.ssh.HostStatsProbe
import dev.pocketlab.ui.screens.hostForNode
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.KeyStoreException
import javax.crypto.spec.SecretKeySpec

class ReviewFixesTest {
    /** Guest notes: HTML passes through untouched; Markdown becomes simple HTML with line breaks kept. */
    @Test fun notesToHtml() {
        val html = "<div align='center'><h2>Overseerr LXC</h2></div>"
        assertEquals(html, dev.pocketlab.ui.screens.notesToHtml(html))
        val md = dev.pocketlab.ui.screens.notesToHtml("# Media\n**Port** 5055 and *fast*\n- [Docs](https://docs.example.com)\n1 < 2 `code`")
        assertTrue(md, md.contains("<b><big>Media</big></b><br>"))
        assertTrue(md, md.contains("<b>Port</b> 5055 and <i>fast</i>"))
        assertTrue(md, md.contains("• <a href=\"https://docs.example.com\">Docs</a>"))
        assertTrue(md, md.contains("1 &lt; 2 <tt>code</tt>"))                        // plain text is escaped
    }

    /** Installing the phone's key in an LXC: user and key are arguments, never part of the script. */
    @Test fun lxcInstallKeyCommandIsSafe() {
        val key = "ssh-ed25519 AAAAC3Nza phone's key"
        val cmd = dev.pocketlab.ssh.lxcInstallKeyCommand(117, "root", key, sudo = false)
        assertTrue(cmd, cmd.startsWith("pct exec 117 -- sh -c '"))
        assertTrue(cmd, cmd.endsWith(" sh 'root' 'ssh-ed25519 AAAAC3Nza phone'\\''s key'"))
        assertTrue(dev.pocketlab.ssh.lxcInstallKeyCommand(117, "neil", key, sudo = true).startsWith("sudo -n pct exec 117"))
        for (bad in listOf("root; rm -rf /", "Neil", "", "a b", "\$(id)")) {
            assertTrue(bad, runCatching { dev.pocketlab.ssh.lxcInstallKeyCommand(117, bad, key, false) }.isFailure)
        }
    }

    /** The install script itself, run against a throwaway home: creates ~/.ssh, adds the key once. */
    @Test fun lxcInstallKeyScriptWorks() {
        // Run as the current user (chown to someone else would need root) against a fake passwd.
        val me = System.getProperty("user.name")
        val home = File(dir, "home").apply { mkdirs() }
        val passwd = File(dir, "passwd").apply { writeText("$me:x:1000:1000::${home.path}:/bin/sh\n") }
        val script = dev.pocketlab.ssh.installKeyScript(passwd.path)
        fun run(user: String): Int {
            val p = ProcessBuilder("sh", "-c", script, "sh", user, "ssh-ed25519 AAAA k").redirectErrorStream(true).start()
            p.inputStream.readBytes(); return p.waitFor()
        }
        assertEquals(0, run(me)); assertEquals(0, run(me))
        assertEquals(listOf("ssh-ed25519 AAAA k"), File(home, ".ssh/authorized_keys").readLines())   // added once, not twice
        assertEquals(3, run("nobodyhere"))                                                          // unknown user: refused
    }

    /** The no-guests fix matches the token: the PocketlabPower role for pocketlab@pve, an ACL otherwise. */
    @Test fun noGuestsHintFitsTheToken() {
        val own = dev.pocketlab.ui.screens.noGuestsHint("pocketlab@pve!phone")
        assertTrue(own, own.endsWith("pveum role modify PocketlabPower --append 1 --privs VM.Audit"))
        val other = dev.pocketlab.ui.screens.noGuestsHint("root@pam!tablet")
        assertFalse(other, other.contains("PocketlabPower"))
        assertTrue(other, other.contains("pveum acl modify /vms --tokens 'root@pam!tablet' --roles PVEAuditor"))
        assertTrue(other, other.contains("pveum acl modify /vms --users 'root@pam' --roles PVEAuditor"))
    }

    /** Docker in an LXC runs through the node's SSH host with pct exec; no host of its own is stored. */
    @Test fun lxcDockerGoesThroughTheNode() {
        val node = SshHost(id = "n", name = "proxmox", address = "192.168.68.10", username = "root", proxmoxNode = "proxmox", dockerEnabled = false)
        val cfg = AppConfig(clusters = listOf(ProxmoxCluster(id = "c", name = "lab", baseUrl = "https://192.168.68.10:8006", tokenId = "a@pve!b", tokenSecret = "s")),
            hosts = listOf(node), lxcDocker = listOf(dev.pocketlab.data.LxcDocker("c", 121, "proxmox", "scryer")))
        val h = cfg.lxcDockerHosts().single()
        assertEquals(AppConfig.lxcDockerId("c", 121), h.id)
        assertEquals("scryer", h.name)
        assertEquals("192.168.68.10", h.address)
        assertEquals(121, h.pctVmid)
        assertTrue(h.dockerEnabled)
        assertEquals(2, cfg.allHosts().size)
        assertEquals(1, cfg.hosts.size)                                 // nothing extra stored
        val cmd = dev.pocketlab.docker.DockerClient(h, emptyList()).execCommand("abc")
        assertTrue(cmd, cmd.startsWith("pct exec 121 -- docker exec -it 'abc'"))
        // Non-root node user needs sudo for pct.
        val cmd2 = dev.pocketlab.docker.DockerClient(h.copy(username = "neil"), emptyList()).execCommand("abc")
        assertTrue(cmd2, cmd2.startsWith("sudo -n pct exec 121 -- docker"))
        // Without an SSH host for the node there is nothing to connect through.
        assertTrue(cfg.copy(hosts = emptyList()).lxcDockerHosts().isEmpty())
    }

    /** "docker: command not found" is recognised as Docker missing, other failures aren't. */
    @Test fun dockerMissingIsRecognised() {
        fun r(exit: Int?, err: String) = dev.pocketlab.ssh.ExecResult(exit, "", err)
        assertTrue(dev.pocketlab.docker.dockerMissing(r(127, "bash: line 1: docker: command not found")))
        assertTrue(dev.pocketlab.docker.dockerMissing(r(1, "sh: 1: docker: not found")))
        assertTrue(dev.pocketlab.docker.dockerMissing(r(1, "lxc-attach: 121: attach.c: lxc_attach_run_command: Failed to exec \"docker\"")))
        assertFalse(dev.pocketlab.docker.dockerMissing(r(1, "permission denied while trying to connect to the Docker daemon socket")))
        assertFalse(dev.pocketlab.docker.dockerMissing(r(1, "Cannot connect to the Docker daemon. Is the docker daemon running?")))
    }

    /** "Turn off" clears the host's own switch, or the LXC's Docker entry for an LXC reached through its node. */
    @Test fun turnOffDocker() {
        val store = SecureStore(file) { key }
        val host = SshHost(id = "s", name = "scryer", address = "10.0.0.7", username = "root", dockerEnabled = true)
        val node = SshHost(id = "n", name = "pve", address = "10.0.0.1", username = "root", proxmoxNode = "pve", dockerEnabled = false)
        store.update { AppConfig(clusters = listOf(ProxmoxCluster(id = "c", name = "lab", baseUrl = "https://x", tokenId = "a@pve!b", tokenSecret = "s")),
            hosts = listOf(host, node), lxcDocker = listOf(dev.pocketlab.data.LxcDocker("c", 121, "pve", "web"))) }
        val lab = Lab(store)
        lab.turnOffDocker("s")
        assertFalse(store.config.value.hosts.first { it.id == "s" }.dockerEnabled)
        assertEquals(1, store.config.value.lxcDocker.size)
        lab.turnOffDocker(AppConfig.lxcDockerId("c", 121))
        assertTrue(store.config.value.lxcDocker.isEmpty())
        assertFalse(store.config.value.allowScreenshots)                       // screenshots stay blocked unless turned on
    }

    /** Tailscale IPs in tags: only 100.64.0.0/10; a name with two different IPs is ambiguous and left out. */
    @Test fun tailscaleTags() {
        val R = dev.pocketlab.net.Reach
        assertEquals("100.101.102.103", R.tailscaleIp("100.101.102.103"))
        assertNull(R.tailscaleIp("192.168.68.20"))
        assertNull(R.tailscaleIp("100.200.1.1"))                // outside 100.64/10
        assertNull(R.tailscaleIp("lab"))
        assertNull(R.tailscaleIp("100.64.1.300"))
        val m = R.taggedFrom(listOf("Scryer" to listOf("lab", "100.70.1.2"), "web" to listOf("100.70.1.3"), "web" to listOf("100.70.1.4"), "db" to listOf("db")))
        assertEquals(mapOf("scryer" to "100.70.1.2"), m)
    }

    /** Task types read as words; unknown ones pass through. */
    @Test fun taskLabels() {
        assertEquals("Backup", dev.pocketlab.ui.screens.taskLabel("vzdump"))
        assertEquals("Shut down", dev.pocketlab.ui.screens.taskLabel("vzshutdown"))
        assertEquals("Console", dev.pocketlab.ui.screens.taskLabel("termproxy"))
        assertEquals("cephcreatemon", dev.pocketlab.ui.screens.taskLabel("cephcreatemon"))
        val t = dev.pocketlab.proxmox.PveTask("c", "n", "u", "vzdump", "101", "root@pam", 10, 0, null)
        assertTrue(t.running); assertFalse(t.failed)
        assertTrue(t.copy(end = 20, status = "WARNINGS: 2").ok)
        assertTrue(t.copy(end = 20, status = "job errors").failed)
    }

    /** Settings file: round trip; wrong passphrase, tampered header and foreign files are refused. */
    @Test fun settingsFile() {
        val F = dev.pocketlab.data.SettingsFile
        val cfg = AppConfig(clusters = listOf(ProxmoxCluster(name = "lab", baseUrl = "https://x:8006", tokenId = "a@pve!b", tokenSecret = "s3cret")))
        val text = F.export(cfg, "correct horse".toCharArray())
        assertFalse(text.contains("s3cret"))
        assertEquals(cfg, F.import(text, "correct horse".toCharArray()))
        assertTrue(runCatching { F.import(text, "wrong horse!".toCharArray()) }.exceptionOrNull() is dev.pocketlab.data.SettingsFile.WrongPassphrase)
        val weakened = text.replace("\"iterations\": 600000", "\"iterations\": 100000")
        assertTrue(weakened != text)
        assertTrue(runCatching { F.import(weakened, "correct horse".toCharArray()) }.exceptionOrNull() is dev.pocketlab.data.SettingsFile.WrongPassphrase)
        assertTrue(runCatching { F.import("{\"hello\":1}", "x".toCharArray()) }.exceptionOrNull() is dev.pocketlab.data.SettingsFile.NotASettingsFile)
        assertTrue(runCatching { F.export(cfg, "short".toCharArray()) }.isFailure)
        assertEquals("1 Proxmox cluster · 0 SSH hosts · 0 SSH keys · 13 snippets", F.summary(cfg))
    }

    /** App lock: locked at start when on; relocks only after a minute away; turning it off unlocks. */
    @Test fun appLockTiming() {
        val L = dev.pocketlab.security.AppLock
        L.start(true); assertTrue(L.locked.value)
        L.unlock(); assertFalse(L.locked.value)
        L.wentToBackground(now = 1_000); L.cameToForeground(true, now = 30_000); assertFalse(L.locked.value)
        L.wentToBackground(now = 1_000); L.cameToForeground(true, now = 1_000 + L.GRACE_MS + 1); assertTrue(L.locked.value)
        L.setEnabled(false); assertFalse(L.locked.value)
        L.wentToBackground(now = 1_000); L.cameToForeground(false, now = 999_999); assertFalse(L.locked.value)
        L.start(false)
    }

    /** Backups: failed beats overdue, a newer backup clears a failure, running hides both, job failures per node. */
    @Test fun backupRules() {
        fun g(id: Int, node: String = "pve1") = dev.pocketlab.proxmox.PveGuest("c1", node, dev.pocketlab.proxmox.GuestType.QEMU, id, "g$id", "running", 0.0, 1, 0, 1, 0, emptyList(), false)
        val now = 2_000_000_000L
        val day = 86_400L
        fun b(id: Int, age: Long) = dev.pocketlab.proxmox.PveBackup(id, "pve1", "local", "local:backup/$id-$age", now - age, 1_000)
        fun task(id: Int?, age: Long, status: String?, node: String = "pve1") =
            dev.pocketlab.proxmox.PveBackupTask(node, id, "UPID:$id:$age", now - age, if (status == null) 0 else now - age + 60, status)
        val s = dev.pocketlab.data.BackupState(
            backups = listOf(b(201, 10 * day), b(202, day), b(301, 2 * day), b(302, 3 * day), b(204, 20 * day)),
            tasks = listOf(
                task(301, day, "ERROR: no space left on device"),       // after its last backup: failed
                task(302, 4 * day, "ERROR: old"),                      // before its last backup: cleared
                task(204, 600, null),                                    // running now
                task(null, 2 * day, "job errors"), task(null, day, "OK"),                  // pve1: later job OK
                task(null, day, "job errors", node = "pve2"),            // pve2: failed
            ),
            loadedAt = 1,
        )
        val p = dev.pocketlab.data.BackupRules.problems(s, listOf(g(201), g(202), g(301), g(302), g(204), g(999)), now)
        assertEquals(listOf("g201: Last backup 10 days ago", "g301: Backup failed 24 h ago: ERROR: no space left on device", "pve2: Backup job failed 24 h ago: job errors"),
            p.map { (it.guest?.name ?: it.node) + ": " + it.text })
        assertNull(dev.pocketlab.data.BackupRules.forGuest(s, g(302)).lastFailure)
        assertNotNull(dev.pocketlab.data.BackupRules.forGuest(s, g(204)).running)
        assertTrue(dev.pocketlab.data.BackupRules.problems(s.copy(error = "403"), listOf(g(201)), now).isEmpty())
    }

    /** Ring details: used and total in the total's unit. */
    @Test fun usedOfTotalText() {
        val G = 1024L * 1024 * 1024
        assertEquals("3.4 / 62.4 GiB", dev.pocketlab.ui.components.usedOfTotal((3.4 * G).toLong(), (62.4 * G).toLong()))
        assertEquals("0.0 / 1.6 TiB", dev.pocketlab.ui.components.usedOfTotal(20 * G, (1.6 * 1024 * G).toLong()))
        assertEquals("–", dev.pocketlab.ui.components.usedOfTotal(1, 0))
        assertEquals("2%", dev.pocketlab.ui.components.pctF(0.02f))          // not 1% from float rounding
        assertEquals("41%", dev.pocketlab.ui.components.pctF(0.4199f))
    }

    /** Snippets: scope decides where they show; a config saved before snippets existed gets the starters. */
    @Test fun snippetScopes() {
        val S = dev.pocketlab.data.Snippet
        val pct = S.starters().first { it.command == "pct list" }
        assertTrue(pct.offeredOn(node = true)); assertFalse(pct.offeredOn(node = false))
        assertTrue(S.starters().first { it.command == "df -h" }.offeredOn(node = false))
        assertFalse(dev.pocketlab.data.Snippet(name = "x", command = "x", scope = dev.pocketlab.data.SnippetScope.NOT_NODES).offeredOn(node = true))
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        val old = json.decodeFromString(dev.pocketlab.data.AppConfig.serializer(), "{\"clusters\":[]}")
        assertEquals(S.starters().map { it.command }, old.snippets.map { it.command })
        val none = json.decodeFromString(dev.pocketlab.data.AppConfig.serializer(), "{\"snippets\":[]}")
        assertTrue(none.snippets.isEmpty())   // deleting them all sticks
    }

    /** The node at a cluster's address takes the cluster's Tailscale host, so it isn't typed twice. */
    @Test fun clusterAwayHosts() {
        val m = dev.pocketlab.net.Reach.awayHosts(listOf(
            "https://192.168.68.10:8006" to "https://100.106.0.71:8006",
            "https://pve2.lan:8006" to "https://pve2.tail1234.ts.net:8006",
            "https://10.0.0.5:8006" to null))
        assertEquals(mapOf("192.168.68.10" to "100.106.0.71", "pve2.lan" to "pve2.tail1234.ts.net"), m)
    }

    /** Which address goes first in each Tailscale routing mode. */
    @Test fun routingOrder() {
        val R = dev.pocketlab.net.Reach
        val before = R.mode
        try {
            R.reset()
            R.mode = { dev.pocketlab.net.TailscaleMode.AUTO }
            assertEquals(listOf("home" to false), R.order("x", "home", null))
            assertEquals(listOf("home" to false, "ts" to true), R.order("x", "home", "ts"))
            R.answered("x", viaAway = true)
            assertEquals(listOf("ts" to true, "home" to false), R.order("x", "home", "ts"))   // remembered
            R.reset()                                                                         // new network
            assertEquals("home", R.order("x", "home", "ts").first().first)
            R.mode = { dev.pocketlab.net.TailscaleMode.HOME }
            assertEquals(listOf("home" to false), R.order("x", "home", "ts"))
            R.mode = { dev.pocketlab.net.TailscaleMode.TAILSCALE }
            assertEquals(listOf("ts" to true, "home" to false), R.order("x", "home", "ts"))
        } finally { R.mode = before; R.reset() }
    }

    /** Only failures that never reached the server move on to the other address. */
    @Test fun unreachableIsOnlyConnectFailures() {
        val R = dev.pocketlab.net.Reach
        assertTrue(R.unreachable(java.net.ConnectException("Connection refused")))
        assertTrue(R.unreachable(java.io.IOException("wrapped", java.net.NoRouteToHostException())))
        assertTrue(R.unreachable(java.net.SocketTimeoutException("connect timed out")))
        assertFalse(R.unreachable(java.net.SocketTimeoutException("timeout")))               // read timeout: request may have been sent
        assertFalse(R.unreachable(java.io.IOException("Exhausted available authentication methods")))
    }

    private val key = SecretKeySpec(ByteArray(32) { 3 }, "AES")
    private val dir = File.createTempFile("store", "").apply { delete(); mkdirs() }
    private val file = File(dir, "config.enc")

    @After fun tearDown() { dir.deleteRecursively(); PocketlabApp.labOverride = null }

    private fun seeded(): AppConfig {
        val cfg = AppConfig(clusters = listOf(ProxmoxCluster(name = "lab", baseUrl = "https://x:8006", tokenId = "a@pve!b", tokenSecret = "s")))
        SecureStore(file) { key }.update { cfg }
        return cfg
    }

    @Test fun roundTrip() {
        val cfg = seeded()
        val s = SecureStore(file) { key }
        assertEquals(cfg, s.config.value)
        assertNull(s.problem.value)
        assertFalse(file.readText(Charsets.ISO_8859_1).contains("a@pve!b")) // never plaintext on disk
    }

    @Test fun tamperedFileIsSetAsideNotSilentlyLost() {
        seeded()
        val bytes = file.readBytes(); bytes[bytes.size - 1] = (bytes.last() + 1).toByte(); file.writeBytes(bytes)
        val s = SecureStore(file) { key }
        assertEquals(AppConfig(), s.config.value)
        assertNotNull(s.problem.value)
        assertEquals(1, dir.listFiles()!!.count { it.name.startsWith("config.enc.unreadable-") })
        // A second failure must not overwrite the first backup.
        s.update { it.copy(hosts = listOf(SshHost(name = "n", address = "a", username = "u"))) }
        val b2 = file.readBytes(); b2[b2.size - 1] = (b2.last() + 1).toByte(); file.writeBytes(b2)
        Thread.sleep(5)
        SecureStore(file) { key }
        assertEquals(2, dir.listFiles()!!.count { it.name.startsWith("config.enc.unreadable-") })
    }

    @Test fun transientKeystoreErrorKeepsFileAndRefusesWrites() {
        seeded()
        val before = file.readBytes()
        val s = SecureStore(file) { throw KeyStoreException("keystore not ready") }
        assertNotNull(s.problem.value)
        s.update { AppConfig() } // must be ignored, not overwrite recoverable settings
        assertTrue(before.contentEquals(file.readBytes()))
        assertEquals(0, dir.listFiles()!!.count { it.name.contains("unreadable") })
        // Next launch with a working keystore gets everything back.
        assertEquals("lab", SecureStore(file) { key }.config.value.clusters.single().name)
    }

    @Test fun statsParserToleratesMissingProc() {
        val s = HostStatsProbe.parse(listOf("garbage", "", "uptime ", "load "))
        assertNull(s.cpu); assertNull(s.memTotal); assertNull(s.uptimeSec); assertNull(s.load); assertNull(s.memFraction)
        val ok = HostStatsProbe.parse(listOf("cpu  10 0 10 80 0 0 0", "cpu  20 0 20 160 0 0 0", "MemTotal: 1000 kB", "MemAvailable: 250 kB", "uptime 123.4", "load 0.1 0.2 0.3"))
        assertEquals(0.2, ok.cpu!!, 1e-9); assertEquals(0.75, ok.memFraction!!, 1e-9); assertEquals(123L, ok.uptimeSec); assertEquals("0.1 0.2 0.3", ok.load)
        assertNull(s.tmux)                                                   // not reported: unknown, no nagging
        assertEquals(false, HostStatsProbe.parse(listOf("tmux 0")).tmux)
        assertEquals(true, HostStatsProbe.parse(listOf("tmux 1")).tmux)
    }

    @Test fun tmuxInstallCommand() {
        val root = dev.pocketlab.ssh.Tmux.installCommand(root = true)
        val user = dev.pocketlab.ssh.Tmux.installCommand(root = false)
        assertTrue(root.startsWith("sh -c '")); assertFalse(root.contains("sudo"))
        assertTrue(root.contains("env DEBIAN_FRONTEND=noninteractive apt-get install -y tmux"))
        assertTrue(user.contains("sudo -n env DEBIAN_FRONTEND=noninteractive apt-get install -y tmux"))   // never waits for a password
    }

    @Test fun nodeConsoleNeverGoesToAnotherClustersNode() {
        val store = SecureStore(file) { key }
        val a = ProxmoxCluster(id = "A", name = "home", baseUrl = "https://a", tokenId = "x@pve!t", tokenSecret = "s")
        val b = ProxmoxCluster(id = "B", name = "office", baseUrl = "https://b", tokenId = "x@pve!t", tokenSecret = "s")
        val hostA = SshHost(id = "ha", name = "pve", address = "10.0.0.1", username = "root", proxmoxNode = "pve", proxmoxClusterId = "A")
        val unlinked = SshHost(id = "hx", name = "pve", address = "10.0.0.9", username = "root")
        store.update { AppConfig(clusters = listOf(a, b), hosts = listOf(hostA, unlinked)) }
        PocketlabApp.labOverride = Lab(store)
        assertEquals("ha", hostForNode("A", "pve")?.id)
        assertNull("ambiguous with two clusters: must not guess", hostForNode("B", "pve"))
        // With a single cluster, the name match is unambiguous and still works.
        store.update { it.copy(clusters = listOf(a), hosts = listOf(unlinked)) }
        assertEquals("hx", hostForNode("A", "pve")?.id)
    }

    @Test fun tmuxWrapping() {
        // Exact strings checked against a real sh and tmux: tmux present runs/attaches the session,
        // tmux missing falls back to a login shell or the command, quotes survive both.
        assertEquals("sh -c 'if command -v tmux >/dev/null 2>&1; then tmux new-session -d -s '\\''pocketlab-tkep2-console'\\'' 2>/dev/null; tmux show -sv terminal-overrides 2>/dev/null | grep -qF '\\''smcup@'\\'' || tmux set -sa terminal-overrides '\\'',xterm*:smcup@:rmcup@'\\''; exec tmux attach -t '\\''=pocketlab-tkep2-console'\\''; else printf '\\''%s\\r\\n'\\'' '\\''tmux is not installed here: this session ends if the connection drops (apt install tmux to keep it).'\\''; exec \"\${SHELL:-/bin/sh}\" -l; fi'",
            dev.pocketlab.ssh.Tmux.wrap("pocketlab-tkep2-console", null))
        assertEquals("sh -c 'if command -v tmux >/dev/null 2>&1; then tmux new-session -d -s '\\''pocketlab-x'\\'' '\\''echo \"it'\\''\\'\\'''\\''s\" here'\\'' 2>/dev/null; tmux show -sv terminal-overrides 2>/dev/null | grep -qF '\\''smcup@'\\'' || tmux set -sa terminal-overrides '\\'',xterm*:smcup@:rmcup@'\\''; exec tmux attach -t '\\''=pocketlab-x'\\''; else printf '\\''%s\\r\\n'\\'' '\\''tmux is not installed here: this session ends if the connection drops (apt install tmux to keep it).'\\''; exec sh -c '\\''echo \"it'\\''\\'\\'''\\''s\" here'\\''; fi'",
            dev.pocketlab.ssh.Tmux.wrap("pocketlab-x", "echo \"it's\" here"))
        assertEquals("pocketlab-tkep2-console", dev.pocketlab.ssh.Tmux.baseName("tkep2 console"))
        assertEquals("pocketlab-pihole-lxc-301", dev.pocketlab.ssh.Tmux.baseName("pihole: LXC 301"))
        assertEquals("pocketlab-shell", dev.pocketlab.ssh.Tmux.baseName("…"))
    }

    @Test fun updateCheck() {
        // Trimmed from the real GitHub API answer for this repo's latest release.
        val json = "{\"tag_name\": \"v1.0.12\", \"html_url\": \"https://github.com/neilmc78/Proxmox-PocketLab/releases/tag/v1.0.12\", \"assets\": [{\"name\": \"pocketlab-1.0.12-arm64-v8a.apk\", \"browser_download_url\": \"https://github.com/neilmc78/Proxmox-PocketLab/releases/download/v1.0.12/pocketlab-1.0.12-arm64-v8a.apk\"}, {\"name\": \"pocketlab-1.0.12-armeabi-v7a.apk\", \"browser_download_url\": \"https://github.com/neilmc78/Proxmox-PocketLab/releases/download/v1.0.12/pocketlab-1.0.12-armeabi-v7a.apk\"}, {\"name\": \"pocketlab-1.0.12-x86_64.apk\", \"browser_download_url\": \"https://github.com/neilmc78/Proxmox-PocketLab/releases/download/v1.0.12/pocketlab-1.0.12-x86_64.apk\"}, {\"name\": \"SHA256SUMS.txt\", \"browser_download_url\": \"https://github.com/neilmc78/Proxmox-PocketLab/releases/download/v1.0.12/SHA256SUMS.txt\"}]}"
        val r = dev.pocketlab.data.Updates.parse(json, listOf("arm64-v8a", "armeabi-v7a"))
        assertEquals("1.0.12", r.version)
        assertEquals("https://github.com/neilmc78/Proxmox-PocketLab/releases/tag/v1.0.12", r.url)
        assertTrue(r.apkName!!.endsWith("-arm64-v8a.apk"))                          // the phone's own ABI, not the first asset
        assertTrue(r.apkUrl!!.startsWith("https://github.com/neilmc78/Proxmox-PocketLab/releases/download/"))
        assertTrue(dev.pocketlab.data.Updates.parse(json, listOf("x86_64")).apkName!!.contains("x86_64"))

        val newer = dev.pocketlab.data.Updates::isNewer
        assertTrue(newer("1.0.13", "1.0.12"))
        assertTrue(newer("v1.1.0", "1.0.99"))
        assertTrue(newer("1.0.10", "1.0.9"))                                      // numeric, not text order
        assertFalse(newer("1.0.12", "1.0.12"))
        assertFalse(newer("1.0.12", "1.0.13"))
        assertFalse(newer("1.0.12", "1.0.12-dev.4"))                              // a dev build counts as its base
        assertTrue(newer("1.0.13", "1.0.12-dev.4"))
    }

    @Test fun closingATerminalEndsItsTmuxSessionOnly() {
        // Checked against real tmux: kills "pocketlab-x", leaves "pocketlab-x-2", exits 0 when already gone.
        assertEquals("tmux kill-session -t '=pocketlab-x' 2>/dev/null; true", dev.pocketlab.ssh.Tmux.killCommand("pocketlab-x"))
    }

    @Test fun updateLinksStayOnThisRepository() {
        val evil = """{"tag_name":"v9.0.0","html_url":"https://evil.example/phish",
            "assets":[{"name":"pocketlab-9.0.0-arm64-v8a.apk","browser_download_url":"https://github.com/someone-else/repo/releases/download/v9/x.apk"}]}"""
        val r = dev.pocketlab.data.Updates.parse(evil, listOf("arm64-v8a"))
        assertEquals(dev.pocketlab.data.Updates.LATEST_URL, r.url)
        assertNull(r.apkUrl)
    }

    @Test fun pendingPackageUpdates() {
        val p = dev.pocketlab.ssh.PackageUpdatesProbe
        assertEquals(85, p.parse("apt\n85\n"))            // checked on a real apt system: 85 pending
        assertEquals(0, p.parse("apt\n0\n"))
        assertNull(p.parse("none\n"))                      // not apt: nothing to show
        assertNull(p.parse(""))
        assertEquals("apt update && apt full-upgrade; printf '\\nFinished. Press Enter to close.'; read _", p.upgradeCommand(root = true))
        assertTrue(p.upgradeCommand(root = false).startsWith("sudo apt update && sudo apt full-upgrade"))
    }

    @Test fun backgroundAlertsNotifyEachProblemOnce() {
        val cl = ProxmoxCluster(id = "c1", name = "home", baseUrl = "https://a", tokenId = "x@pve!t", tokenSecret = "s")
        val cfg = AppConfig(clusters = listOf(cl))
        fun snap(vararg nodes: dev.pocketlab.proxmox.PveNode) = dev.pocketlab.data.LabSnapshot(
            clusters = mapOf("c1" to dev.pocketlab.data.ClusterState(nodes = nodes.toList(), loaded = true)))
        val offline = dev.pocketlab.proxmox.PveNode("c1", "pve3", false, 0.0, 8, 0, 16_000_000_000, 0)
        val busy = { used: Long -> dev.pocketlab.proxmox.PveNode("c1", "pve1", true, 0.1, 8, used, 16_000_000_000, 100) }

        val a = dev.pocketlab.ui.screens.attentionItems(cfg, snap(offline, busy(15_000_000_000)), 0)
        assertEquals(listOf("offline:c1/pve3", "mem:c1/pve1"), a.map { it.key })
        val (first, seen) = dev.pocketlab.alerts.Alerts.diff(a, emptySet())
        assertEquals(2, first.size)                                                         // both new: notified

        // Same problems, memory a bit higher: nothing new.
        val b = dev.pocketlab.ui.screens.attentionItems(cfg, snap(offline, busy(15_500_000_000)), 0)
        val (second, seen2) = dev.pocketlab.alerts.Alerts.diff(b, seen)
        assertTrue(second.isEmpty())

        // pve3 back online, then offline again: notified again.
        val (_, seen3) = dev.pocketlab.alerts.Alerts.diff(dev.pocketlab.ui.screens.attentionItems(cfg, snap(busy(15_500_000_000)), 0), seen2)
        val (again, _) = dev.pocketlab.alerts.Alerts.diff(dev.pocketlab.ui.screens.attentionItems(cfg, snap(offline, busy(15_500_000_000)), 0), seen3)
        assertEquals(listOf("offline:c1/pve3"), again.map { it.key })
        assertFalse(seen.any { it.contains("pve") })                                        // stored hashed, no names
    }
}
