package dev.pocketlab.data

import dev.pocketlab.proxmox.BackupTarget
import dev.pocketlab.proxmox.PveBackup
import dev.pocketlab.proxmox.PveBackupTask
import dev.pocketlab.proxmox.PveGuest

/** Backups of one cluster: files on its backup storages, recent vzdump tasks, and where it can back up to. */
data class BackupState(
    val backups: List<PveBackup> = emptyList(),
    val tasks: List<PveBackupTask> = emptyList(),
    /** Node → storages it can write backups to. */
    val targets: Map<String, List<BackupTarget>> = emptyMap(),
    /** Set when nothing could be read (e.g. the token can't see storage contents). */
    val error: String? = null,
    /** Millis. */
    val loadedAt: Long = 0,
)

/** What one guest's backups look like right now. */
data class GuestBackups(
    /** Newest first. */
    val recent: List<PveBackup>,
    /** The newest backup task for this guest failed, and no backup is newer than it. */
    val lastFailure: PveBackupTask?,
    /** A backup of this guest is running (from Proxmox's task list: a schedule or another device). */
    val running: PveBackupTask?,
) {
    val latest get() = recent.firstOrNull()
}

/** A backup problem worth showing in Needs attention. */
data class BackupProblem(val guest: PveGuest?, val node: String, val text: String, val failed: Boolean)

object BackupRules {
    /** A guest that has backups but none for longer than this is overdue. */
    const val STALE_DAYS = 7
    /** Failures older than this are history, not something to act on. */
    const val FAILURE_WINDOW_DAYS = 3

    fun forGuest(s: BackupState, g: PveGuest): GuestBackups {
        val recent = s.backups.filter { it.vmid == g.vmid }.sortedByDescending { it.ctime }
        val newest = recent.firstOrNull()?.ctime ?: 0
        val mine = s.tasks.filter { it.vmid == g.vmid }
        val lastDone = mine.filter { !it.running }.maxByOrNull { it.start }
        return GuestBackups(
            recent = recent,
            lastFailure = lastDone?.takeIf { it.failed && it.start >= newest - 60 },
            running = mine.firstOrNull { it.running },
        )
    }

    /**
     * Failed and overdue backups, at most one line per guest. A whole job's failure (a task for
     * several guests) is reported per node, unless a later job on that node succeeded.
     */
    fun problems(s: BackupState, guests: List<PveGuest>, nowSec: Long): List<BackupProblem> {
        if (s.loadedAt == 0L || s.error != null) return emptyList()
        val out = mutableListOf<BackupProblem>()
        val recentFailure = nowSec - FAILURE_WINDOW_DAYS * 86_400L
        for (g in guests.filter { !it.template }) {
            val gb = forGuest(s, g)
            val f = gb.lastFailure
            val latest = gb.latest
            when {
                gb.running != null -> {}
                f != null && f.start >= recentFailure ->
                    out += BackupProblem(g, g.node, "Backup failed ${agoText(nowSec - f.start)}: ${f.status}", failed = true)
                latest != null && nowSec - latest.ctime > STALE_DAYS * 86_400L ->
                    out += BackupProblem(g, g.node, "Last backup ${agoText(nowSec - latest.ctime)}", failed = false)
            }
        }
        s.tasks.filter { it.vmid == null && !it.running }.groupBy { it.node }.forEach { (node, jobs) ->
            val last = jobs.maxByOrNull { it.start } ?: return@forEach
            if (last.failed && last.start >= recentFailure)
                out += BackupProblem(null, node, "Backup job failed ${agoText(nowSec - last.start)}: ${last.status}", failed = true)
        }
        return out
    }

    fun agoText(seconds: Long): String = when {
        seconds < 90 -> "just now"
        seconds < 3_600 -> "${seconds / 60} min ago"
        seconds < 172_800 -> "${seconds / 3_600} h ago"
        else -> "${seconds / 86_400} days ago"
    }

    /** Commands that give the app's token what "Back up now" needs. */
    /** Restoring as a new guest also needs VM.Allocate, which lets the token create and delete guests. */
    fun restoreNewFix(): String = "pveum role modify PocketlabPower --append 1 --privs VM.Allocate"

    fun permissionFix(tokenId: String): String {
        val user = tokenId.substringBefore('!')
        return "pveum role modify PocketlabPower --append 1 --privs VM.Backup\n" +
            "pveum role add PocketlabBackup --privs \"Datastore.Audit Datastore.AllocateSpace\"\n" +
            "pveum acl modify /storage --users $user --roles PocketlabBackup"
    }
}

/** A backup started from this phone, followed until it finishes. */
data class BackupRun(
    val upid: String,
    val node: String,
    val storage: String,
    /** Millis. */
    val started: Long,
    /** Null while running; then "OK" or Proxmox's error. */
    val exit: String? = null,
) {
    val ok get() = exit == "OK" || exit?.startsWith("WARNINGS") == true
}

/** A restore started from this phone, followed until it finishes. */
data class RestoreRun(
    val upid: String,
    /** Unix seconds: the backup's time, to say which one. */
    val backupTime: Long,
    /** The guest ID restored to: the same guest when [replace], else a new one. */
    val vmid: Int,
    val replace: Boolean,
    /** Null while running; then "OK" or Proxmox's error. */
    val exit: String? = null,
) {
    val ok get() = exit == "OK" || exit?.startsWith("WARNINGS") == true
}
