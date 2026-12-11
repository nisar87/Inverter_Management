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
    val link by DeviceLinkRepository.state.collectAsState()
    val installation=DeviceLinkRepository.installationScope()
    var o by remember(installation) { mutableStateOf<IntelligenceOverview.Overview?>(null) }
    val financialBackup by pk.nisar.solarmaster.data.FinancialBackupRepository.status.collectAsState()
    val campaignId=link.ai?.intensive?.campaignId
    val complete=link.ai?.intensive?.state=="complete"
    var reports by remember(installation,campaignId){mutableStateOf<pk.nisar.solarmaster.core.IntensiveReports?>(null)}
    LaunchedEffect(installation,campaignId,complete){
        val id=campaignId ?:return@LaunchedEffect
        while(true){reports=withContext(Dispatchers.IO){runCatching{DeviceLinkRepository.loadIntensiveReports(id,complete)}.getOrNull()};delay(60_000)}
    }
    LaunchedEffect(installation) { while (true) { o = withContext(Dispatchers.IO) { runCatching { IntelligenceOverview.load(installation) }.getOrNull() }; delay(60_000) } }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 8.dp)) {
        val campaign=link.ai?.intensive
        if(campaign!=null) {
            val fresh=DeviceLinkRepository.currentAiStatus()?.intensive
            if(fresh==null) Fold("Intensive learning", "Campaign status is not current.") {}
            else {
                CampaignCard(fresh)
                if(fresh.campaignId!=null){
                    val backup=financialBackup.takeIf{it.installation==DeviceLinkRepository.installationScope()}
                    Fold("Encrypted financial backup",backup?.let{if(it.capturedAt>0) "Verified copy: "+java.time.Instant.ofEpochMilli(it.capturedAt).atZone(pk.nisar.solarmaster.core.MeterAccounting.zone).toLocalDate() else "No verified off-host copy yet."}?:"No verified off-host copy on this phone yet."){
                        Line("Recovery copies preserve historical spending; they never authorize spending after a restore.")
                        backup?.problem?.let{Line(it)}
                    }
                }
                reports?.takeIf{it.campaignId==fresh.campaignId}?.let{CampaignReportCards(it)}
            }
        }
        val v = o?.takeIf{it.installation==installation} ?: run { Text("Loading what the app has learned…", color = C.dim, fontSize = 13.sp); return@Column }
        if(v.profileConflicts.isNotEmpty()) Fold("Equipment history needs review","Older equipment records conflict with this installation.") {
            Line("Affected profiles: "+v.profileConflicts.joinToString(", ")+". Existing records have been preserved; no automatic reassignment or transfer was performed.")
        }
        if(v.knowledgeConflicts.isNotEmpty())Fold("Knowledge reconciliation",v.knowledgeConflicts.size.toString()+" recent recorded synchronization conflicts."){
            Line("Conflicting records are not automatically combined. Retain both recovery archives and have their original installation and revision identity reviewed before any migration.")
            v.knowledgeConflicts.forEach{c->Line(c.table.replace('_',' ')+" · "+c.key+" · "+c.reason.replace('_',' '))}
        }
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
        when(c.transitionBlockReason){
            "unreconciled_spending"->Line("OpenAI handoff withheld: recorded charges or reservations need reconciliation. Local intelligence remains available.")
            "completion_report_pending"->Line("OpenAI handoff withheld until the completion report is recorded.")
            "normal_provider_unavailable"->Line("The normal advisor is unavailable; local intelligence remains active.")
        }
    }
}


@Composable private fun CampaignReportCards(r:pk.nisar.solarmaster.core.IntensiveReports){
    fun num(v:Double)=String.format(java.util.Locale.US,"%.2f",v)
    fun money(v:Long)="US$ "+String.format(java.util.Locale.US,"%.4f",v/1_000_000.0)
    r.completion?.let{c->
        Fold("Campaign completion",c.daysCompleted.toString()+" complete days · "+c.recordedResponses+" recorded AI responses") {
            Line("Completed: "+c.reason.replace('_',' ')+". Snapshot at "+java.time.Instant.ofEpochMilli(c.asOf).atZone(pk.nisar.solarmaster.core.MeterAccounting.zone).toLocalDate()+".")
            Line("Observation coverage: "+c.coverage.paired+" of "+c.coverage.expected+" eligible minutes with load, solar and battery measurements.")
            c.coverage.loadKwh?.let{Line("Sampled inverter load: "+num(it)+" kWh across "+c.coverage.loadMinutes+" minutes.")}
            c.coverage.pvKwh?.let{Line("Sampled solar production: "+num(it)+" kWh across "+c.coverage.pvMinutes+" minutes.")}
            Line("Sample energy is not a whole-house or billing total. Missing periods are not estimated.")
            Line("Reconciled cost: "+money(c.reconciledMicroUsd)+"; estimated cost: "+money(c.estimatedMicroUsd)+"; outstanding reservations: "+money(c.outstandingMicroUsd)+".")
            Line("Remaining safe allowance: "+money(c.remainingMicroUsd)+". Provider balance is not verified by this report.")
            Line(c.attempts.toString()+" attempts; "+c.eventResponses+" measured-event responses; "+c.heldResponses+" responses held; "+c.dailyAnalyses+" AI day reviews.")
            Line("Reported usage: "+c.inputTokens+" input tokens, "+c.outputTokens+" output tokens (missing counters excluded).")
            if(c.knowledge==null)Line("Synchronized knowledge counts were unavailable when this report was recorded.")
            else{
                val k=c.knowledge
                Line("At completion: "+(k["SIMULATION_TESTED"]?:0)+" simulation-tested revisions; "+(k["OBSERVED"]?:0)+" observed; "+(k["ESTABLISHED"]?:0)+" established.")
                Line("Unvalidated ideas: "+((k["AI_SUGGESTION"]?:0)+(k["HYPOTHESIS"]?:0))+"; contradicted/rejected: "+((k["CONTRADICTED"]?:0)+(k["REJECTED"]?:0))+".")
                Line((c.adjudicated?:0).toString()+" original receipts adjudicated in synchronized knowledge at snapshot time. Later measured outcomes continue in the permanent knowledge history.")
            }
            if(c.suggestedMeasurements.isNotEmpty()){
                Line("Suggested measurements to investigate (not validated conclusions):")
                c.suggestedMeasurements.forEach{Line("• "+it)}
            }
        }
    }
    r.reviews?.takeIf{it.isNotEmpty()}?.let{days->
        Fold("Daily learning reviews",days.size.toString()+" completed day snapshots · "+days.count{it.interpretation!=null}+" with AI analysis") {
            days.asReversed().forEach{d->
                Text("Day "+d.day,color=C.text,fontSize=13.sp,fontWeight=FontWeight.SemiBold,modifier=Modifier.padding(top=12.dp))
                Line(d.coverage.paired.toString()+" / "+d.coverage.expected+" paired measurement minutes")
                d.coverage.loadKwh?.let{Line("Sampled load "+num(it)+" kWh")}
                d.coverage.pvKwh?.let{Line("Sampled solar "+num(it)+" kWh")}
                if(d.demandCompared>0)Line(d.demandAboveBand.toString()+" of "+d.demandCompared+" compared plans had demand outside the recorded band.")
                if(d.interpretation==null)Line("Local review only; no accepted AI interpretation.")
                else{
                    Line("AI interpretation (hypothesis, "+d.confidence+" confidence): "+d.interpretation)
                    d.questions.forEach{Line("Missing: "+it)}
                }
            }
        }
    }
}
