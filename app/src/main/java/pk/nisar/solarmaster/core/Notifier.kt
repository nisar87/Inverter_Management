package pk.nisar.solarmaster.core

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import pk.nisar.solarmaster.MainActivity
import pk.nisar.solarmaster.R
import pk.nisar.solarmaster.data.AlertEntry
import pk.nisar.solarmaster.data.Store

object Notifier {
    const val CH_ALERT = "alerts"
    const val CH_METER = "meter"
    const val CH_LIVE = "live"
    const val CH_MAINTENANCE = "maintenance"
    const val ID_LIVE = 1
    const val ID_METER_CHANGE = 50

    private fun nm(ctx: Context) = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    fun channels(ctx: Context) {
        val m = nm(ctx)
        m.createNotificationChannel(NotificationChannel(CH_ALERT, "Inverter alerts", NotificationManager.IMPORTANCE_DEFAULT)
            .apply { description = "Grid failure, overload, battery, temperature and fault warnings" })
        m.createNotificationChannel(NotificationChannel(CH_METER, "Meter and units", NotificationManager.IMPORTANCE_DEFAULT)
            .apply { description = "Unit limit warnings and meter change reminders" })
        m.createNotificationChannel(NotificationChannel(CH_MAINTENANCE, "Equipment maintenance", NotificationManager.IMPORTANCE_DEFAULT)
            .apply { description = "Inspection, cleaning and equipment maintenance reminders" })
        m.createNotificationChannel(NotificationChannel(CH_LIVE, "Live monitoring", NotificationManager.IMPORTANCE_LOW)
            .apply { description = "Permanent status notification"; setShowBadge(false) })
    }

    fun openApp(ctx: Context): PendingIntent = PendingIntent.getActivity(
        ctx, 0, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    /** Shows a normal notification (respects the phone's silent / do-not-disturb mode) and records it in the log. */
    fun show(
        ctx: Context, id: Int, channel: String, rule: String, title: String, text: String,
        actionLabel: String? = null, action: PendingIntent? = null, log: Boolean = true, notify: Boolean = true
    ) {
        if (log) Store.addAlert(AlertEntry(System.currentTimeMillis(), rule, title, text))
        if (!notify || Snooze.isSnoozed(rule)) return   // still written to the log, only the notification is held back
        val b = Notification.Builder(ctx, channel)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(title).setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(openApp(ctx)).setAutoCancel(true)
            .setWhen(System.currentTimeMillis()).setShowWhen(true)
        if (actionLabel != null && action != null)
            b.addAction(Notification.Action.Builder(null, actionLabel, action).build())
        if (channel == CH_ALERT && actionLabel == null) {
            val sn = PendingIntent.getBroadcast(ctx, id, Intent(ctx, pk.nisar.solarmaster.service.ActionReceiver::class.java)
                .setAction(pk.nisar.solarmaster.service.ActionReceiver.SNOOZE).putExtra("rule", rule).putExtra("nid", id),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            b.addAction(Notification.Action.Builder(null, "Snooze 1 h", sn).build())
        }
        try { nm(ctx).notify(id, b.build()) } catch (e: Exception) { }
    }

    fun cancel(ctx: Context, id: Int) { try { nm(ctx).cancel(id) } catch (e: Exception) { } }
}
