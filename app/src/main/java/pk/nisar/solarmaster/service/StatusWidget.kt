package pk.nisar.solarmaster.service

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.widget.RemoteViews
import pk.nisar.solarmaster.R
import pk.nisar.solarmaster.core.Notifier
import pk.nisar.solarmaster.data.Status
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Home-screen widget with the grid state, battery, load and solar. Updated whenever the app reads new data. */
class StatusWidget : AppWidgetProvider() {
    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) {
        render(ctx, mgr, ids, Engine.status.value)
    }

    companion object {
        fun refresh(ctx: Context, s: Status?) {
            try {
                val mgr = AppWidgetManager.getInstance(ctx)
                val ids = mgr.getAppWidgetIds(ComponentName(ctx, StatusWidget::class.java))
                if (ids.isNotEmpty()) render(ctx, mgr, ids, s)
            } catch (e: Exception) { }
        }

        /** Reading older than this is shown as old, with its real age (audit A06). */
        private const val OLD_MS = 3 * 60_000L

        fun lines(s: Status?, now: Long = System.currentTimeMillis()): List<String> = if (s == null) listOf("Solar Master", "Waiting for data", "", "")
        else listOf(
            (if (s.stale || now - s.fetchedAt > OLD_MS) "OLD data · " else "") + if (s.gridOn) "Grid ON  ${s.acVolt.toInt()} V" else "Grid OFF",
            "Battery (reported) ${s.observedSoc?.toInt()?.let { "$it%" } ?: "—"}  ${s.battVolt} V",
            "Load ${s.loadW.toInt()} W   Solar ${s.pvWatt.toInt()} W",
            "Updated " + SimpleDateFormat("HH:mm", Locale.US).format(Date(s.fetchedAt)) + (now - s.fetchedAt).let { if (it > 60_000L) " (${it / 60_000} min ago)" else "" }
        )

        private fun render(ctx: Context, mgr: AppWidgetManager, ids: IntArray, s: Status?) {
            val l = lines(s)
            for (id in ids) {
                val v = RemoteViews(ctx.packageName, R.layout.widget_status)
                v.setTextViewText(R.id.w_grid, l[0]); v.setTextViewText(R.id.w_batt, l[1])
                v.setTextViewText(R.id.w_power, l[2]); v.setTextViewText(R.id.w_time, l[3])
                v.setOnClickPendingIntent(R.id.widget_root, Notifier.openApp(ctx))
                mgr.updateAppWidget(id, v)
            }
        }
    }
}
