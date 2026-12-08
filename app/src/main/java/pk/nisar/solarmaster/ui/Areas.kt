package pk.nisar.solarmaster.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import pk.nisar.solarmaster.core.ChangeLog
import pk.nisar.solarmaster.core.CmdState
import pk.nisar.solarmaster.core.Commands
import pk.nisar.solarmaster.core.Reasons
import pk.nisar.solarmaster.data.db.History
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun EnergyArea(v: Int, onGear: () -> Unit, startTab: Int = 0) =
    AreaScaffold("Energy", listOf("Meters", "History", "Forecast", "Battery", "Loads"), onGear, startTab) { i -> when(i) { 0 -> MetersScreen(v); 1 -> HistoryScreen(v); 2 -> ForecastScreen(); 3 -> BatteryScreen(); else -> LoadsScreen() } }

@Composable
fun ActivityArea(v: Int, onGear: () -> Unit, startTab: Int = 0) =
    AreaScaffold("Activity", listOf("Decisions", "Alerts", "Changes", "Maintenance", "Reports", "Phones"), onGear, startTab) { i ->
        when (i) { 0 -> DecisionsScreen(v); 1 -> AlertsScreen(v); 2 -> ChangesScreen(v); 3 -> MaintenanceScreen(); 4 -> ReportsScreen(); else -> PhonesScreen() }
    }

private val stamp = SimpleDateFormat("d MMM HH:mm", Locale.US)

/** What the controller decided, in plain words, with the reasons and the numbers it used. */
@Composable
fun DecisionsScreen(v: Int) {
    var rows by remember { mutableStateOf<List<pk.nisar.solarmaster.data.db.DecisionRow>?>(null) }
    LaunchedEffect(v) { rows = withContext(Dispatchers.IO) { History.decisions(100) } }
    Screen("Decisions", null) {
        StatusBanner(Kind.Info, "Simulation", "This version records what it would do. It does not switch the breaker.", modifier = Modifier.padding(bottom = 12.dp))
        val r = rows
        if (r == null) Text("Loading…", color = C.dim)
        else if (r.isEmpty()) EmptyState(Ic.Pulse, "Nothing recorded yet. Decisions appear here every few minutes.")
        else r.forEach { d ->
            GCard(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
                Row {
                    Text(actionText(d.action), color = C.text, fontWeight = FontWeight.SemiBold, fontSize = T.body, modifier = Modifier.weight(1f))
                    Text(stamp.format(Date(d.time)), color = C.dim, fontSize = T.cap)
                }
                d.reasons.split(",").filter { it.isNotBlank() }.forEach { Text(Reasons.explain(it), color = C.text, fontSize = T.cap, modifier = Modifier.padding(top = 2.dp)) }
                Text("Your choice: ${intentText(d.intent)}", color = C.dim, fontSize = T.cap, modifier = Modifier.padding(top = 4.dp))
                Text(d.inputs, color = C.dim, fontSize = T.cap)
            }
        }
    }
}

fun actionText(a: String) = when (a) {
    "HOLD" -> "Keep things as they are"
    "REQUEST_ON" -> "Would switch the grid on"
    "REQUEST_OFF" -> "Would switch the grid off"
    "ALERT_ONLY" -> "Needs your attention"
    else -> a
}

fun intentText(i: String) = when (i) { "KEEP_ON" -> "Keep ON"; "KEEP_OFF" -> "Keep OFF"; else -> "Auto" }

/** Every inverter setting change, with who asked for it and whether the inverter confirmed it. */
@Composable
fun ChangesScreen(v: Int) {
    var journal by remember { mutableStateOf<List<pk.nisar.solarmaster.core.Cmd>>(emptyList()) }
    var unavailable by remember { mutableStateOf(false) }
    LaunchedEffect(v) {
        val result = withContext(Dispatchers.IO) { runCatching { Commands.all() } }
        unavailable = result.isFailure
        journal = result.getOrDefault(emptyList())
    }
    val old = remember(v) { ChangeLog.all() }
    Screen("Changes", null) {
        if (unavailable) Text("Command history unavailable",color=C.warn)
        else if (journal.isEmpty() && old.isEmpty()) EmptyState(Ic.Wrench, "No changes yet.")
        journal.take(60).forEach { c ->
            GCard(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
                Row {
                    Text(c.key.replace('_', ' '), color = C.text, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                    Text(stamp.format(Date(c.time)), color = C.dim, fontSize = T.cap)
                }
                Text("${c.from} to ${c.to}", color = C.text, fontSize = T.body)
                val (txt, col) = when (c.state) {
                    CmdState.CONFIRMED -> "Confirmed by the inverter" to C.batt
                    CmdState.ACCEPTED -> "Sent, not checked yet" to C.warn
                    CmdState.UNCONFIRMED -> "Sent, but the inverter did not show it" to C.warn
                    CmdState.REJECTED -> "Rejected" to C.danger
                    CmdState.BLOCKED -> "Not sent" to C.danger
                    CmdState.REQUESTED -> "Sending" to C.warn
                }
                Text(txt + " · " + c.source.name.lowercase() + (if (c.note.isNotBlank() && c.state in listOf(CmdState.BLOCKED, CmdState.REJECTED)) " · ${c.note}" else ""), color = col, fontSize = T.cap)
            }
        }
    }
}
