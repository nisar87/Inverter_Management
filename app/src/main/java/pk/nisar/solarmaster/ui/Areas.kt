package pk.nisar.solarmaster.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import pk.nisar.solarmaster.core.ChangeLog
import pk.nisar.solarmaster.core.CmdState
import pk.nisar.solarmaster.core.Commands
import pk.nisar.solarmaster.core.Reasons
import pk.nisar.solarmaster.data.db.History
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * GAP-19: three Energy tabs and four Activity tabs instead of five and seven. Related views share a tab and are chosen with a small
 * selector inside it (progressive disclosure). [startTab] keeps the earlier view numbering, so every link into a view still works.
 */
@Composable
fun EnergyArea(v: Int, onGear: () -> Unit, startTab: Int = 0) {
    val (tab, sub) = when (startTab) { 1 -> 1 to 0; 2 -> 2 to 0; 3 -> 2 to 1; 4 -> 1 to 1; else -> 0 to 0 }
    AreaScaffold("Energy", listOf("Bill", "Usage", "Solar"), onGear, tab) { i -> when (i) {
        0 -> MetersScreen(v)
        1 -> SubViews(listOf("History", "Loads"), if (tab == 1) sub else 0) { j -> if (j == 0) HistoryScreen(v) else LoadsScreen() }
        else -> SubViews(listOf("Forecast", "Battery"), if (tab == 2) sub else 0) { j -> if (j == 0) ForecastScreen() else BatteryScreen() }
    } }
}

@Composable
fun ActivityArea(v: Int, onGear: () -> Unit, startTab: Int = 0) {
    val (tab, sub) = when (startTab) { 1 -> 0 to 0; 2 -> 1 to 0; 3 -> 0 to 1; 4 -> 2 to 0; 5 -> 2 to 1; 6 -> 3 to 0; else -> 0 to 0 }
    AreaScaffold("Activity", listOf("History", "Alerts", "Service", "Phones"), onGear, tab) { i -> when (i) {
        0 -> SubViews(listOf("Events", "Changes"), if (tab == 0) sub else 0) { j ->
            if (j == 0) EventsScreen() else ChangesScreen(v) }
        1 -> AlertsScreen(v)
        2 -> SubViews(listOf("Maintenance", "Reports", "Learning"), if (tab == 2) sub else 0) { j -> when (j) { 0 -> MaintenanceScreen(); 1 -> ReportsScreen(); else -> LearningScreen() } }
        else -> PhonesScreen()
    } }
}

/** A small chooser between related views of one tab; the views keep their own screens. */
@Composable
private fun SubViews(labels: List<String>, start: Int, content: @Composable (Int) -> Unit) {
    var current by rememberSaveable { mutableIntStateOf(start.coerceIn(0, labels.size - 1)) }
    Column(Modifier.fillMaxSize()) {
        SubTabs(labels, current) { current = it }
        Box(Modifier.weight(1f).fillMaxWidth().padding(top = 2.dp)) { content(current) }
    }
}

private val stamp = SimpleDateFormat("d MMM HH:mm", Locale.US)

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
    var message by remember { mutableStateOf<String?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    LaunchedEffect(v, reload) {
        val result = withContext(Dispatchers.IO) { runCatching { Commands.all() } }
        unavailable = result.isFailure
        journal = result.getOrDefault(emptyList())
    }
    val old = remember(v) { ChangeLog.all() }
    val shared by pk.nisar.solarmaster.data.SwitchTimeline.state.collectAsState()
    LaunchedEffect(v) { if (pk.nisar.solarmaster.data.DeviceLinkRepository.configured) withContext(Dispatchers.IO) { pk.nisar.solarmaster.data.SwitchTimeline.refresh() } }
    Screen("Changes", null) {
        message?.let { StatusBanner(Kind.Info, "Review", it, modifier = Modifier.padding(bottom = 12.dp)) }
        if (shared.changes.isNotEmpty()) {
            Text("From all phones", color = C.dim, fontSize = T.cap, modifier = Modifier.padding(bottom = 6.dp))
            shared.changes.take(40).forEach { c ->
                GCard(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
                    Row { Text(c.key.replace('_', ' '), color = C.text, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f)); Text(stamp.format(Date(c.atMs)), color = C.dim, fontSize = T.cap) }
                    Text("${c.from} to ${c.to}", color = C.text, fontSize = T.body)
                    Text(when (c.state) { "CONFIRMED" -> "Confirmed by the inverter"; "REJECTED" -> "Not sent, or refused by the inverter"; "REVIEWED" -> "Checked by the owner afterwards"; "UNCONFIRMED" -> "Sent, but not confirmed. Check the inverter."; else -> "Sent, no result recorded yet" },
                        color = if (c.state == "CONFIRMED") C.batt else C.warn, fontSize = T.cap)
                    if (c.state == "UNCONFIRMED" && journal.none { it.opId == c.commandId })
                        ReviewButton(c.commandId, null, c.commandId, c.key, c.to, c.equipment) { message = it }
                }
            }
        }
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
                    CmdState.UNCONFIRMED -> "Sent, but the inverter did not show it. Review it before changing this setting again." to C.warn
                    CmdState.REJECTED -> "Rejected" to C.danger
                    CmdState.BLOCKED -> "Not sent" to C.danger
                    CmdState.NOT_SENT -> "Not sent" to C.dim
                    CmdState.PREPARED -> "Being prepared" to C.warn
                    CmdState.REQUESTED -> "Sending" to C.warn
                    CmdState.REVIEWED -> "Reviewed by the owner (not counted as confirmed)" to C.dim
                }
                Text(txt + " · " + c.source.name.lowercase() + (if (c.note.isNotBlank() && c.state in listOf(CmdState.BLOCKED, CmdState.REJECTED, CmdState.NOT_SENT, CmdState.REVIEWED)) " · ${c.note}" else ""), color = col, fontSize = T.cap)
                if (c.state == CmdState.UNCONFIRMED) ReviewButton("local-${c.id}", c.id, c.opId, c.key, c.to, null) { message = it; reload++ }
            }
        }
    }
}


/**
 * Reads the setting fresh from the inverter and records what it shows. It sends nothing to the inverter and never marks the change
 * as confirmed. Only the controller phone (or a standalone phone) can do it.
 */
@Composable
private fun ReviewButton(tag: String, localId: Long?, commandId: String?, key: String, requested: String, aimedAt: String?, done: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    var busy by remember(tag) { mutableStateOf(false) }
    TextButton(enabled = !busy && !pk.nisar.solarmaster.ui.Demo.on, onClick = {
        busy = true
        scope.launch {
            val result = runCatching { Commands.review(localId, commandId, key, requested, pk.nisar.solarmaster.data.Store.loadGeneration(), aimedAt) }
            done(result.getOrElse { it.message ?: "The review could not be recorded." })
            busy = false
        }
    }) { Text("Check the inverter now and record what it shows") }
}
