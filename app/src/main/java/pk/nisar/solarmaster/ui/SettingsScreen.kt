@file:OptIn(ExperimentalMaterial3Api::class)

package pk.nisar.solarmaster.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import pk.nisar.solarmaster.BuildConfigLite
import pk.nisar.solarmaster.data.UpdateState
import pk.nisar.solarmaster.data.Updater
import pk.nisar.solarmaster.core.MeterEngine
import pk.nisar.solarmaster.data.SolarApi
import pk.nisar.solarmaster.data.Store
import pk.nisar.solarmaster.service.Engine

private class Edit(val title: String, val initial: String, val hint: String?, val kb: KeyboardType, val save: (String) -> Unit)

@Composable
fun SettingsScreen(v: Int, onBack: () -> Unit) {
    val ctx = LocalContext.current
    var edit by remember { mutableStateOf<Edit?>(null) }
    fun num(title: String, key: String, cur: Float, hint: String? = null, min: Float = 0f, max: Float = 100000f) {
        edit = Edit(title, if (cur % 1f == 0f) cur.toInt().toString() else cur.toString(), hint, KeyboardType.Decimal) {
            it.toFloatOrNull()?.let { x -> Store.set(key, x.coerceIn(min, max)) }
        }
    }
    fun int(title: String, key: String, cur: Int, hint: String? = null, min: Int, max: Int) {
        edit = Edit(title, cur.toString(), hint, KeyboardType.Number) { it.toIntOrNull()?.let { x -> Store.set(key, x.coerceIn(min, max)) } }
    }
    fun text(title: String, key: String, cur: String, hint: String? = null) {
        edit = Edit(title, cur, hint, KeyboardType.Text) { if (it.isNotBlank()) Store.set(key, it) }
    }

    var diag by remember { mutableStateOf(false) }
    var auto by remember { mutableStateOf(false) }
    var data by remember { mutableStateOf(false) }
    val gate = rememberGate()
    val scope = rememberCoroutineScope()
    val upd by Updater.state.collectAsState()
    if (diag) { DiagnosticsScreen(v) { diag = false }; return }
    if (auto) { AutomationScreen(v) { auto = false }; return }
    if (data) { DataScreen { data = false }; return }

    Screen("Settings", "Everything here stays on this phone", action = { Pill("✕ Close", C.dim, onClick = onBack) }) {
        Section("App updates")
        GCard(Modifier.fillMaxWidth()) {
            RowItem("Installed version", BuildConfigLite.version(ctx))
            when (val u = upd) {
                is UpdateState.Idle -> RowItem("Check for updates", "Check") { scope.launch { Updater.check(ctx) } }
                is UpdateState.Checking -> Text("Checking…", color = C.dim, fontSize = 14.sp, modifier = Modifier.padding(vertical = 10.dp))
                is UpdateState.UpToDate -> RowItem("You have the newest version", "Check again") { scope.launch { Updater.check(ctx) } }
                is UpdateState.Available -> {
                    Text("Version 1.0.${u.rel.build} is available", color = C.batt, fontSize = 16.sp, modifier = Modifier.padding(top = 8.dp))
                    Text(u.rel.notes.lineSequence().filter { !it.startsWith("sha256") }.joinToString("\n").trim(), color = C.dim, fontSize = 12.sp)
                    Button(onClick = { scope.launch { Updater.download(ctx, u.rel) } }, modifier = Modifier.fillMaxWidth().padding(top = 10.dp)) { Text("Update now") }
                }
                is UpdateState.Downloading -> {
                    Text("Downloading… ${(u.progress * 100).toInt()}%", color = C.text, fontSize = 14.sp, modifier = Modifier.padding(top = 8.dp))
                    LinearProgressIndicator(progress = { u.progress }, modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp))
                }
                is UpdateState.Ready -> {
                    val allowed = Updater.canInstall(ctx)
                    Text(if (allowed) "Ready to install. Android will ask you to confirm." else "Android needs your one-time approval to let this app install updates.",
                        color = C.text, fontSize = 14.sp, modifier = Modifier.padding(top = 8.dp))
                    Button(onClick = { if (allowed) Updater.install(ctx, u.file) else Updater.openInstallPermission(ctx) },
                        modifier = Modifier.fillMaxWidth().padding(top = 10.dp)) { Text(if (allowed) "Install" else "Allow installs") }
                }
                is UpdateState.Failed -> {
                    Text(u.message, color = C.danger, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp))
                    RowItem("Try again", "Check") { scope.launch { Updater.check(ctx) } }
                }
            }
        }

        Section("Meters")
        GCard(Modifier.fillMaxWidth()) {
            RowItem("Unit limit per meter", "${Store.limit.toInt()}") { num("Unit limit per meter", "limit", Store.limit, min = 1f) }
            RowItem("Warning levels", Store.warnLevels, "Units at which you are notified") {
                text("Warning levels", "warn_levels", Store.warnLevels, "Comma separated, for example 120,140,150")
            }
            RowItem("Meter reading day", "${Store.readingDay}", "Counters reset on this day of the month") {
                int("Meter reading day", "reading_day", Store.readingDay, min = 1, max = 31)
            }
            RowItem("${Store.meterName(0)} starts on day", "${Store.switchDayA}") { int("${Store.meterName(0)} starts on day", "switch_a", Store.switchDayA, min = 1, max = 31) }
            RowItem("${Store.meterName(1)} starts on day", "${Store.switchDayB}") { int("${Store.meterName(1)} starts on day", "switch_b", Store.switchDayB, min = 1, max = 31) }
            RowItem("Reminder times", Store.reminderTimes, "When a meter change is due") {
                text("Reminder times", "reminder_times", Store.reminderTimes, "24-hour times, comma separated, for example 17:00,21:00,01:00")
            }
            RowItem("Water pump estimate", "${Store.pumpPerMonth.toInt()} units / month", "Not measured by the inverter") {
                num("Water pump units per month", "pump_month", Store.pumpPerMonth)
            }
            RowItem("Name of first meter", Store.meterName(0)) { text("Name of first meter", "meter_name_0", Store.meterName(0)) }
            RowItem("Name of second meter", Store.meterName(1)) { text("Name of second meter", "meter_name_1", Store.meterName(1)) }
            RowItem("Meter in use now", Store.meterName(MeterEngine.activeMeter()), "Change it from the Meters tab")
        }

        Section("Monitoring")
        GCard(Modifier.fillMaxWidth()) {
            SwitchItem("Live monitoring", "Permanent notification with grid state. Off = checks about every 15 minutes.", Store.liveEnabled) {
                Store.set("live", it)
                if (it) Engine.startService(ctx) else Engine.stopService(ctx)
            }
            RowItem("Check every", "${Store.pollSec} s", "30 to 600 seconds. The provider allows 30 requests a minute; this app never sends more than ${SolarApi.MAX_PER_MIN}.") {
                int("Check every (seconds)", "poll_sec", Store.pollSec, min = 30, max = 600)
            }
            RowItem("Requests in the last minute", "${SolarApi.requestsLastMinute}")
        }

        Section("System")
        GCard(Modifier.fillMaxWidth()) {
            RowItem("Electricity rate", "Rs ${Store.rate.toInt()} / unit") { num("Electricity rate (Rs per unit)", "rate", Store.rate) }
            RowItem("Inverter capacity", "${Store.capacityW.toInt()} W") { num("Inverter capacity (W)", "capacity_w", Store.capacityW, min = 100f) }
            RowItem("Solar panels (good weather)", "${Store.panelW.toInt()} W") { num("Solar panel output (W)", "panel_w", Store.panelW, min = 100f) }
            RowItem("Location", "${Store.lat}, ${Store.lon}", "Used for sunrise and sunset") {
                edit = Edit("Latitude, longitude", "${Store.lat}, ${Store.lon}", "For example 33.57, 72.64", KeyboardType.Text) {
                    val p = it.split(",").mapNotNull { x -> x.trim().toFloatOrNull() }
                    if (p.size == 2) { Store.set("lat", p[0]); Store.set("lon", p[1]) }
                }
            }
        }

        Section("Data")
        GCard(Modifier.fillMaxWidth()) {
            RowItem("History, export and backup", "Open", "Every day the app has seen, CSV export, backup and restore") { data = true }
        }

        Section("Automation")
        GCard(Modifier.fillMaxWidth()) {
            RowItem("Automation", if (pk.nisar.solarmaster.core.Automation.enabled) (if (pk.nisar.solarmaster.core.Automation.dryRun) "Dry run" else "On") else "Off",
                "Rules that change inverter settings by themselves, with limits") { auto = true }
        }

        Section("Help")
        GCard(Modifier.fillMaxWidth()) {
            RowItem("Diagnostics", "Open", "Last calls to the provider, service state, sync times") { diag = true }
        }

        Section("Security")
        GCard(Modifier.fillMaxWidth()) {
            RowItem("Passcode for inverter changes", if (Store.pin.isEmpty()) "Not set" else "Change", if (Store.pin.isEmpty()) null else "Asks for the current passcode first") {
                val ask = {
                    edit = Edit("New passcode", "", "At least 4 digits. Leave empty to cancel.", KeyboardType.NumberPassword) {
                        if (it.length >= 4 && it.all(Char::isDigit)) { Store.pin = it; Lock.until = 0 }
                    }
                }
                if (Store.pin.isEmpty()) ask() else gate(true, ask)
            }
            RowItem("API key", "Replace", "Use this after you regenerate the key in iSetting") {
                edit = Edit("New API key", "", "Paste the new key", KeyboardType.Password) {
                    if (it.length > 8) { Store.apiKey = it; Store.set("paused_until", 0L) }
                }
            }
        }
        
    }

    edit?.let { e ->
        EditDialog(e.title, e.initial, e.hint, e.kb, onDismiss = { edit = null }) { e.save(it); edit = null }
    }
}
