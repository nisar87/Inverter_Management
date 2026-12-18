package pk.nisar.solarmaster.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pk.nisar.solarmaster.core.AiBudget
import pk.nisar.solarmaster.core.SettingSuggestion
import pk.nisar.solarmaster.data.PhoneAi
import pk.nisar.solarmaster.data.SolarApi
import pk.nisar.solarmaster.data.Store

/** The AI on this phone: key, budget, questions, what it learnt, and suggestions the owner may apply one at a time. */
@Composable
fun PhoneAiScreen() {
    Screen("Learning", "Ask the AI and see what it learnt") { PhoneAiPanel() }
}

@Composable
fun PhoneAiPanel() {
    val ver by Store.version.collectAsState()
    val scope = rememberCoroutineScope()
    val gate = rememberGate()
    var hasKey by remember(ver) { mutableStateOf(PhoneAi.hasKey) }
    var keyText by remember { mutableStateOf("") }
    var question by remember { mutableStateOf("") }
    var answer by remember { mutableStateOf<String?>(null) }
    var note by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var suggestions by remember { mutableStateOf<List<SettingSuggestion>>(emptyList()) }
    var generations by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var asked by remember { mutableStateOf(false) }
    val learning = AiBudget.learningPhase(java.time.LocalDate.now())

    Section("Claude key")
    GCard(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
        if (hasKey) {
            Text("A key is saved on this phone (encrypted).", color = C.text, fontSize = T.body, modifier = Modifier.testTag("ai_key_saved"))
            Pill("Remove key", C.warn, Modifier.padding(top = 8.dp)) { PhoneAi.key = ""; hasKey = false; note = null }
        } else {
            Text("Type your own Claude key once. It stays on this phone and goes only to Claude. Never send it to anyone.", color = C.dim, fontSize = T.cap)
            OutlinedTextField(keyText, { keyText = it.trim() }, label = { Text("Claude key") }, singleLine = true,
                visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp).testTag("ai_key_field"))
            Button(enabled = keyText.length > 20, onClick = { PhoneAi.key = keyText; keyText = ""; hasKey = PhoneAi.hasKey },
                modifier = Modifier.padding(top = 8.dp).testTag("ai_key_save")) { Text("Save key") }
        }
    }

    Section("Budget")
    GCard(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
        if (learning) {
            Text("Learning until 5 Jan 2027: ${AiBudget.usd(PhoneAi.spentTotal())} of ${AiBudget.usd(AiBudget.LEARN_TOTAL_MICRO)} used. " +
                "Today ${AiBudget.usd(PhoneAi.spentToday())} of ${AiBudget.usd(AiBudget.LEARN_DAILY_MICRO)}.", color = C.text, fontSize = T.body, modifier = Modifier.testTag("ai_budget"))
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically, modifier = Modifier.padding(top = 8.dp)) {
                Text("Learn once a day", color = C.text, fontSize = T.body, modifier = Modifier.weight(1f))
                var on by remember { mutableStateOf(PhoneAi.learningOn) }
                Switch(on, { on = it; PhoneAi.learningOn = it })
            }
        } else {
            Text("Learning is finished. The app answers from what it learnt. Questions this month: ${AiBudget.usd(PhoneAi.spentMonth())} of ${AiBudget.usd(AiBudget.ASK_MONTHLY_MICRO)}.",
                color = C.text, fontSize = T.body, modifier = Modifier.testTag("ai_budget"))
        }
        Text("Amounts are counted with high prices, so the real cost is the same or lower.", color = C.dim, fontSize = T.cap, modifier = Modifier.padding(top = 4.dp))
    }

    Section("Ask")
    GCard(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
        OutlinedTextField(question, { question = it.take(300) }, label = { Text("Ask about your system") }, maxLines = 3,
            modifier = Modifier.fillMaxWidth().testTag("ai_question"))
        Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(enabled = hasKey && !busy && question.trim().length >= 3, modifier = Modifier.testTag("ai_ask"), onClick = {
                busy = true; note = null; val q = question
                scope.launch {
                    try { answer = withContext(Dispatchers.IO) { PhoneAi.ask(q) } } catch (e: PhoneAi.AiException) { note = e.message } catch (e: Exception) { note = "Something went wrong. Try again." }
                    busy = false
                }
            }) { Text(if (busy) "Working…" else "Ask") }
        }
        note?.let { Text(it, color = C.warn, fontSize = T.cap, modifier = Modifier.padding(top = 6.dp).testTag("ai_note")) }
        answer?.let { Text(it, color = C.text, fontSize = 14.sp, modifier = Modifier.padding(top = 8.dp)) }
    }

    Section("Suggested inverter settings")
    GCard(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
        Text("The AI only suggests. Nothing changes until you tap Apply and enter your passcode. One setting at a time, and the inverter must confirm it. The breaker is never touched.",
            color = C.dim, fontSize = T.cap)
        Button(enabled = hasKey && !busy, modifier = Modifier.padding(top = 8.dp).testTag("ai_suggest"), onClick = {
            busy = true; note = null; asked = true
            scope.launch {
                try {
                    val (list, gens) = withContext(Dispatchers.IO) {
                        val s = SolarApi.settings()
                        PhoneAi.suggest(s) to s.associate { it.key to it.generation }
                    }
                    suggestions = list; generations = gens
                } catch (e: PhoneAi.AiException) { note = e.message } catch (e: Exception) { note = "Could not read the inverter settings. Try again." }
                busy = false
            }
        }) { Text("Ask for suggestions") }
        if (asked && suggestions.isEmpty() && note == null && !busy) Text("Nothing to change right now.", color = C.dim, fontSize = T.cap, modifier = Modifier.padding(top = 6.dp))
        suggestions.forEach { s ->
            Column(Modifier.padding(top = 10.dp)) {
                Text("${s.label}: ${s.from} → ${s.to}", color = C.text, fontWeight = FontWeight.SemiBold, fontSize = T.body)
                if (s.why.isNotBlank()) Text(s.why, color = C.dim, fontSize = T.cap)
                Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(enabled = !busy, modifier = Modifier.testTag("ai_apply"), onClick = {
                        gate(true) {
                            busy = true
                            scope.launch {
                                try {
                                    val r = withContext(Dispatchers.IO) {
                                        pk.nisar.solarmaster.core.Commands.execute(pk.nisar.solarmaster.core.Source.MANUAL, s.key, s.from, s.to, generations[s.key] ?: "")
                                    }
                                    pk.nisar.solarmaster.core.ChangeLog.add(pk.nisar.solarmaster.core.Change(System.currentTimeMillis(), s.key, s.label, s.from, s.to, r.confirmed))
                                    note = if (r.confirmed) "${s.label} is now ${s.to} (confirmed by the inverter)." else "${s.label}: sent, but the inverter does not show ${s.to} yet. Check again in a minute."
                                    if (r.confirmed) suggestions = suggestions.filter { it.key != s.key }
                                } catch (e: Exception) { note = "${s.label}: not changed. ${e.message ?: ""}" }
                                busy = false
                            }
                        }
                    }) { Text("Apply") }
                    OutlinedButton(onClick = { suggestions = suggestions.filter { it.key != s.key } }) { Text("Skip") }
                }
            }
        }
    }

    Section("What it learnt")
    GCard(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
        val k = remember(ver) { PhoneAi.knowledge() }
        if (k.isEmpty()) Text(if (learning) "Nothing yet. After the first daily run it will show here." else "Nothing saved.", color = C.dim, fontSize = T.cap, modifier = Modifier.testTag("ai_empty"))
        k.take(10).forEach { Text(it, color = C.text, fontSize = 13.sp, modifier = Modifier.padding(bottom = 8.dp)) }
        if (learning && hasKey) Pill("Learn now", C.accentSoft) {
            if (busy) return@Pill
            busy = true; note = null
            scope.launch {
                try { withContext(Dispatchers.IO) { Store.set("ai_learn_day", "") ; PhoneAi.learnOnce() } } catch (e: PhoneAi.AiException) { note = e.message } catch (e: Exception) { note = "Something went wrong. Try again." }
                busy = false
            }
        }
    }
}
