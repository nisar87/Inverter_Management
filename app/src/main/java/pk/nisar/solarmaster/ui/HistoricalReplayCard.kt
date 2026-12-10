package pk.nisar.solarmaster.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.ui.quality.EvidenceDisclosure
import pk.nisar.solarmaster.data.DeviceLinkRepository
import pk.nisar.solarmaster.data.HistoricalReplayRepository
import pk.nisar.solarmaster.data.ProductAnalysis
import pk.nisar.solarmaster.data.Store
import java.time.Instant
import java.time.format.DateTimeFormatter

/** Advisory exercise, deliberately separate from Activity's actual and simulation history. */
@Composable
internal fun HistoricalReplayCard() {
    if (Demo.on) return
    val link by DeviceLinkRepository.state.collectAsState()
    val version by Store.version.collectAsState()
    var run by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(false) }
    var report by remember { mutableStateOf<HistoricalReplayReport?>(null) }
    var plans by remember { mutableStateOf<PlanReplayReport?>(null) }
    var expanded by remember { mutableStateOf(false) }
    val allowed = remember(link, version, run) { ProductAnalysis.allowed() }
    LaunchedEffect(run, allowed) {
        report = null
        if (run == 0 || !allowed) { loading = false; return@LaunchedEffect }
        loading = true
        report = withContext(Dispatchers.IO) { HistoricalReplayRepository.analyze() }
        plans = withContext(Dispatchers.IO) { runCatching { pk.nisar.solarmaster.data.PlanReplayRepository.analyze() }.getOrNull() }
        loading = false
    }
    Section("Automation replay")
    GCard(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
        plans?.takeIf { it.evaluated > 0 }?.let { r ->
            Text("Night plans on saved data: ${r.evaluated} nights", color = C.text, fontWeight = FontWeight.SemiBold)
            Text("Planned: " + r.byStrategy.entries.joinToString(", ") { (k, v) -> "$v " + when (k) { Strategy.GRID_ON -> "grid on"
                Strategy.SOLAR_BATTERY_THROUGH_NIGHT -> "battery all night"; Strategy.SOLAR_BATTERY_THEN_GRID -> "battery then grid"; null -> "no plan" } } +
                ". Demand inside the planned band on ${r.demandCovered} of ${r.demandChecked} nights. Battery nights below the protected level: ${r.unsafeNights}." +
                (if (r.cautiousNights > 0) " ${r.cautiousNights} grid nights could have used the battery." else "") +
                " Nothing was carried out; this checks the planner against what was measured.", color = C.dim, fontSize = T.cap,
                modifier = Modifier.padding(bottom = 8.dp))
        }
        Text("Evaluate the switching policy on saved data", color = C.text, fontWeight = FontWeight.SemiBold)
        Text("Read-only analysis of up to 30 completed historical dates. Nothing is sent to the breaker.", color = C.dim, fontSize = T.cap)
        OutlinedButton(onClick = { run++; expanded = false }, enabled = allowed && !loading) {
            Text(if (run == 0) "Run historical replay" else "Refresh replay")
        }
        if (!allowed) {
            Text("Awaiting master analysis. No independent replay on a secondary or offline linked phone.", color = C.dim, fontSize = T.cap)
            return@GCard
        }
        if (loading) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        val r = report
        if (r == null) {
            if (run > 0 && !loading) Text("No usable saved history or analysis unavailable.", color = C.dim, fontSize = T.cap)
            return@GCard
        }
        HistoricalReplayEvidence(r,expanded){expanded=!expanded}
    }
}

/** Render only the already-produced advisory replay; the host retains its
 * original authority check, refresh and lifecycle. */
@Composable
internal fun HistoricalReplayEvidence(r:HistoricalReplayReport,expanded:Boolean,onToggle:()->Unit) {
    Text("${r.from} – ${r.through}", color = C.dim, fontSize = T.cap)
    RowItem("Recorded inverter coverage", "${r.coveragePct.f1()}%",
        "${r.pairedMinutes} / ${r.expectedMinutes} paired PV and load minutes")
    if (r.observedChecks == 0) {
        Text("Not enough measured data to exercise the policy.", color = C.warn, fontSize = T.cap)
        return
    }
    RowItem("Stable-solar candidate checks", r.stableSolarChecks.toString())
    RowItem("Sustained-deficit checks", r.sustainedDeficitChecks.toString())
    RowItem("Evidence-only policy holds", r.evidenceHolds.toString(),
        "Historical breaker, pump, reserve and meter allowance are not established.")
    EvidenceDisclosure(expanded,"Explore hypothetical exercise","Hide hypothetical exercise",onToggle)
    if (expanded) {
        HorizontalDivider(Modifier.padding(vertical = 6.dp))
        Text("Hypothetical requests — not actual switching", color = C.warn, fontWeight = FontWeight.SemiBold)
        Text("Assumptions: each uninterrupted segment starts grid ON; healthy breaker, known clear pump, fixed ${r.assumedReservePct.f0()}% reserve, ${r.requiredReservePct.f0()}% policy reserve requirement, and sufficient meter allowance. Historical fault, manual intent, dynamic reserve and forecast inputs are not reconstructed.", color = C.dim, fontSize = T.cap)
        RowItem("Simulated OFF requests", r.scenarioOff.toString())
        RowItem("Simulated ON requests", r.scenarioOn.toString())
        RowItem("Independent observed segments", r.scenarioSegments.toString())
        RowItem("Measured battery discharge minutes", r.dischargeMinutes.toString())
        RowItem("Largest missing run", "${r.largestMissingRun} min")
        RowItem("Two-minute checks with evidence", "${r.observedChecks} / ${r.expectedChecks}")
        val formatter=remember { DateTimeFormatter.ofPattern("d MMM HH:mm") }
        r.recentScenarioRequests.asReversed().forEach { event ->
            val at = Instant.ofEpochSecond(event.minute * 60L).atZone(MeterAccounting.zone)
                .format(formatter)
            HorizontalDivider(Modifier.padding(vertical = 4.dp))
            RowItem("${if (event.action == Action.REQUEST_OFF) "Would request OFF" else "Would request ON"} · $at",
                "${event.solarW.f0()} W solar", "${event.loadW.f0()} W inverter load · ${Reasons.explain(event.reason)}")
        }
        Text("Requests reuse the recorded measurements, not a model of how the house would respond after switching. No estimated savings, actual ON/OFF durations, or commissioning conclusions. Legacy records are not yet tied to a verified installation identity.", color = C.dim, fontSize = T.cap)
    }
}
