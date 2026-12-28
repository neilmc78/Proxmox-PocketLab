package dev.pocketlab.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.view.View
import android.widget.RemoteViews
import dev.pocketlab.MainActivity
import dev.pocketlab.PocketlabApp
import dev.pocketlab.R
import dev.pocketlab.alerts.Alerts
import dev.pocketlab.data.AppConfig
import dev.pocketlab.data.LabSnapshot
import dev.pocketlab.ui.components.Health
import dev.pocketlab.ui.screens.attentionItems
import java.text.DateFormat
import java.util.Date

/** What the widget shows. [health] null: nothing loaded yet. */
data class WidgetState(val health: Health?, val headline: String, val detail: String, val counts: String, val updatedAt: Long)

/**
 * The home screen widget: lab health at a glance, from the same rules as Overview's Needs attention.
 * Updated while the app is open (from its own refreshes) and every 15 minutes in the background (with
 * the alerts check); ↻ checks now. With the app lock on, it shows counts but no names.
 */
object StatusWidget {
    private const val PREFS = "widget"
    const val ACTION_REFRESH = "dev.pocketlab.widget.REFRESH"

    fun summarize(cfg: AppConfig, snap: LabSnapshot, now: Long): WidgetState {
        if (cfg.clusters.isEmpty() && cfg.hosts.isEmpty())
            return WidgetState(null, "Pocketlab", "", "Open Pocketlab to add your lab", 0)
        if (snap.updatedAt == 0L) return WidgetState(null, "Checking…", "", "Nothing loaded yet", 0)
        val items = attentionItems(cfg, snap, now)
        val allNodes = snap.clusters.values.flatMap { it.nodes }
        val reporting = allNodes.count { it.online } + snap.hosts.values.count { it.stats != null }
        val total = allNodes.size + cfg.hosts.size
        val running = snap.clusters.values.flatMap { it.guests }.count { !it.template && it.running } +
            snap.hosts.values.flatMap { it.containers }.count { it.running }
        val health = when {
            items.any { it.health == Health.BAD } -> Health.BAD
            items.isNotEmpty() -> Health.WARN
            else -> Health.OK
        }
        val headline = when (items.size) { 0 -> "All good"; 1 -> "1 problem"; else -> "${items.size} problems" }
        val detail = when {
            items.isEmpty() -> ""
            cfg.appLock -> "Open Pocketlab to see what"
            else -> items.take(2).joinToString("\n") { "${it.title}: ${it.detail}" }
        }
        return WidgetState(health, headline, detail, "$reporting of $total hosts up · $running running", snap.updatedAt)
    }

    fun installed(ctx: Context) = runCatching { ids(ctx).isNotEmpty() }.getOrDefault(false)

    private fun ids(ctx: Context) =
        AppWidgetManager.getInstance(ctx).getAppWidgetIds(ComponentName(ctx, StatusWidgetProvider::class.java))

    /**
     * Shows [cfg]/[snap] on the widgets, if any. Skips a redraw when only the time moved by under a
     * minute: the app refreshes every few seconds.
     */
    fun update(ctx: Context, cfg: AppConfig, snap: LabSnapshot) {
        if (!installed(ctx)) return
        val st = summarize(cfg, snap, System.currentTimeMillis())
        val old = load(ctx)
        if (old != null && old.copy(updatedAt = st.updatedAt) == st && st.updatedAt - old.updatedAt < 60_000) return
        save(ctx, st)
        render(ctx, st)
    }

    fun load(ctx: Context): WidgetState? {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!p.contains("headline")) return null
        return WidgetState(
            p.getString("health", null)?.let { h -> Health.entries.firstOrNull { it.name == h } },
            p.getString("headline", "").orEmpty(), p.getString("detail", "").orEmpty(),
            p.getString("counts", "").orEmpty(), p.getLong("at", 0),
        )
    }

    private fun save(ctx: Context, st: WidgetState) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("health", st.health?.name).putString("headline", st.headline).putString("detail", st.detail)
            .putString("counts", st.counts).putLong("at", st.updatedAt).apply()
    }

    fun render(ctx: Context, st: WidgetState?, checking: Boolean = false) {
        val ids = runCatching { ids(ctx) }.getOrNull() ?: return
        if (ids.isEmpty()) return
        val s = st ?: summarize(PocketlabApp.lab.config, LabSnapshot(), 0)
        val v = RemoteViews(ctx.packageName, R.layout.widget_status)
        v.setTextColor(R.id.widget_dot, when (s.health) {
            Health.OK -> 0xFF3DDC97.toInt(); Health.WARN -> 0xFFF5B748.toInt(); Health.BAD -> 0xFFFF6B6B.toInt(); else -> 0xFF9AA1AE.toInt()
        })
        v.setTextViewText(R.id.widget_headline, s.headline)
        v.setTextViewText(R.id.widget_detail, s.detail)
        v.setViewVisibility(R.id.widget_detail, if (s.detail.isBlank()) View.GONE else View.VISIBLE)
        val time = if (s.updatedAt > 0) " · " + DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(s.updatedAt)) else ""
        v.setTextViewText(R.id.widget_counts, if (checking) "Checking…" else s.counts + time)
        v.setOnClickPendingIntent(R.id.widget_root, PendingIntent.getActivity(ctx, 3,
            Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE))
        v.setOnClickPendingIntent(R.id.widget_refresh, PendingIntent.getBroadcast(ctx, 4,
            Intent(ctx, StatusWidgetProvider::class.java).setAction(ACTION_REFRESH), PendingIntent.FLAG_IMMUTABLE))
        AppWidgetManager.getInstance(ctx).updateAppWidget(ids, v)
    }
}

class StatusWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) {
        StatusWidget.render(ctx, StatusWidget.load(ctx))
    }

    /** The first widget placed: keep the 15-minute check running for it, and load it now. */
    override fun onEnabled(ctx: Context) {
        Alerts.sync(ctx, PocketlabApp.lab.config.backgroundAlerts)
        Alerts.checkNow(ctx)
    }

    override fun onDisabled(ctx: Context) {
        Alerts.sync(ctx, PocketlabApp.lab.config.backgroundAlerts)
    }

    override fun onReceive(ctx: Context, intent: Intent) {
        super.onReceive(ctx, intent)
        if (intent.action == StatusWidget.ACTION_REFRESH) {
            StatusWidget.render(ctx, StatusWidget.load(ctx), checking = true)
            Alerts.checkNow(ctx)
        }
    }
}
