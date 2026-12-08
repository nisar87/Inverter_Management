@file:OptIn(ExperimentalMaterial3Api::class)

package pk.nisar.solarmaster.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pk.nisar.solarmaster.core.Advice
import pk.nisar.solarmaster.core.AdviceInput
import pk.nisar.solarmaster.core.DayStats
import pk.nisar.solarmaster.core.FaultLog
import pk.nisar.solarmaster.core.SystemProfile
import pk.nisar.solarmaster.core.Advisor
import pk.nisar.solarmaster.core.Biometric
import pk.nisar.solarmaster.core.Change
import pk.nisar.solarmaster.core.ChangeLog
import pk.nisar.solarmaster.core.PinGuard
import pk.nisar.solarmaster.core.Profile
import pk.nisar.solarmaster.core.Profiles
import androidx.compose.ui.platform.LocalContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import pk.nisar.solarmaster.data.Fault
import pk.nisar.solarmaster.data.Setting
import pk.nisar.solarmaster.data.SolarApi
import pk.nisar.solarmaster.data.Store

/** The passcode is asked once and then stays unlocked for 30 minutes. */
object Lock {
    @Volatile var until = 0L
    val open: Boolean get() = System.currentTimeMillis() < until
    fun unlock() { until = System.currentTimeMillis() + 30 * 60_000L }
}

private val groups = listOf(
    "Power source" to listOf("output_source_priority", "charger_source_priority", "smart_output_source", "ac_input_range", "output_volt"),
    "Battery" to listOf("battery_type", "battery_cut-off_volt", "back_to_grid_volt", "back_to_discharge_volt",
        "bulk_charging_volt", "float_charging_volt", "ac_charging_current", "max_charging_current"),
    "Protection" to listOf("overload_bypass", "overload_restart", "over_temperature_restart", "fault_code_record"),
    "Display and sound" to listOf("buzzer", "backlight_on", "lcd_display_go_to_default", "alarm_on_source_interrupt"),
)

private val help = mapOf(
    "output_source_priority" to "Utility: grid first. Solar: solar first, grid covers the rest. SBU: solar, then battery, grid last.",
    "charger_source_priority" to "Which source may charge the battery.",
    "ac_input_range" to "UPS: narrow grid range, fast switching. Appliance: accepts a wider grid voltage.",
    "battery_cut-off_volt" to "Battery voltage where the inverter stops to protect the battery.",
    "back_to_grid_volt" to "In SBU/solar priority: battery voltage where the load returns to grid.",
    "back_to_discharge_volt" to "Battery voltage where the load goes back to battery after charging.",
    "ac_charging_current" to "Maximum charging current taken from the grid.",
    "max_charging_current" to "Maximum total charging current (solar + grid).",
    "overload_bypass" to "On overload in battery mode, pass the load directly to grid if available.",
    "overload_restart" to "Restart automatically after an overload fault.",
    "over_temperature_restart" to "Restart automatically after an over-temperature fault.",
)

@Composable
fun ControlScreen(v: Int) {
    val scope = rememberCoroutineScope()
    var settings by remember { mutableStateOf<List<Setting>>(emptyList()) }
    var faults by remember { mutableStateOf<List<Fault>>(emptyList()) }
    var msg by remember { mutableStateOf<String?>(null) }
    var msgOk by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }
    var pick by remember { mutableStateOf<Setting?>(null) }
    var pending by remember { mutableStateOf<Pair<Setting, String>?>(null) }   // waiting for confirmation
    var askPin by remember { mutableStateOf<(() -> Unit)?>(null) }
    var history by remember { mutableStateOf(ChangeLog.all()) }
    var profiles by remember { mutableStateOf(Profiles.all()) }
    var saveProfile by remember { mutableStateOf(false) }
    var report by remember { mutableStateOf(false) }
    var applyProfile by remember { mutableStateOf<Profile?>(null) }
    val ctx = LocalContext.current

    LaunchedEffect(reload) {
        busy = true
        try {
            settings = withContext(Dispatchers.IO) { SolarApi.settings() }
            if (faults.isEmpty()) {
                delay(1500)
                faults = withContext(Dispatchers.IO) { try { SolarApi.faults("this_month", true) } catch (e: Exception) { emptyList() } }
            }
        } catch (e: Exception) { msg = e.message; msgOk = false }
        busy = false
    }

    /** Runs [action] once the user has proven it is them (fingerprint if enabled, else passcode). */
    fun gate(action: () -> Unit) {
        when {
            Lock.open -> action()
            Store.b("use_bio", false) && Biometric.available(ctx) ->
                Biometric.prompt(ctx, onOk = { Lock.unlock(); action() }, onFail = { askPin = action })
            else -> askPin = action
        }
    }

    fun request(s: Setting, value: String) {
        if (value == s.value) return
        gate { pending = s to value }
    }

    /** Sends one change, waits, reads the settings back and records what the inverter really shows. */
    suspend fun sendOne(s: Setting, value: String): Boolean {
        val r = withContext(Dispatchers.IO) { pk.nisar.solarmaster.core.Commands.send(pk.nisar.solarmaster.core.Source.MANUAL, s.key, s.value, value, null, s.options) }
        delay(4000)
        val now = withContext(Dispatchers.IO) { try { SolarApi.settings() } catch (e: Exception) { emptyList() } }
        if (now.isNotEmpty()) settings = now
        val shown = now.firstOrNull { it.key == s.key }?.value
        val ok = shown == value
        pk.nisar.solarmaster.core.Commands.result(s.key, ok)
        ChangeLog.add(Change(System.currentTimeMillis(), s.key, s.label, s.value, value, ok))
        history = ChangeLog.all()
        msg = if (ok) "${s.label} is now $value (confirmed by the inverter). $r"
        else "${s.label}: sent $value, but the inverter shows ${shown ?: "nothing"}. Check again in a minute."
        msgOk = ok
        return ok
    }

    val advice = remember(settings, faults, v) {
        val m = pk.nisar.solarmaster.core.MeterEngine.activeMeter()
        val over = try { pk.nisar.solarmaster.core.MeterEngine.forecast(m).let { it.crossDate != null } } catch (e: Exception) { null }
        Advisor.advise(AdviceInput(settings, SystemProfile.current(), DayStats.all(), FaultLog.all(), java.time.LocalDate.now().toString(), over))
    }

    if (report) { TunerScreen(v) { report = false }; return }

    Screen("Control", "Change inverter settings from here", action = { Pill(if (busy) "…" else "Refresh", C.dim) { if (!busy) reload++ } }) {
        msg?.let {
            GCard(Modifier.fillMaxWidth().padding(bottom = 12.dp), glow = if (msgOk) C.batt else C.danger) {
                Text(it, color = if (msgOk) C.batt else C.danger, fontSize = 14.sp)
            }
        }
        if (settings.isEmpty()) {
            Text(if (busy) "Loading settings…" else "No settings loaded.", color = C.dim)
            return@Screen
        }

        Section(Advisor.headline(advice))
        advice.forEach { a ->
            GCard(Modifier.fillMaxWidth().padding(bottom = 8.dp), glow = if (a.info) C.dim else C.solar) {
                Text(a.title, color = C.text, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                Text(if (a.advised != null) "${a.current}  →  ${a.advised}" else a.current, color = if (a.advised != null) C.batt else C.dim, fontWeight = FontWeight.Bold, fontSize = 20.sp, modifier = Modifier.padding(top = 4.dp))
                Text(a.reason, color = C.text, fontSize = 14.sp, modifier = Modifier.padding(top = 6.dp))
                if (a.data.isNotBlank()) Text(a.data, color = C.dim, fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp))
                if (a.cost.isNotBlank()) Text(a.cost, color = C.dim, fontSize = 13.sp, modifier = Modifier.padding(top = 2.dp))
                val s = settings.firstOrNull { it.key == a.key }
                if (s != null && a.advised != null && a.oneTap) {
                    Spacer(Modifier.height(8.dp))
                    Pill("Review", C.solar) { request(s, a.advised) }
                }
            }
        }
        Text("These are suggestions. For charging voltages, follow your battery maker.",
            color = C.dim, fontSize = 12.sp, modifier = Modifier.padding(4.dp))
        GCard(Modifier.fillMaxWidth().padding(top = 8.dp)) {
            RowItem("Tuning report", "Open", "The 15-day review of your battery and settings") { report = true }
        }

        Section("Profiles")
        GCard(Modifier.fillMaxWidth()) {
            if (profiles.isEmpty()) Text("No profiles yet. Save the current settings to switch between them later.", color = C.dim, fontSize = 13.sp)
            profiles.forEach { p ->
                RowItem(p.name, "Apply", "${p.values.size} settings") { applyProfile = p }
            }
            Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Pill("Save current as profile", C.accent) { saveProfile = true }
            }
            Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                profiles.take(3).forEach { l -> Pill("Delete ${l.name}", C.dim) { Profiles.delete(l.name); profiles = Profiles.all() } }
            }
        }

        if (history.isNotEmpty()) {
            Section("Changes made from this app")
            GCard(Modifier.fillMaxWidth()) {
                val fmt = SimpleDateFormat("d MMM HH:mm", Locale.US)
                history.take(15).forEach { c ->
                    val cur = settings.firstOrNull { it.key == c.key }
                    RowItem(c.label, if (c.verified) "${c.from} → ${c.to}" else "${c.from} → ${c.to} (not confirmed)", fmt.format(Date(c.time)),
                        if (ChangeLog.canUndo(c, cur?.value) && cur != null) ({ request(cur, c.from) }) else null)
                }
                Text("Tap a confirmed row to undo it.", color = C.dim, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
            }
        }

        if (Biometric.available(ctx)) {
            var bio by remember { mutableStateOf(Store.b("use_bio", false)) }
            GCard(Modifier.fillMaxWidth().padding(top = 12.dp)) {
                SwitchItem("Use fingerprint or face", "Instead of typing the passcode before changes", bio) { bio = it; Store.set("use_bio", it) }
            }
        }

        val used = HashSet<String>()
        (groups + ("Other" to emptyList<String>())).forEach { (title, keys) ->
            val list = if (title == "Other") settings.filter { it.key !in used }
            else keys.mapNotNull { k -> settings.firstOrNull { it.key == k } }.also { l -> used.addAll(l.map { it.key }) }
            if (list.isNotEmpty()) {
                Section(title)
                GCard(Modifier.fillMaxWidth()) {
                    list.forEach { s -> RowItem(s.label, s.value, help[s.key]) { pick = s } }
                }
            }
        }
    }

    pick?.let { s ->
        ChoiceDialog(s.label, s.options, s.value, onDismiss = { pick = null }) { o -> pick = null; request(s, o) }
    }

    askPin?.let { req ->
        var pin by remember { mutableStateOf("") }
        var err by remember { mutableStateOf<String?>(null) }
        val creating = Store.pin.isEmpty()
        val wait = PinGuard.waitLeft()
        AlertDialog(onDismissRequest = { askPin = null },
            title = { Text(if (creating) "Create a passcode" else "Enter passcode") },
            text = {
                Column {
                    Text(if (creating) "This passcode protects inverter changes. You enter it once, then changes stay unlocked for 30 minutes."
                    else "Needed once, then changes stay unlocked for 30 minutes.", color = C.dim, fontSize = 13.sp)
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(value = pin, onValueChange = { pin = it.filter(Char::isDigit).take(8) }, singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword))
                    if (wait > 0) Text("Too many wrong tries. Wait ${(wait / 1000 + 59) / 60} min.", color = C.danger, fontSize = 13.sp)
                    err?.let { Text(it, color = C.danger, fontSize = 13.sp) }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (creating) {
                        if (pin.length < 4) err = "Use at least 4 digits" else { Store.pin = pin; Lock.unlock(); askPin = null; req() }
                    } else if (PinGuard.waitLeft() > 0) { err = "Locked for now" }
                    else if (pin == Store.pin) { PinGuard.succeeded(); Lock.unlock(); askPin = null; req() }
                    else { PinGuard.failed(); err = "Wrong passcode" }
                }) { Text("OK") }
            },
            dismissButton = { TextButton(onClick = { askPin = null }) { Text("Cancel") } })
    }

    if (saveProfile) {
        var name by remember { mutableStateOf("") }
        var withVolts by remember { mutableStateOf(false) }
        AlertDialog(onDismissRequest = { saveProfile = false },
            title = { Text("Save current settings as a profile") },
            text = {
                Column {
                    Text("Give it a name, for example Summer or Winter. It stores the settings the inverter has right now.", color = C.dim, fontSize = 13.sp)
                    OutlinedTextField(value = name, onValueChange = { name = it.take(30) }, singleLine = true, modifier = Modifier.padding(top = 8.dp))
                    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically, modifier = Modifier.padding(top = 8.dp)) {
                        Checkbox(checked = withVolts, onCheckedChange = { withVolts = it })
                        Text("Include charging voltages (bulk, float, equalization). Only if you have the battery maker's values.", fontSize = 12.sp)
                    }
                }
            },
            confirmButton = { TextButton(onClick = {
                if (name.isNotBlank()) { Profiles.save(Profiles.fromSettings(name, settings, withVolts)); profiles = Profiles.all() }
                saveProfile = false
            }) { Text("Save") } },
            dismissButton = { TextButton(onClick = { saveProfile = false }) { Text("Cancel") } })
    }

    applyProfile?.let { p ->
        val changes = Profiles.diff(settings, p)
        AlertDialog(onDismissRequest = { applyProfile = null },
            title = { Text("Apply \"${p.name}\"?") },
            text = {
                Column {
                    if (changes.isEmpty()) Text("The inverter already matches this profile.")
                    else {
                        Text("These ${changes.size} settings will be sent one at a time, each checked after sending. It stops at the first problem.", color = C.dim, fontSize = 13.sp)
                        Spacer(Modifier.height(8.dp))
                        changes.forEach { (s, v) -> Text("${s.label}: ${s.value} → $v", fontSize = 13.sp, color = if (Profiles.isChargingVoltage(s.key)) C.danger else C.text) }
                        if (changes.any { Profiles.isChargingVoltage(it.first.key) })
                            Text("Red rows are charging voltages. Apply them only if they match the battery maker's figures.", color = C.danger, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
                        Text("One change every 20 seconds, so this takes about ${changes.size * 25 / 60 + 1} minutes.", color = C.dim, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
                    }
                }
            },
            confirmButton = {
                if (changes.isNotEmpty()) TextButton(onClick = {
                    applyProfile = null
                    gate {
                        busy = true; msg = null
                        scope.launch {
                            var done = 0
                            try { for ((n, c) in changes.withIndex()) { if (n > 0) delay(20_000); if (!sendOne(c.first, c.second)) break; done++ } }
                            catch (e: Exception) { msg = "Stopped after $done change(s): ${e.message}"; msgOk = false }
                            busy = false
                        }
                    }
                }) { Text("Apply") }
            },
            dismissButton = { TextButton(onClick = { applyProfile = null }) { Text("Close") } })
    }

    pending?.let { (s, value) ->
        AlertDialog(onDismissRequest = { pending = null },
            title = { Text("Change ${s.label}?") },
            text = { Text("From  ${s.value}\nTo      $value\n\nThis is sent to the inverter immediately.") },
            confirmButton = {
                TextButton(onClick = {
                    pending = null; busy = true; msg = null
                    scope.launch {
                        try { sendOne(s, value) }
                        catch (e: Exception) { msg = "${s.label} not changed: ${e.message}"; msgOk = false }
                        busy = false
                    }
                }) { Text("Send") }
            },
            dismissButton = { TextButton(onClick = { pending = null }) { Text("Cancel") } })
    }
}
