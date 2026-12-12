package pk.nisar.solarmaster.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.DeviceLinkRepository
import pk.nisar.solarmaster.data.ServerInsightsRepository
import java.time.LocalDate

/** Settings > Server. Read-only facts, plus the meter reading entry. No equipment or breaker control here. */
@Composable
internal fun ServerSettingsSection() {
    val link by DeviceLinkRepository.state.collectAsState()
    val backup by ServerInsightsRepository.backup.collectAsState()
    val meter by ServerInsightsRepository.meter.collectAsState()
    val playbook by ServerInsightsRepository.playbook.collectAsState()
    var busy by remember { mutableStateOf(false) }
    var askReading by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    fun reload() { scope.launch { busy = true; withContext(Dispatchers.IO) { runCatching { ServerInsightsRepository.refresh(withPlaybook = true) } }; busy = false } }
    LaunchedEffect(Unit) { reload() }

    if (askReading) MeterReadingDialog(onDismiss = { askReading = false }) { notice = it; askReading = false }

    val state = currentServerState(link)
    Section("Server")
    GCard(Modifier.fillMaxWidth()) {
        if (!link.linked) {
            RowItem("Server", "Not linked", "No server is set up on this phone.")
        } else {
            val nowMono = android.os.SystemClock.elapsedRealtime()
            RowItem("Connection", when (state) { ServerState.CONNECTED -> "Connected"; ServerState.STALE -> "Data is old"; ServerState.UNREACHABLE -> "Not reachable" },
                "Last seen: " + ServerWords.lastSeen(link.lastOkMono, nowMono))
        }
        RowItem("Backup", ServerWords.backup(backup))
        when (val m = meter) {
            is Fetch.Got<MeterInfo> -> {
                val v = m.value
                RowItem("Meter ${v.meterId.ifEmpty { "B" }}", ServerWords.level(v.level), "Used: ${ServerWords.units(v.used)}. Left: ${ServerWords.units(v.remaining)}." +
                    (v.daysLeft?.let { " $it days left in this period." } ?: ""))
            }
            null -> RowItem("Meter B", "Checking...")
            else -> RowItem("Meter B", ServerWords.unavailable(m))
        }
        val pb = playbook
        RowItem("AI need", if (pb is Fetch.Got<PlaybookInfo>) ServerWords.aiNeed(pb.value.aiNeed) else if (pb == null) "Checking..." else ServerWords.unavailable(pb),
            "How much this app still needs the paid AI. Lower is better.")
        if (busy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp))
        RowItem("Refresh", "Check now") { reload() }
        RowItem("Meter reading", "Add", "Write today's meter number. It is only a record. It changes no settings.") { notice = null; askReading = true }
        notice?.let { Text(it, color = C.dim, fontSize = T.cap, modifier = Modifier.padding(top = 4.dp)) }
    }
}

@Composable
private fun MeterReadingDialog(onDismiss: () -> Unit, onDone: (String) -> Unit) {
    var date by remember { mutableStateOf(LocalDate.now().toString()) }
    var reading by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    AlertDialog(onDismissRequest = { if (!busy) onDismiss() }, title = { Text("Meter reading") },
        text = {
            Column {
                OutlinedTextField(value = date, onValueChange = { date = it; error = null }, label = { Text("Date (YYYY-MM-DD)") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(value = reading, onValueChange = { reading = it; error = null }, label = { Text("Meter number") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.fillMaxWidth())
                error?.let { Text(it, color = C.danger, fontSize = T.cap, modifier = Modifier.padding(top = 8.dp)) }
                if (busy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
            }
        },
        confirmButton = {
            TextButton(enabled = !busy, onClick = {
                when (val c = MeterReadingInput.check(date, reading, LocalDate.now())) {
                    is ReadingCheck.Bad -> error = c.message
                    is ReadingCheck.Ok -> scope.launch {
                        busy = true
                        val r = withContext(Dispatchers.IO) { runCatching { ServerInsightsRepository.sendReading(c.date, c.reading) }.getOrElse { ReadingOutcome.Failed("Something went wrong.") } }
                        busy = false
                        if (r is ReadingOutcome.Saved || r is ReadingOutcome.NotSetUp) onDone(r.text()) else error = r.text()
                    }
                }
            }) { Text("Save") }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = onDismiss) { Text("Cancel") } })
}
