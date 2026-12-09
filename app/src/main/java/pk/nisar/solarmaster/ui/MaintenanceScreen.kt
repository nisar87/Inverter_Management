package pk.nisar.solarmaster.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.db.MaintenanceRepository
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

private val dateFormat = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH)
private fun dueLabel(due: LocalDate, today: LocalDate): String = when {
    due.isBefore(today) -> "Overdue · ${due.format(dateFormat)}"
    due == today -> "Due today"
    due == today.plusDays(1) -> "Due tomorrow"
    else -> "Due ${due.format(dateFormat)}"
}

@Composable
fun MaintenanceScreen() {
    var showBook by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    if(showBook) {
        EquipmentBookScreen { showBook=false }
        return
    }
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val snapshot by MaintenanceRepository.state.collectAsState()
    var today by remember { mutableStateOf(MeterAccounting.date(System.currentTimeMillis())) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var record by remember { mutableStateOf<MaintenancePlan?>(null) }
    var interval by remember { mutableStateOf<MaintenancePlan?>(null) }
    var firstDate by remember { mutableStateOf(false) }
    var showHistory by remember { mutableStateOf(false) }
    fun save(block: () -> Unit) {
        if (busy || Demo.on) return
        busy = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) { block(); MaintenanceRepository.notifyDue(ctx) }
                error = null
            } catch (e: Exception) { error = e.message ?: "Could not save maintenance record." }
            finally { busy = false }
        }
    }
    LaunchedEffect(Unit) {
        if (!Demo.on) withContext(Dispatchers.IO) { MaintenanceRepository.refresh() }
        while (true) { today = MeterAccounting.date(System.currentTimeMillis()); delay(60_000) }
    }
    Screen("Maintenance", "Care for your solar installation") {
        OutlinedButton(onClick={showBook=true},enabled=!Demo.on && !busy,modifier=Modifier.fillMaxWidth().padding(bottom=8.dp)){
            Text("Equipment service book")
        }
        if (Demo.on) Text("Demo · maintenance changes disabled", color = C.warn, fontSize = T.cap)
        error?.let { Text(it, color = C.warn, fontSize = T.cap) }
        snapshot.error?.let { Text(it, color = C.warn, fontSize = T.cap) }
        if (busy || (!snapshot.loaded && snapshot.error == null && !Demo.on))
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp))
        if (snapshot.loaded) {
            val due = snapshot.plans.count { !it.due.isAfter(today) }
            GCard(Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
                Text(if (due == 0) "No inspections due" else "$due inspections need attention",
                    color = if (due == 0) C.batt else C.warn, fontWeight = FontWeight.SemiBold, fontSize = 22.sp)
                Text("Only your confirmed inspection changes the completion history. Unresolved issues stay due.", color = C.dim, fontSize = T.cap)
                if (snapshot.plans.any { it.lastChecked == null }) {
                    OutlinedButton(onClick = { firstDate = true }, enabled = !busy && !Demo.on) { Text("Set initial inspection date") }
                }
            }
            snapshot.plans.forEach { p ->
                GCard(Modifier.fillMaxWidth().padding(bottom = 10.dp)) {
                    Text(p.task.title, color = C.text, fontWeight = FontWeight.SemiBold, fontSize = 18.sp)
                    Text(dueLabel(p.due, today), color = if (p.due.isAfter(today)) C.batt else C.warn, fontWeight = FontWeight.Medium)
                    Text(p.reason, color = C.dim, fontSize = T.cap)
                    Text(p.task.instructions, color = C.text, fontSize = T.cap, modifier = Modifier.padding(vertical = 6.dp))
                    RowItem("Last inspection", p.lastChecked?.format(dateFormat) ?: "Not recorded", p.outcome?.title)
                    RowItem("Maximum interval", "${p.interval} days", "Inspection defaults; follow the equipment manual if more frequent.",
                        onClick = if (busy || Demo.on) null else { { interval = p } })
                    Button(onClick = { record = p }, enabled = !busy && !Demo.on, modifier = Modifier.fillMaxWidth()) { Text("Record inspection") }
                }
            }
            MaintenanceOutcomeCard()
            BatteryCareReviewCard()
            Section("Battery charging exposure")
            GCard(Modifier.fillMaxWidth()) {
                val trend = snapshot.trend
                if (trend == null) Text("Not enough validated current samples for an adaptive charging comparison.", color = C.dim, fontSize = T.cap)
                else {
                    RowItem("Recent 3 days", "${trend.recentAhPerDay.f1()} Ah/day")
                    RowItem("Earlier reference", "${trend.earlierAhPerDay.f1()} Ah/day")
                }
                Text("Charging exposure can bring an inspection forward. It cannot measure electrolyte level, predict a safe refill volume, or replace the manufacturer's instructions.", color = C.dim, fontSize = T.cap)
            }
            Section("Weather-aware equipment care")
            GCard(Modifier.fillMaxWidth()) {
                val care = snapshot.care
                RowItem("Historical dry spell",care.dry?.let { "${it.days} days" } ?: "Not established",
                    care.dry?.let { "Archive through ${it.through}; more recent rain may not be included" })
                RowItem("Inverter temperature comparison",care.cooling?.let { "+${it.riseC.f1()}°C" } ?: "Not established",
                    care.cooling?.let { "${it.recentDays} recent days vs ${it.referenceDays} reference days through ${it.through}" })
                RowItem("Warm weather + charging",care.hotChargingThrough?.let { "Through $it" } ?: "Not established")
                RowItem("Less wet / windy forecast",care.inspectionWeather?.toString() ?: "No suitable date identified")
                Text("These are inspection cues, not measurements of dirt, electrolyte level or a cooling fault. A weather suggestion is for visual checks from a safe location, not clearance to work on a roof or energized equipment.",color=C.dim,fontSize=T.cap)
            }
            Section("Maintenance history")
            OutlinedButton(onClick = { showHistory = !showHistory }) { Text(if (showHistory) "Hide records" else "Show records (${snapshot.history.size})") }
            if (showHistory) {
                if (snapshot.history.isEmpty()) Text("No completed or inspected tasks recorded.", color = C.dim, fontSize = T.cap)
                snapshot.history.forEach { row ->
                    val task = runCatching { MaintenanceTask.valueOf(row.task) }.getOrNull()
                    val outcome = runCatching { MaintenanceOutcome.valueOf(row.outcome) }.getOrNull()
                    GCard(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
                        Text(task?.title ?: row.task, color = C.text, fontWeight = FontWeight.SemiBold)
                        Text("${row.lastChecked} · ${outcome?.title ?: row.outcome}", color = C.dim, fontSize = T.cap)
                        if (row.note.isNotBlank()) Text(row.note, color = C.text, fontSize = T.cap)
                        Text("Next due: ${row.dueDate}", color = C.dim, fontSize = T.cap)
                    }
                }
            }
        }
    }
    record?.let { p ->
        var selected by remember(p) { mutableStateOf<MaintenanceOutcome?>(null) }
        var note by remember(p) { mutableStateOf("") }
        AlertDialog(onDismissRequest = { record = null }, title = { Text(p.task.title) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Record only what you actually inspected or serviced today.")
                    MaintenanceOutcome.values().forEach { option ->
                        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                            RadioButton(selected = selected == option, onClick = { selected = option })
                            Text(option.title)
                        }
                    }
                    OutlinedTextField(value = note, onValueChange = { note = it.take(500) }, label = { Text("Optional observations") }, maxLines = 4)
                }
            },
            confirmButton = { TextButton(enabled = selected != null, onClick = {
                val outcome = selected ?: return@TextButton
                record = null
                save { MaintenanceRepository.complete(p.task, outcome, note) }
            }) { Text("Save record") } },
            dismissButton = { TextButton(onClick = { record = null }) { Text("Cancel") } })
    }
    interval?.let { p ->
        var value by remember(p) { mutableStateOf(p.interval.toString()) }
        val days = value.toIntOrNull()?.takeIf { it in 1..p.task.maxDays }
        AlertDialog(onDismissRequest = { interval = null }, title = { Text("Inspection interval") },
            text = {
                Column {
                    Text("Choose 1–${p.task.maxDays} days. Changing the interval does not postpone an already due inspection.")
                    OutlinedTextField(value = value, onValueChange = { value = it }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true)
                }
            },
            confirmButton = { TextButton(enabled = days != null, onClick = { interval = null; days?.let { save { MaintenanceRepository.setInterval(p.task, it) } } }) { Text("Save") } },
            dismissButton = { TextButton(onClick = { interval = null }) { Text("Cancel") } })
    }
    if (firstDate) {
        var value by remember { mutableStateOf(snapshot.plans.firstOrNull { it.lastChecked == null }?.due?.toString() ?: today.plusDays(1).toString()) }
        val date = runCatching { LocalDate.parse(value.trim()) }.getOrNull()
        AlertDialog(onDismissRequest = { firstDate = false }, title = { Text("Initial maintenance date") },
            text = {
                Column {
                    Text("Applies only to tasks that have never been inspected. Existing inspection records stay unchanged.")
                    OutlinedTextField(value = value, onValueChange = { value = it }, label = { Text("YYYY-MM-DD") }, singleLine = true)
                }
            },
            confirmButton = { TextButton(enabled = date != null, onClick = { firstDate = false; date?.let { save { MaintenanceRepository.initialDue(it) } } }) { Text("Save date") } },
            dismissButton = { TextButton(onClick = { firstDate = false }) { Text("Cancel") } })
    }
}

@Composable
fun MaintenanceSummary(onOpen: () -> Unit) {
    val snapshot by MaintenanceRepository.state.collectAsState()
    var today by remember { mutableStateOf(MeterAccounting.date(System.currentTimeMillis())) }
    LaunchedEffect(Unit) {
        if (!Demo.on && !snapshot.loaded) withContext(Dispatchers.IO) { MaintenanceRepository.refresh() }
        while (true) { today = MeterAccounting.date(System.currentTimeMillis()); delay(60_000) }
    }
    val due = snapshot.plans.count { !it.due.isAfter(today) }
    val next = snapshot.plans.minByOrNull { it.due }
    Section("Equipment care")
    GCard(Modifier.fillMaxWidth(), onClick = onOpen) {
        Text(when {
            !snapshot.loaded -> "Maintenance schedule"
            due > 0 -> "$due inspections due"
            next != null -> next.task.title
            else -> "No inspections scheduled"
        }, color = if (due > 0) C.warn else C.text, fontWeight = FontWeight.SemiBold, fontSize = 18.sp)
        Text(if (due > 0) "Review and record your inspections" else next?.let { dueLabel(it.due, today) } ?: "Open maintenance",
            color = C.dim, fontSize = T.cap)
    }
}
