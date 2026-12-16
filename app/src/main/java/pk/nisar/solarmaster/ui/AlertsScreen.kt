@file:OptIn(ExperimentalMaterial3Api::class)

package pk.nisar.solarmaster.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import pk.nisar.solarmaster.core.AlertEngine
import pk.nisar.solarmaster.core.FaultInfo
import pk.nisar.solarmaster.core.Rule
import pk.nisar.solarmaster.data.Fault
import pk.nisar.solarmaster.data.SolarApi
import pk.nisar.solarmaster.data.Store
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private fun minutes(f: Fault): Int = try {
    val (h1, m1) = f.start.split(":").map { it.toInt() }
    val (h2, m2) = f.end.split(":").map { it.toInt() }
    ((h2 * 60 + m2) - (h1 * 60 + m1)).coerceAtLeast(0)
} catch (e: Exception) { 0 }

@Composable
fun AlertsScreen(v: Int) {
    var sub by remember { mutableIntStateOf(0) }
    var faults by remember { mutableStateOf<List<Fault>?>(null) }
    var faultErr by remember { mutableStateOf<String?>(null) }
    var editRule by remember { mutableStateOf<Rule?>(null) }

    LaunchedEffect(sub) {
        if (sub == 1 && faults == null && pk.nisar.solarmaster.data.DeviceLinkRepository.linkOrNull() == null) {
            try { faults = withContext(Dispatchers.IO) { SolarApi.faults("this_month", false) } }
            catch (e: Exception) { faultErr = e.message }
        }
    }

    Screen("Alerts", "Notifications follow your phone's sound mode") {
        SegmentedTabs(listOf("Inbox", "Outages", "Rules"), sub, 0.dp) { sub = it }
        Spacer(Modifier.height(12.dp))
        when (sub) {
            0 -> {
                val log = remember(v) { Store.alerts() }
                if (log.isEmpty()) GCard(Modifier.fillMaxWidth()) { Text("No alerts yet.", color = C.dim) }
                else {
                    val fmt = SimpleDateFormat("d MMM HH:mm", Locale.US)
                    log.take(150).forEach { a ->
                        GCard(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
                            Row {
                                Text(a.title, color = C.text, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, modifier = Modifier.weight(1f))
                                Text(fmt.format(Date(a.time)), color = C.dim, fontSize = 12.sp)
                            }
                            Text(a.text, color = C.dim, fontSize = 13.sp)
                        }
                    }
                    TextButton(onClick = { Store.clearAlerts() }) { Text("Clear log") }
                }
            }
            1 -> if (pk.nisar.solarmaster.data.DeviceLinkRepository.linkOrNull() != null) ServerOutages() else {
                val f = faults
                if (faultErr != null) Text(faultErr ?: "", color = C.danger)
                else if (f == null) Text("Loading…", color = C.dim)
                else {
                    val outages = f.filter { it.isGridFail }
                    val errors = f.filter { !it.isGridFail }
                    val mins = outages.sumOf { minutes(it) }
                    GCard(Modifier.fillMaxWidth()) {
                        Row {
                            Stat("Grid outages", "${outages.size}", C.grid, Modifier.weight(1f))
                            Stat("Time without grid", "${mins / 60}h ${mins % 60}m", C.warn, Modifier.weight(1f))
                            Stat("Errors", "${errors.size}", if (errors.isEmpty()) C.batt else C.danger, Modifier.weight(1f))
                        }
                    }
                    if (errors.isNotEmpty()) {
                        Section("Inverter errors this month")
                        errors.forEach { e ->
                            GCard(Modifier.fillMaxWidth().padding(bottom = 8.dp), glow = C.danger) {
                                Text(e.text, color = C.danger, fontWeight = FontWeight.SemiBold)
                                Text("${e.date} · ${e.start} – ${e.end}", color = C.dim, fontSize = 12.sp)
                                Text(FaultInfo.explain(e.text), color = C.text, fontSize = 13.sp)
                            }
                        }
                    }
                    Section("Grid outages this month")
                    GCard(Modifier.fillMaxWidth()) {
                        if (outages.isEmpty()) Text("None", color = C.dim)
                        outages.take(120).forEach { o ->
                            Row(Modifier.fillMaxWidth().padding(vertical = 5.dp)) {
                                Text(o.date.replace(Regex(" \\d{4}$"), ""), color = C.text, fontSize = 14.sp, modifier = Modifier.weight(1f))
                                Text("${o.start} – ${o.end}", color = C.dim, fontSize = 14.sp, modifier = Modifier.weight(1f))
                                val m = minutes(o)
                                Text(if (m >= 60) "${m / 60}h ${m % 60}m" else "${m}m", color = C.warn, fontSize = 14.sp)
                            }
                        }
                    }
                    Section("Common error codes")
                    GCard(Modifier.fillMaxWidth()) {
                        FaultInfo.all.forEach { (code, text) ->
                            Text("($code) $text", color = C.dim, fontSize = 13.sp, modifier = Modifier.padding(vertical = 4.dp))
                        }
                    }
                }
            }
            else -> {
                AlertEngine.rules.groupBy { it.group }.forEach { (group, list) ->
                    Section(group)
                    GCard(Modifier.fillMaxWidth()) {
                        list.forEach { r ->
                            val on = remember(v, r.id) { AlertEngine.enabled(r.id) }
                            SwitchItem(r.title, r.desc + if (r.sustainMin > 0) " (for ${r.sustainMin} min)" else "", on) { Store.set("en_${r.id}", it) }
                            if (r.thr != null && on) {
                                val t = AlertEngine.thr(r.id)
                                Pill("Level: ${if (t % 1f == 0f) t.toInt().toString() else t.toString()} ${r.unit}", C.dim,
                                    Modifier.padding(bottom = 8.dp)) { editRule = r }
                            }
                        }
                    }
                }
            }
        }
    }
    editRule?.let { r ->
        EditDialog(r.title, AlertEngine.thr(r.id).toString(), "Warning level in ${r.unit}", KeyboardType.Decimal,
            onDismiss = { editRule = null }) { txt ->
            txt.toFloatOrNull()?.let { Store.set("thr_${r.id}", it) }
            editRule = null
        }
    }
}
