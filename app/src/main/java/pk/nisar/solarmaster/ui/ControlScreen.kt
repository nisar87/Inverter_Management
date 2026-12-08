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
import pk.nisar.solarmaster.core.Advisor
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
    var askPin by remember { mutableStateOf<Pair<Setting, String>?>(null) }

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

    fun request(s: Setting, value: String) {
        if (value == s.value) return
        if (Lock.open) pending = s to value else askPin = s to value
    }

    val advice = remember(settings, faults, v) { Advisor.advise(settings, faults, Store.daysSnapshot(), Store.capacityW) }

    Screen("Control", "Change inverter settings from here", action = { Pill(if (busy) "…" else "↻ Refresh", C.dim) { if (!busy) reload++ } }) {
        msg?.let {
            GCard(Modifier.fillMaxWidth().padding(bottom = 12.dp), glow = if (msgOk) C.batt else C.danger) {
                Text(it, color = if (msgOk) C.batt else C.danger, fontSize = 14.sp)
            }
        }
        if (settings.isEmpty()) {
            Text(if (busy) "Loading settings…" else "No settings loaded.", color = C.dim)
            return@Screen
        }

        Section("Advisor")
        advice.forEach { a ->
            GCard(Modifier.fillMaxWidth().padding(bottom = 8.dp), glow = if (a.key != null) C.solar else C.batt) {
                Text(a.title, color = C.text, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                Text(a.text, color = C.dim, fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp))
                val s = settings.firstOrNull { it.key == a.key }
                if (s != null && a.value != null) {
                    Spacer(Modifier.height(8.dp))
                    Pill("Set ${s.label} to ${a.value}", C.solar) { request(s, a.value) }
                }
            }
        }
        Text("Suggestions are general guidance. Check your battery maker's values before changing charge voltages.",
            color = C.dim, fontSize = 12.sp, modifier = Modifier.padding(4.dp))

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
                    err?.let { Text(it, color = C.danger, fontSize = 13.sp) }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (creating) {
                        if (pin.length < 4) err = "Use at least 4 digits" else { Store.pin = pin; Lock.unlock(); askPin = null; pending = req }
                    } else if (pin == Store.pin) { Lock.unlock(); askPin = null; pending = req }
                    else err = "Wrong passcode"
                }) { Text("OK") }
            },
            dismissButton = { TextButton(onClick = { askPin = null }) { Text("Cancel") } })
    }

    pending?.let { (s, value) ->
        AlertDialog(onDismissRequest = { pending = null },
            title = { Text("Change ${s.label}?") },
            text = { Text("From  ${s.value}\nTo      $value\n\nThis is sent to the inverter immediately.") },
            confirmButton = {
                TextButton(onClick = {
                    pending = null; busy = true; msg = null
                    scope.launch {
                        try {
                            val r = withContext(Dispatchers.IO) { SolarApi.setSetting(s.key, value) }
                            msg = "${s.label} → $value. $r"; msgOk = true
                            delay(4000)   // give the inverter time to apply before reading back
                        } catch (e: Exception) { msg = "${s.label} not changed: ${e.message}"; msgOk = false }
                        reload++
                    }
                }) { Text("Send") }
            },
            dismissButton = { TextButton(onClick = { pending = null }) { Text("Cancel") } })
    }
}
