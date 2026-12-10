package pk.nisar.solarmaster.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import pk.nisar.solarmaster.data.IntelligenceOverview
import pk.nisar.solarmaster.data.DeviceLinkRepository

/**
 * LAI-14: the optional intelligence views — household patterns, planned nights and what happened, AI consultations, knowledge
 * development, battery banks and their measured trend, forecast accuracy, backup status. Each section starts collapsed to one line.
 * Only measurements and counts; nothing here is a score.
 */
@Composable
fun LearningScreen() {
    var o by remember { mutableStateOf<IntelligenceOverview.Overview?>(null) }
    val link by DeviceLinkRepository.state.collectAsState()
    LaunchedEffect(Unit) { while (true) { o = withContext(Dispatchers.IO) { runCatching { IntelligenceOverview.load() }.getOrNull() }; delay(60_000) } }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 8.dp)) {
        val campaign=link.ai?.intensive
        if(campaign!=null) {
            val fresh=DeviceLinkRepository.currentAiStatus()?.intensive
            if(fresh==null) Fold("Intensive learning", "Campaign status is not current.") {}
            else CampaignCard(fresh)
        }
        val v = o ?: run { Text("Loading what the app has learned…", color = C.dim, fontSize = 13.sp); return@Column }
        Fold("Household pattern", v.nightBand?.let { (l, t, h) -> "Nights use ${"%.1f".format(l)}–${"%.1f".format(h)} kWh (typically ${"%.1f".format(t)}), from ${v.nights} complete nights." }
            ?: "Not enough complete nights yet.") {
            Line("Situation tonight: " + when (v.familiarity) { "FAMILIAR" -> "familiar"; "PARTIAL" -> "partly familiar"; "UNFAMILIAR" -> "new"; else -> "not assessed yet" } +
                (if (v.correction > 1.0) "; planned demand raised ${"%.0f".format((v.correction - 1) * 100)} % from what similar nights showed." else "."))
        }
        Fold("Planned nights and what happened", "${v.decisions.size} recent nights. Plans are simulated: nothing was switched.") {
            v.decisions.forEach { d -> Line("${d.date}: ${d.strategy?.lowercase()?.replace('_', ' ') ?: "no plan"} — " +
                when (d.demandWithinBand) { true -> "demand inside the plan"; false -> "demand above the plan"; null -> "not checked" } +
                (if (d.reserveChecked) "; battery prediction checked" else "")) }
        }
        Fold("AI consultations", if (v.consultations.isEmpty()) "None yet (AI is optional and off by default)." else "${v.consultations.size} recent consultations.") {
            v.consultations.forEach { c -> Line("${c.date} · ${c.trigger.lowercase().replace('_', ' ')} · ${c.validation.lowercase().replace('_', ' ')}" +
                (c.model?.let { " · $it" } ?: "") + (c.costMicroUsd?.let { " · US$ ${"%.4f".format(it / 1_000_000.0)}" } ?: "") +
                (if (c.reason.isNotEmpty()) "\n${c.reason}" else "")) }
        }
        Fold("Knowledge development", if (v.knowledge.isEmpty()) "No planning knowledge beyond the built-in rules yet." else "${v.knowledge.size} revisions.") {
            v.knowledge.forEach { k -> Line("${k.kind.title}, revision ${k.revision} (${k.origin.lowercase()}): ${k.status.lowercase().replace('_', ' ')}" +
                (if (k.values.isNotEmpty()) " · ${k.values}" else "") +
                " · ${k.support} nights supported, ${k.contradict} contradicted" + (k.note?.let { "\n$it" } ?: "")) }
        }
        Fold("Battery banks", v.trend?.let { t -> when (t.trend.name) {
                "DECLINING" -> "Backup at ${t.band} W is lower than at the start: ${"%.0f".format(t.recentAh ?: 0.0)} Ah now vs ${"%.0f".format(t.baselineAh ?: 0.0)} Ah (${t.recentNights} nights each)."
                "STEADY" -> "Backup at ${t.band} W is steady (${t.baselineNights} + ${t.recentNights} nights compared)."
                else -> "Not enough comparable nights yet to see a trend." } } ?: "No measured nights yet.") {
            v.banks.forEach { b -> Line("${b.chemistry}${b.nominalKwh?.let { ", ${"%.2f".format(it)} kWh nominal" } ?: ""} · from ${b.since}" +
                (b.retired?.let { " to $it (history kept)" } ?: " · in use") + (b.share?.let { " · planning uses $it of its energy" } ?: "") +
                (b.ledger?.let { "\n$it" } ?: "")) }
        }
        Fold("Forecast accuracy", v.forecast ?: "Not enough finished days to score forecasts yet.") {}
        Fold("Backup and recovery", when { !v.backup.configured -> "Not set up (optional)."; v.backup.problem != null -> v.backup.problem!!
            v.backup.lastVerifiedAt != null -> "Last verified backup on ${java.time.Instant.ofEpochMilli(v.backup.lastVerifiedAt!!).atZone(pk.nisar.solarmaster.core.MeterAccounting.zone).toLocalDate()}."
            else -> "Set up; no verified backup yet." }) {}
    }
}

@Composable private fun Line(text: String) = Text(text, color = C.dim, fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp))

@Composable private fun Fold(title: String, summary: String, details: @Composable ColumnScope.() -> Unit) {
    var open by remember { mutableStateOf(false) }
    GCard(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
        Text(title, color = C.text, fontSize = T.body, fontWeight = FontWeight.SemiBold)
        Text(summary, color = C.dim, fontSize = 13.sp, modifier = Modifier.padding(top = 2.dp))
        TextButton(onClick = { open = !open }, contentPadding = PaddingValues(0.dp)) { Text(if (open) "Less" else "More") }
        if (open) Column(content = details)
    }
}


/** Read-only status from the shared server; elapsed days are not a learning-quality score. */
@Composable private fun CampaignCard(c:pk.nisar.solarmaster.core.IntensiveStatus) {
    fun money(v:Long)="US$ "+String.format(java.util.Locale.US,"%.2f",v/1_000_000.0)
    val phase=when(c.phase){
        "household_discovery"->"Household discovery"
        "battery_and_charging"->"Battery and charging"
        "energy_and_finance"->"Energy and finance"
        "advanced_decisions"->"Advanced decisions"
        "knowledge_consolidation"->"Knowledge consolidation"
        else->"Awaiting observations"
    }
    val summary=when(c.state){
        "active"->"Day "+c.day+" of 25 · "+phase
        "awaiting_observation"->"Authorized; waiting for qualified measurements."
        "complete"->if(c.normalAllowed)"Completed · normal OpenAI mode" else "Completed · local intelligence"
        "finishing"->"Finishing outstanding requests."
        "reconciliation_required"->"Paid learning blocked pending reconciliation."
        "suspended"->"Paid learning paused."
        else->"Not authorized."
    }
    Fold("Intensive learning",summary) {
        if(c.state=="active") {
            LinearProgressIndicator(progress={c.day.coerceIn(0,25)/25f},modifier=Modifier.fillMaxWidth().padding(vertical=8.dp))
            Line("Elapsed campaign day; not a measure of learning quality.")
        }
        Line("Provider: "+when(c.provider){"anthropic"->"Claude";"openai"->"OpenAI";else->"Local intelligence"})
        c.model?.let{Line("Model: "+it)}
        if(c.possibleSlots>0)Line(c.observedSlots.toString()+" of "+c.possibleSlots+" observation windows contain qualified readings.")
        Line("Recorded responses: "+c.usableResponses+" usable for review, "+c.heldResponses+" held.")
        if(c.allowanceMicroUsd>0){
            Line("Accounted cost: "+money(c.consumedMicroUsd)+" · outstanding/reserved: "+money(c.reservedMicroUsd))
            Line("Remaining safe allowance: "+money(c.remainingMicroUsd)+" of "+money(c.allowanceMicroUsd)+". This is not the provider's credit balance.")
        }
        c.completionReason?.let{Line("Completion reason: "+it.replace('_',' '))}
    }
}
