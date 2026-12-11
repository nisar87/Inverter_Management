package pk.nisar.solarmaster.service

import android.app.Notification
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import pk.nisar.solarmaster.R
import pk.nisar.solarmaster.core.MeterEngine
import pk.nisar.solarmaster.core.Notifier
import pk.nisar.solarmaster.data.Status
import pk.nisar.solarmaster.data.Store
import java.util.Locale

/** Keeps a permanent notification with the live state (grid on/off first) and polls the inverter. */
class MonitorService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var started = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val n = build(Engine.status.value, null)
        try {
            if (Build.VERSION.SDK_INT >= 34)
                startForeground(Notifier.ID_LIVE, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            else startForeground(Notifier.ID_LIVE, n)
        } catch (e: Exception) { stopSelf(); return START_NOT_STICKY }
        if (!started) {
            started = true
            Engine.serviceRunning = true
            scope.launch {
                while (isActive) {
                    if (!Store.liveEnabled) { stopSelf(); break }
                    // Keep the CPU awake for the length of one check so Android does not suspend it half-way.
                    val pm = getSystemService(POWER_SERVICE) as android.os.PowerManager
                    val wl = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "solarmaster:check")
                    try {
                        wl.acquire(90_000L)
                        val s = Engine.pollStatus(this@MonitorService)
                        Engine.syncUsage(this@MonitorService)
                        update(build(s ?: Engine.status.value, if (s == null) Engine.error.value else null))
                    } finally { if (wl.isHeld) wl.release() }
                    delay(Store.pollSec * 1000L)
                }
            }
        }
        return START_STICKY
    }

    private fun update(n: Notification) {
        try {
            (getSystemService(NOTIFICATION_SERVICE) as android.app.NotificationManager).notify(Notifier.ID_LIVE, n)
        } catch (e: Exception) { }
    }

    private fun hm(ms: Long) = java.text.SimpleDateFormat("HH:mm", Locale.US).format(java.util.Date(ms))

    private fun build(s: Status?, err: String?): Notification {
        val title: String
        val text: String
        if (s == null) {
            title = "Solar Master"
            text = err ?: "Connecting…"
        } else {
            val since = Store.l("grid_changed", 0).let { if (it > 0) " since ${hm(it)}" else "" }
            title = if (s.gridOn) "Grid ON  ·  Load ${s.loadW.toInt()} W"
            else "GRID OFF$since  ·  Load ${s.loadW.toInt()} W"
            val meters = pk.nisar.solarmaster.data.db.MeterRepository.state.value
            val m = meters.active
            val left = m?.let { meters.current(it) }
            text = "Solar ${s.pvWatt.toInt()} W  ·  Battery ${s.battPct.toInt()}% ${s.battVolt} V  ·  " +
                    (if (m == null) "Meter not confirmed" else "${Store.meterName(m)} · " + (left?.let { "${it / 100.0} kWh left" } ?: "allowance unknown")) +
                    (if (err != null) "  ·  $err" else "")
        }
        return Notification.Builder(this, Notifier.CH_LIVE)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(title).setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setOngoing(true).setOnlyAlertOnce(true).setShowWhen(false)
            .setColor(if (s != null && !s.gridOn) 0xFFFF5470.toInt() else 0xFF3DDC97.toInt())
            .setContentIntent(Notifier.openApp(this))
            .build()
    }

    override fun onDestroy() {
        Engine.serviceRunning = false
        scope.cancel()
        super.onDestroy()
    }
}
