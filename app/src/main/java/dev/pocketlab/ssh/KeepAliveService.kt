package dev.pocketlab.ssh

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import dev.pocketlab.MainActivity
import dev.pocketlab.R

/**
 * Keeps open terminals connected while Pocketlab is in the background. Android cuts the network of
 * apps it thinks are idle soon after you switch away; a foreground service, with its ongoing
 * notification, tells it these connections are in use. Runs only while a terminal is open, and the
 * notification's "Disconnect all" ends them.
 */
class KeepAliveService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            TerminalSessions.closeAll()
            stopSelf()
            return START_NOT_STICKY
        }
        val n = intent?.getIntExtra(EXTRA_COUNT, 1) ?: 1
        runCatching {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(n),
                if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0)
        }.onFailure { stopSelf() }
        // If Android kills the app anyway, the sessions are gone with it: don't come back empty.
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) = stopSelf()

    private fun notification(count: Int): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Open terminals", NotificationManager.IMPORTANCE_LOW).apply {
            description = "Shown while terminals stay connected in the background"
            setShowBadge(false)
        })
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1,
            Intent(this, KeepAliveService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_terminal)
            .setContentTitle(if (count == 1) "1 terminal connected" else "$count terminals connected")
            .setContentText("Kept connected while Pocketlab is in the background")
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Disconnect all", stop).build())
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
    }

    companion object {
        private const val CHANNEL = "terminals"
        private const val NOTIFICATION_ID = 7
        private const val EXTRA_COUNT = "count"
        private const val ACTION_STOP = "dev.pocketlab.STOP_TERMINALS"

        /** Starts, updates or stops the service to match [count] open terminals. */
        fun sync(ctx: Context, count: Int) {
            val i = Intent(ctx, KeepAliveService::class.java)
            if (count <= 0) { ctx.stopService(i); return }
            // Starting a foreground service is only allowed from the foreground, which is where
            // terminals are opened and closed; if Android refuses, the terminal just isn't kept alive.
            runCatching { ContextCompat.startForegroundService(ctx, i.putExtra(EXTRA_COUNT, count)) }
        }
    }
}
