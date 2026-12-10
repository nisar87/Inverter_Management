package pk.nisar.solarmaster.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pk.nisar.solarmaster.data.AiRepository
import pk.nisar.solarmaster.data.DeviceLinkRepository

/** FINAL-07: optional AI reports and read-only questions. Off until the owner turns it on; budget shown; no equipment path. */
@Composable
fun AiCard() {
    if (Demo.on) return
    val link by DeviceLinkRepository.state.collectAsState()
    val st by AiRepository.state.collectAsState()
    var on by remember { mutableStateOf(AiRepository.optedIn) }
    var question by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(on, link.linked) { if (on && link.linked) withContext(Dispatchers.IO) { AiRepository.refresh() } }
    Section("AI reports (optional)")
    GCard(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
        if (!link.linked) { Text("AI works through your installation's server. Link this phone first; everything else works without AI.", color = C.dim, fontSize = T.cap); return@GCard }
        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Use AI summaries", color = C.text, fontSize = T.body, fontWeight = FontWeight.SemiBold)
                Text("Only measured numbers are sent: no location, names, bills, keys or device identifiers. Answers are advice only and can never switch anything.",
                    color = C.dim, fontSize = T.cap)
            }
            Switch(on, { v -> on = v; AiRepository.optedIn = v })
        }
        if (!on) return@GCard
        link.ai?.let { s ->
            Text("This month: US$${"%.2f".format(s.spentMicroUsd / 1e6)} of US$${"%.2f".format(s.capMicroUsd / 1e6)} used" + (if (s.suspended != null) " · paused" else ""),
                color = C.dim, fontSize = T.cap, modifier = Modifier.padding(top = 6.dp))
        }
        st.note?.let { Text(it, color = C.warn, fontSize = T.cap, modifier = Modifier.padding(top = 4.dp)) }
        OutlinedTextField(question, { question = it.take(300) }, label = { Text("Ask about your system") }, singleLine = false, maxLines = 3,
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
        Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(enabled = !busy && question.trim().length >= 3, onClick = {
                busy = true; val q = question
                scope.launch { withContext(Dispatchers.IO) { AiRepository.ask(q) }; busy = false }
            }) { Text(if (busy) "Asking…" else "Ask") }
        }
        st.last?.let { a ->
            Text(a.text, color = C.text, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp))
            Text(listOfNotNull(a.confidence?.let { "$it confidence" }, if (a.cached) "already answered, no new charge" else null).joinToString(" · "), color = C.dim, fontSize = T.cap)
        }
        link.aiError?.let { Text(it, color = C.dim, fontSize = T.cap, modifier = Modifier.padding(top = 4.dp)) }
        if (link.reports.isNotEmpty()) Text("Recent", color = C.text, fontSize = T.body, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 10.dp))
        link.reports.take(5).forEach { r ->
            Text(r.key.replace(':', ' ').replaceFirstChar { it.uppercase() }, color = C.dim, fontSize = T.cap, modifier = Modifier.padding(top = 6.dp))
            Text(r.summary, color = C.text, fontSize = 13.sp)
        }
    }
}
