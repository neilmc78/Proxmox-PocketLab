package dev.pocketlab.alerts

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dev.pocketlab.MainActivity
import dev.pocketlab.PocketlabApp
import dev.pocketlab.R
import dev.pocketlab.ui.components.Health
import dev.pocketlab.ui.screens.Attention
import dev.pocketlab.ui.screens.attentionItems
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** Whether the app is on screen: then problems are visible already, so nothing is notified. */
object AppVisibility { @Volatile var foreground = false }

/**
 * Background alerts: every 15 minutes (Android's minimum), checks the Proxmox clusters and SSH
 * hosts and notifies each *new* problem once: a node going offline, a failed backup, a disk filling
 * up. A problem that clears and comes back notifies again. Off in Settings → Alerts.
 */
object Alerts {
    private const val WORK = "background-alerts"
    private const val CHANNEL = "alerts"
    private const val PREFS = "alerts"
    private const val SEEN = "seen"

    /** Runs the 15-minute check while alerts are on or a home screen widget is placed. */
    fun sync(ctx: Context, enabled: Boolean) = runCatching {
        val wm = WorkManager.getInstance(ctx)
        if (!enabled && !dev.pocketlab.widget.StatusWidget.installed(ctx)) { wm.cancelUniqueWork(WORK); return@runCatching }
        val req = PeriodicWorkRequestBuilder<AlertWorker>(15, TimeUnit.MINUTES)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        wm.enqueueUniquePeriodicWork(WORK, ExistingPeriodicWorkPolicy.KEEP, req)
    }

    /**
     * Which of [items] are new since [seen] (hashed keys), and the set to remember next. Hashes, so
     * the plain preferences file holds no host or guest names.
     */
    internal fun diff(items: List<Attention>, seen: Set<String>): Pair<List<Attention>, Set<String>> {
        val now = items.associateBy { hash(it.key) }
        return now.filterKeys { it !in seen }.values.toList() to now.keys
    }

    private fun hash(s: String) =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).take(12).joinToString("") { "%02x".format(it) }

    /** A check as soon as there's a network: the widget's ↻, or a widget just placed. */
    fun checkNow(ctx: Context) = runCatching {
        WorkManager.getInstance(ctx).enqueueUniqueWork("check-now", androidx.work.ExistingWorkPolicy.REPLACE,
            androidx.work.OneTimeWorkRequestBuilder<AlertWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build())
    }

    /**
     * Checks now and updates the widget. Notifies new problems if [notify] and not [quiet] (the app
     * is open and showing them, and refreshing on its own).
     */
    suspend fun check(ctx: Context, quiet: Boolean, notify: Boolean = true) {
        val lab = PocketlabApp.lab
        val cfg = lab.config
        if (!quiet) {
            cfg.clusters.forEach { runCatching { lab.refreshCluster(it.id) } }
            cfg.clusters.forEach { runCatching { lab.refreshBackupsIfStale(it.id) } }
            cfg.allHosts().filter { it.authType != dev.pocketlab.data.SshAuthType.PROMPT || it.password != null }
                .forEach { runCatching { lab.refreshHost(it.id) } }
        }
        val items = attentionItems(lab.config, lab.snapshot.value, System.currentTimeMillis())
            .filter { it.health == Health.BAD || it.health == Health.WARN }
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val (fresh, keep) = diff(items, prefs.getStringSet(SEEN, emptySet()).orEmpty())
        prefs.edit().putStringSet(SEEN, keep).apply()
        // In the background, connections opened for this check aren't kept around.
        if (!AppVisibility.foreground) lab.forgetConnections()
        if (notify && !quiet && fresh.isNotEmpty()) notify(ctx, fresh)
        dev.pocketlab.widget.StatusWidget.update(ctx, lab.config, lab.snapshot.value)
    }

    private fun notify(ctx: Context, items: List<Attention>) {
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Lab alerts", NotificationManager.IMPORTANCE_DEFAULT).apply {
            description = "A node offline, a failed backup, a disk filling up"
        })
        val open = PendingIntent.getActivity(ctx, 2,
            Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE)
        val (title, text) = if (items.size == 1) items[0].title to items[0].detail
            else "${items.size} new problems" to items.joinToString(" · ") { it.title }
        // On the lock screen: only that something needs attention, no names.
        val public = Notification.Builder(ctx, CHANNEL).setSmallIcon(R.drawable.ic_stat_alert)
            .setContentTitle("Pocketlab").setContentText("Something in your lab needs attention").build()
        val n = Notification.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_alert)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.InboxStyle().also { s -> items.take(6).forEach { s.addLine("${it.title}: ${it.detail}") } })
            .setContentIntent(open)
            .setAutoCancel(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(public)
            .build()
        nm.notify(ALERT_ID, n)
    }

    private const val ALERT_ID = 21

    fun hasPermission(ctx: Context) = android.os.Build.VERSION.SDK_INT < 33 ||
        ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
}

class AlertWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val alerts = PocketlabApp.lab.config.backgroundAlerts
        if (!alerts && !dev.pocketlab.widget.StatusWidget.installed(applicationContext)) return Result.success()
        runCatching { Alerts.check(applicationContext, quiet = AppVisibility.foreground, notify = alerts) }
        return Result.success()
    }
}
