@file:OptIn(ExperimentalMaterial3Api::class)

package pk.nisar.solarmaster.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import pk.nisar.solarmaster.core.AutoLogic
import pk.nisar.solarmaster.core.Automation
import pk.nisar.solarmaster.data.Store
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun AutomationScreen(v: Int, onBack: () -> Unit) {
    var tick by remember { mutableIntStateOf(0) }
    var edit by remember { mutableStateOf<String?>(null) }
    val gate = rememberGate()
    val fmt = SimpleDateFormat("d MMM HH:mm", Locale.US)
    key(tick, v) {
        Screen("Automation", "Off until you switch it on", action = { Pill("← Back", C.dim, onClick = onBack) }) {
            GCard(Modifier.fillMaxWidth()) {
                SwitchItem("Automation", "Master switch. Everything below stays idle while this is off.", Automation.enabled) { on -> if (on) gate(true) { Automation.enabled = true; tick++ } else { Automation.enabled = false; tick++ } }
                SwitchItem("Dry run", "Only write what it would do. Nothing is sent to the inverter. Turn off only after the log looks right.", Automation.dryRun) { dry -> if (!dry) gate(true) { Automation.dryRun = false; tick++ } else { Automation.dryRun = true; tick++ } }
            }
            Section("Templates")
            GCard(Modifier.fillMaxWidth()) {
                AutoLogic.templates.forEach { t ->
                    SwitchItem(t.title, t.desc, Automation.templateOn(t.id)) { on -> if (on) gate(true) { Store.set("auto_t_${t.id}", true); tick++ } else { Store.set("auto_t_${t.id}", false); tick++ } }
                }
                Text("Charge voltages and battery cut-offs are never changed automatically.", color = C.dim, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
            }
            Section("Safety limits")
            GCard(Modifier.fillMaxWidth()) {
                RowItem("Most changes per day", "${Automation.maxPerDay}", "Today: ${Automation.changesToday()}") { edit = "max" }
                RowItem("Shortest gap between changes", "${Automation.minGapMin} min") { edit = "gap" }
                Text("If a change fails, automation turns itself off.", color = C.dim, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
            }
            Section("Action log")
            GCard(Modifier.fillMaxWidth()) {
                val lines = Automation.logLines()
                if (lines.isEmpty()) Text("Nothing yet.", color = C.dim, fontSize = 13.sp)
                lines.take(30).forEach { (t, text) ->
                    Column(Modifier.padding(vertical = 5.dp)) {
                        Text(fmt.format(Date(t)), color = C.dim, fontSize = 11.sp)
                        Text(text, color = C.text, fontSize = 13.sp)
                    }
                }
            }
        }
        edit?.let { which ->
            val isMax = which == "max"
            EditDialog(if (isMax) "Most changes per day" else "Shortest gap (minutes)",
                (if (isMax) Automation.maxPerDay else Automation.minGapMin).toString(), null, KeyboardType.Number, onDismiss = { edit = null }) { txt ->
                txt.toIntOrNull()?.let { n -> if (isMax) Store.set("auto_max_day", n.coerceIn(1, 20)) else Store.set("auto_gap_min", n.coerceIn(5, 720)) }
                edit = null; tick++
            }
        }
    }
}
