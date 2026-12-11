package pk.nisar.solarmaster.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.ReadinessRepository

/**
 * FINAL-08: setup and readiness on the home screen. One clear next action at a time; what the app is learning on its own is shown
 * as progress, not as a task. The full list explains every unavailable feature and states that switching stays in simulation.
 */
@Composable
fun ReadinessCard(v: Int, onSettings: () -> Unit, onMeters: () -> Unit, onMaintenance: () -> Unit, onForecast: () -> Unit) {
    var steps by remember { mutableStateOf<List<StepStatus>>(emptyList()) }
    LaunchedEffect(v) { while (true) { steps = withContext(Dispatchers.IO) { runCatching { ReadinessRepository.steps() }.getOrDefault(emptyList()) }; delay(60_000) } }
    ReadinessView(steps, onSettings, onMeters, onMaintenance, onForecast)
}

@Composable
fun ReadinessView(steps: List<StepStatus>, onSettings: () -> Unit, onMeters: () -> Unit, onMaintenance: () -> Unit, onForecast: () -> Unit, startOpen: Boolean = false) {
    var open by remember { mutableStateOf(startOpen) }
    if (steps.isEmpty()) return
    val next = Readiness.next(steps)
    val learning = steps.filter { it.state == StepState.LEARNING }
    if (next == null && learning.isEmpty() && !open) {
        Text("Setup complete · simulation only", color = C.dim, fontSize = T.cap,
            modifier = Modifier.padding(bottom = 8.dp).clickable(role = Role.Button) { open = true })
        return
    }
    GCard(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
        Text("Setup · " + Readiness.summary(steps), color = C.text, fontSize = T.body, fontWeight = FontWeight.SemiBold)
        next?.let { s ->
            Text("Next: ${s.step.title}", color = C.text, fontSize = T.body, modifier = Modifier.padding(top = 6.dp))
            Text(s.detail, color = C.dim, fontSize = T.cap)
            s.action?.let { a ->
                val go: (() -> Unit)? = when (s.step) {
                    Step.INVERTER, Step.BREAKER, Step.PAIRING, Step.BATTERY -> onSettings
                    Step.METERS, Step.BILLS, Step.RECONCILE -> onMeters
                    Step.MAINTENANCE -> onMaintenance
                    Step.LOCATION -> onForecast
                    else -> null
                }
                if (go != null) Button(onClick = go, modifier = Modifier.padding(top = 6.dp)) { Text(a) } else Text(a, color = C.accent, fontSize = T.cap)
            }
        }
        learning.firstOrNull()?.let { Text("Learning on its own: ${it.detail}", color = C.dim, fontSize = T.cap, modifier = Modifier.padding(top = 6.dp)) }
        TextButton(onClick = { open = !open }) { Text(if (open) "Hide the full list" else "Show the full list") }
        if (open) steps.forEach { s ->
            val mark = when (s.state) { StepState.DONE -> "Ready"; StepState.ACTION -> "Needs you"; StepState.LEARNING -> "Learning"; StepState.OPTIONAL -> "Optional"; StepState.BLOCKED -> "Waiting" }
            Column(Modifier.padding(top = 6.dp).semantics(mergeDescendants = true) { stateDescription = mark }) {
                Text("${s.step.title} — $mark", color = if (s.state == StepState.ACTION) C.warn else C.text, fontSize = T.cap, fontWeight = FontWeight.SemiBold)
                Text(s.detail, color = C.dim, fontSize = T.cap)
            }
        }
    }
}
