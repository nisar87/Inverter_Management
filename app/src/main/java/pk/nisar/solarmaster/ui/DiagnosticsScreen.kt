@file:OptIn(ExperimentalMaterial3Api::class)

package pk.nisar.solarmaster.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import pk.nisar.solarmaster.data.SolarApi
import pk.nisar.solarmaster.data.Store
import pk.nisar.solarmaster.service.Engine
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private fun hms(ms: Long) = if (ms <= 0) "never" else SimpleDateFormat("d MMM HH:mm:ss", Locale.US).format(Date(ms))

@Composable
fun DiagnosticsScreen(v: Int, onBack: () -> Unit) {
    val paused = Store.l("paused_until", 0)
    Screen("Diagnostics", "What the app has been doing", action = { Pill("← Back", C.dim, onClick = onBack) }) {
        Section("State")
        GCard(Modifier.fillMaxWidth()) {
            RowItem("Live monitoring service", if (Engine.serviceRunning) "Running" else "Not running")
            RowItem("Requests in the last minute", "${SolarApi.requestsLastMinute} of ${SolarApi.MAX_PER_MIN}")
            RowItem("Safety pause", if (System.currentTimeMillis() < paused) "Until ${hms(paused)}" else "None")
            val ctx = androidx.compose.ui.platform.LocalContext.current
            val pm = ctx.getSystemService(android.content.Context.POWER_SERVICE) as android.os.PowerManager
            val free = pm.isIgnoringBatteryOptimizations(ctx.packageName)
            RowItem("Battery restriction", if (free) "Unrestricted" else "Restricted",
                if (free) "Android will not pause the checks" else "Tap to ask Android to let the app run unrestricted. Checks may be late while the phone sleeps.") {
                if (!free) try {
                    ctx.startActivity(android.content.Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        android.net.Uri.parse("package:${ctx.packageName}")).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (e: Exception) { }
            }
            val gap = pk.nisar.solarmaster.core.CallGaps.longestMinutes(SolarApi.recentCalls().filter { it.what.contains("status.php") }.map { it.time })
            RowItem("Longest gap between status checks", gap?.let { "$it min" } ?: "-", "Of the last calls listed below. Should stay near 1 minute.")
            RowItem("Last usage sync", hms(Store.l("last_usage_sync", 0)))
            RowItem("Last fault sync", hms(Store.l("last_fault_sync", 0)))
            RowItem("Last settings sync", hms(Store.l("last_settings_sync", 0)))
            RowItem("Inverter input range", if (Store.b("ac_appliance", false)) "Appliance" else "UPS", "Decides where grid loss is detected")
        }
        Section("Grid changes")
        GCard(Modifier.fillMaxWidth()) {
            val flips = Store.s("grid_flips", "").lines().filter { it.isNotBlank() }.map { it.split("|") }.filter { it.size >= 4 }
            if (flips.isEmpty()) Text("No grid change seen yet. After the first outage this shows the grid voltage at the moment the app noticed it.", color = C.dim, fontSize = 13.sp)
            flips.take(10).forEach { f ->
                RowItem(if (f[1] == "on") "Grid came back" else "Grid went off", if (f[3] == "known") "${f[2]} V" else "no voltage sent",
                    hms(f[0].toLongOrNull() ?: 0))
            }
        }
        if (!Store.secureOk) {
            Section("Storage")
            GCard(Modifier.fillMaxWidth(), glow = C.danger) { Text("This phone could not give the app encrypted storage, so the API key and passcode are kept without encryption.", color = C.danger, fontSize = 13.sp) }
        }
        Section("Silenced alerts")
        GCard(Modifier.fillMaxWidth()) {
            val now = System.currentTimeMillis()
            val on = pk.nisar.solarmaster.core.AlertEngine.rules.filter { pk.nisar.solarmaster.core.Snooze.isSnoozed(it.id, now) }
            if (on.isEmpty()) Text("None. Tap \"Snooze 1 h\" on an alert to silence it for an hour.", color = C.dim, fontSize = 13.sp)
            on.forEach { r ->
                RowItem(r.title, "Until " + hms(pk.nisar.solarmaster.core.Snooze.until(r.id, now)), "Tap to cancel") { pk.nisar.solarmaster.core.Snooze.clear(r.id) }
            }
        }
        Section("Warning codes on the inverter display")
        GCard(Modifier.fillMaxWidth()) {
            pk.nisar.solarmaster.core.FaultInfo.warnings.forEach { (c, t) -> RowItem("W$c", t) }
        }
        Section("Last 50 calls to the solar provider")
        GCard(Modifier.fillMaxWidth()) {
            val calls = SolarApi.recentCalls()
            if (calls.isEmpty()) Text("No calls yet.", color = C.dim, fontSize = 13.sp)
            calls.forEach { c ->
                Column(Modifier.padding(vertical = 5.dp)) {
                    Text("${hms(c.time)}  ·  ${c.ms} ms", color = C.dim, fontSize = 11.sp)
                    Text(c.what, color = C.text, fontSize = 13.sp, fontFamily = FontFamily.Monospace)
                    Text(c.result, color = if (c.result == "OK") C.batt else C.danger, fontSize = 12.sp)
                }
            }
        }
    }
}
