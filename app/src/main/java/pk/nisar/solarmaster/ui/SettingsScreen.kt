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
import kotlinx.coroutines.withContext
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
    var ctl by remember { mutableStateOf(false) }
    var pickType by remember { mutableStateOf(false) }
    var pickGoal by remember { mutableStateOf(false) }
    val gate = rememberGate()
    val scope = rememberCoroutineScope()
    val upd by Updater.state.collectAsState()
    if (ctl) { Column(Modifier.fillMaxSize()) { Row(Modifier.padding(start = 20.dp, top = 12.dp)) { Pill("Back", C.dim, onClick = { ctl = false }) }; Box(Modifier.weight(1f)) { ControlScreen(v) } }; return }
    if (diag) { DiagnosticsScreen(v) { diag = false }; return }
    if (auto) { AutomationScreen(v) { auto = false }; return }
    if (data) { DataScreen { data = false }; return }

    if (pickType) ChoiceDialog("Battery type", listOf("Tubular flooded", "Flat-plate flooded", "AGM", "Gel", "Lithium"),
        pk.nisar.solarmaster.core.SystemProfile.current().battType, onDismiss = { pickType = false }) { o -> Store.set("sp_batt_type", o); pickType = false }

    if (pickGoal) ChoiceDialog("Main goal", listOf("Battery health first", "Fewest grid units first"),
        if (pk.nisar.solarmaster.core.SystemProfile.current().goal == "units") "Fewest grid units first" else "Battery health first",
        onDismiss = { pickGoal = false }) { o -> Store.set("sp_goal", if (o.startsWith("Fewest")) "units" else "health"); pickGoal = false }

    Screen("Settings", "Everything here stays on this phone", action = { Pill("Close", C.dim, onClick = onBack) }) {
        Section("App updates")
        GCard(Modifier.fillMaxWidth()) {
            RowItem("Installed version", BuildConfigLite.version(ctx))
            RowItem("Update access token", if (Store.ghToken.isEmpty()) "Not set" else "Saved", "Only needed if the project is private. A read-only GitHub token. Kept encrypted on this phone.") {
                edit = Edit("GitHub token (read-only)", "", "Leave empty to remove it", KeyboardType.Text) { Store.ghToken = it }
            }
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

        pk.nisar.solarmaster.core.SystemProfile.syncSignature()
        val sp = pk.nisar.solarmaster.core.SystemProfile.current()
        fun n0(x: Double) = if (x % 1.0 == 0.0) x.toInt().toString() else x.toString()
        fun maker(x: Double) = if (x > 0) n0(x) else "Not entered"
        Section("Inverter")
        GCard(Modifier.fillMaxWidth()) {
            RowItem("Inverter controls", "Open", "Output and charging settings, profiles, advice and the tuning report") { ctl = true }
        }

        Section("Battery")
        GCard(Modifier.fillMaxWidth()) {
            if (Store.b("sp_confirm_needed", false)) {
                Text("The battery details changed. The health trend started again today. Check the maker's voltages below, then tap Confirmed.", color = C.warn, fontSize = 13.sp)
                Pill("Confirmed", C.batt, Modifier.padding(vertical = 6.dp)) { Store.set("sp_confirm_needed", false) }
            }
            RowItem("Battery type", sp.battType, "Decides which advice applies; equalization only for flooded types") { pickType = true }
            RowItem("Capacity of one battery", "${n0(sp.capAh)} Ah") { num("Capacity of one battery (Ah)", "sp_cap_ah", sp.capAh.toFloat(), min = 1f, max = 5000f) }
            RowItem("Voltage of one battery", "${n0(sp.battV)} V") { num("Voltage of one battery (V)", "sp_batt_v", sp.battV.toFloat(), min = 1f, max = 60f) }
            RowItem("Batteries in series", "${sp.series}", "Bank: ${n0(sp.bankV)} V, ${n0(sp.capAh)} Ah, about ${sp.bankWh.toInt()} Wh") { num("Batteries in series", "sp_series", sp.series.toFloat(), min = 1f, max = 8f) }
            RowItem("Installed on", sp.installed, "Year and month, for example 2026-08") { text("Installed on", "sp_installed", sp.installed, "For example 2026-08") }
            RowItem("Main goal", if (sp.goal == "units") "Fewest grid units first" else "Battery health first", "Decides which advice comes first and the output source advice") { pickGoal = true }
            RowItem("Reserve to keep in normal use", "${n0(sp.reservePct)} %", "Used for the backup-time estimate") { num("Reserve to keep (%)", "sp_reserve", sp.reservePct.toFloat(), min = 0f, max = 90f) }
            RowItem("Maker's bulk voltage", maker(sp.makerBulk), "While empty, the app never suggests or changes this voltage") { num("Maker's bulk voltage (V), 0 = not entered", "sp_m_bulk", sp.makerBulk.toFloat(), min = 0f, max = 80f) }
            RowItem("Maker's float voltage", maker(sp.makerFloat)) { num("Maker's float voltage (V), 0 = not entered", "sp_m_float", sp.makerFloat.toFloat(), min = 0f, max = 80f) }
            RowItem("Maker's equalization voltage", maker(sp.makerEqual)) { num("Maker's equalization voltage (V), 0 = not entered", "sp_m_equal", sp.makerEqual.toFloat(), min = 0f, max = 80f) }
            RowItem("Largest charging current the maker allows", if (sp.makerMaxChgA > 0) "${n0(sp.makerMaxChgA)} A" else "Not entered",
                "Until entered: ceiling ${sp.chargeCeilingA.toInt()} A (20% of capacity), normal ${sp.chargeTargetA.toInt()} A (10%)") {
                num("Largest charging current (A), 0 = not entered", "sp_m_maxchg", sp.makerMaxChgA.toFloat(), min = 0f, max = 500f)
            }
        }

        Section("Inverter")
        GCard(Modifier.fillMaxWidth()) {
            Text("Pre-filled for the Inverex Yukon 3.2 kW. Change only if the inverter changes.", color = C.dim, fontSize = 12.sp)
            RowItem("Rated output", "${n0(sp.ratedW)} W") { num("Rated output (W)", "capacity_w", sp.ratedW.toFloat(), min = 100f) }
            RowItem("Overload limit", "${n0(sp.overloadPct)} % for ${n0(sp.overloadSec)} s") { num("Overload limit (% of rated)", "sp_ov_pct", sp.overloadPct.toFloat(), min = 100f, max = 300f) }
            RowItem("Overload time", "${n0(sp.overloadSec)} s") { num("Overload time (seconds)", "sp_ov_sec", sp.overloadSec.toFloat(), min = 1f, max = 600f) }
            RowItem("Hard overload", "${n0(sp.overload2Pct)} % for ${n0(sp.overload2Sec)} s") { num("Hard overload (% of rated)", "sp_ov2_pct", sp.overload2Pct.toFloat(), min = 100f, max = 400f) }
            RowItem("Maximum panel power", "${n0(sp.pvMaxW)} W") { num("Maximum panel power (W)", "sp_pv_max_w", sp.pvMaxW.toFloat(), min = 100f) }
            RowItem("Panel working range, from", "${n0(sp.pvMinV)} V") { num("Panel working range, lowest (V)", "sp_pv_min_v", sp.pvMinV.toFloat(), min = 1f) }
            RowItem("Panel working range, to", "${n0(sp.pvMaxV)} V") { num("Panel working range, highest (V)", "sp_pv_max_v", sp.pvMaxV.toFloat(), min = 1f) }
            RowItem("Maximum panel open-circuit voltage", "${n0(sp.pvOcV)} V", "The solar voltage alerts sit 15 V and 5 V under this") { num("Maximum panel open-circuit voltage (V)", "sp_pv_oc_v", sp.pvOcV.toFloat(), min = 50f) }
            RowItem("Maximum charging current", "${n0(sp.maxChgA)} A") { num("Maximum charging current (A)", "sp_max_chg", sp.maxChgA.toFloat(), min = 1f) }
            RowItem("Battery cut-off range", "${n0(sp.cutoffMinV)} to ${n0(sp.cutoffMaxV)} V") { num("Lowest cut-off the inverter allows (V)", "sp_cut_min", sp.cutoffMinV.toFloat(), min = 1f) }
            RowItem("Battery cut-off range, highest", "${n0(sp.cutoffMaxV)} V") { num("Highest cut-off the inverter allows (V)", "sp_cut_max", sp.cutoffMaxV.toFloat(), min = 1f) }
            RowItem("Low-battery warning", "${n0(sp.warnLowV)} V (${n0(sp.warnHighLoadV)} V at high load)") { num("Low-battery warning (V)", "sp_warn_low", sp.warnLowV.toFloat(), min = 1f) }
            RowItem("High battery cut-off", "${n0(sp.highCutV)} V") { num("High battery cut-off (V)", "sp_high_cut", sp.highCutV.toFloat(), min = 1f) }
            RowItem("Grid lost / returns, UPS range", "${n0(sp.grid.upsLow)} V / ${n0(sp.grid.upsBack)} V") { num("UPS range: grid is lost below (V)", "sp_g_ups_low", sp.grid.upsLow.toFloat(), min = 1f) }
            RowItem("Grid lost / returns, Appliance range", "${n0(sp.grid.appLow)} V / ${n0(sp.grid.appBack)} V") { num("Appliance range: grid is lost below (V)", "sp_g_app_low", sp.grid.appLow.toFloat(), min = 1f) }
            RowItem("Grid too high / back", "${n0(sp.grid.highOff)} V / ${n0(sp.grid.highBack)} V") { num("Grid is lost above (V)", "sp_g_high_off", sp.grid.highOff.toFloat(), min = 100f) }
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

        Section("Whole-house breaker (read only)")
        GCard(Modifier.fillMaxWidth()) {
            val br by pk.nisar.solarmaster.service.TuyaMonitor.state.collectAsState()
            Text("Reads the energy counter of the Tuya breaker over your home Wi-Fi. This build cannot switch it.", color = C.dim, fontSize = T.cap)
            SwitchItem("Read the breaker", "Once a minute while the app checks the inverter", Store.b("tuya_on", false)) { Store.set("tuya_on", it) }
            RowItem("Device ID", if (Store.tuyaId.isEmpty()) "Not set" else "Saved", "Kept in encrypted storage") {
                edit = Edit("Device ID", "", "Paste the device ID", KeyboardType.Text) { if (it.length > 8) Store.tuyaId = it }
            }
            RowItem("Local key", if (Store.tuyaKey.length == 16) "Saved" else "Not set", "16 characters. Kept in encrypted storage, never backed up.") {
                edit = Edit("Local key", "", "Paste the 16-character local key", KeyboardType.Password) { if (it.length == 16) Store.tuyaKey = it }
            }
            RowItem("Address", Store.s("tuya_ip", "").ifEmpty { "Not set" }, "Changes by itself if the router gives it a new one") {
                edit = Edit("Breaker address", Store.s("tuya_ip", ""), "For example 192.168.1.107", KeyboardType.Text) { Store.set("tuya_ip", it) }
            }
            RowItem("Find it again", "Search", "Looks on this Wi-Fi for a device that accepts your key") {
                scope.launch {
                    val ip = withContext(kotlinx.coroutines.Dispatchers.IO) { pk.nisar.solarmaster.service.TuyaMonitor.findAgain() }
                    Store.set("tuya_search", if (ip != null) "Found $ip" else "Not found on this network")
                }
            }
            val found = Store.s("tuya_search", ""); if (found.isNotEmpty()) Text(found, color = C.dim, fontSize = T.cap)
            val r = br.reading
            RowItem("Last reading", if (r == null) "None yet" else br.freshness.name.lowercase().replaceFirstChar { it.uppercase() },
                r?.let { "${it.importKwh?.f2() ?: "-"} kWh total · ${it.watts?.toInt() ?: "-"} W · breaker " + (if (it.closed == true) "closed" else if (it.closed == false) "open" else "unknown") }
                    ?: br.error)
            br.error?.let { Text(it, color = C.warn, fontSize = T.cap) }
        }

        Section("Meter starting readings")
        GCard(Modifier.fillMaxWidth()) {
            Text("Units already used on each meter in the current billing period (from the meter itself). Until both are entered, the app never allows a reconnect on budget grounds.", color = C.dim, fontSize = T.cap)
            for (m in 0..1) {
                val b = pk.nisar.solarmaster.service.SimController.baseline(m)
                RowItem("${Store.meterName(m)} used so far", if (b == null) "Not set" else "${n0(b / 100.0)} kWh") {
                    edit = Edit("${Store.meterName(m)}: units used so far", "", "From the meter, for example 42", KeyboardType.Decimal) {
                        it.toDoubleOrNull()?.takeIf { v -> v >= 0 && v < 100000 }?.let { v ->
                            Store.set("ledger_base_$m", Math.round(v * 100))
                            if (Store.s("ledger_base_date", "").isEmpty()) Store.set("ledger_base_date", java.time.LocalDate.now().toString())
                        }
                    }
                }
            }
            RowItem("Entered on", Store.s("ledger_base_date", "").ifEmpty { "Not set" }, "Usage is counted from this date") {
                edit = Edit("Date of the readings", Store.s("ledger_base_date", ""), "Year-month-day, for example 2026-12-08", KeyboardType.Text) {
                    try { java.time.LocalDate.parse(it); Store.set("ledger_base_date", it) } catch (e: Exception) { }
                }
            }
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
                    if (it.length > 8) { Store.apiKey = it }
                }
            }
        }
        
    }

    edit?.let { e ->
        EditDialog(e.title, e.initial, e.hint, e.kb, onDismiss = { edit = null }) { e.save(it); edit = null }
    }
}
