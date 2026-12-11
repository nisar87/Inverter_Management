package pk.nisar.solarmaster.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import pk.nisar.solarmaster.data.BatteryCareRepository
import pk.nisar.solarmaster.data.BatteryRepository
import pk.nisar.solarmaster.data.DeviceLinkRepository
import pk.nisar.solarmaster.data.Store

@Composable
internal fun BatteryCareReviewCard() {
    if(Demo.on)return
    val battery by BatteryRepository.state.collectAsState()
    val link by DeviceLinkRepository.state.collectAsState()
    val settings by Store.version.collectAsState()
    var expanded by remember{mutableStateOf(false)}
    var now by remember{mutableLongStateOf(System.currentTimeMillis())}
    LaunchedEffect(Unit){while(true){now=System.currentTimeMillis();kotlinx.coroutines.delay(30_000)}}
    val s=battery.careReview
    val evidence=remember(s,now,link,settings){s?.takeIf{BatteryCareRepository.current(it,System.currentTimeMillis())}?.evidence}
    Section("Battery care insights")
    GCard(Modifier.fillMaxWidth().padding(bottom=10.dp)) {
        if(evidence==null || evidence.coveredMinutes==0) {
            Text("Awaiting usable battery history",color=C.dim,fontWeight=FontWeight.Medium)
            Text("Requires completed days from the current flooded battery profile and an available master analysis.",color=C.dim,fontSize=T.cap)
        } else {
            val headline=when {
                evidence.recurringLowVoltage -> "Review repeated low-voltage events"
                (evidence.aboveEnteredChargeLimitMinutes ?: 0)>0 -> "Review charging-current exposure"
                (evidence.sustainedLowEvents ?: 0)>0 -> "Low-voltage event recorded"
                evidence.qualifiedDays<7 -> "More complete history needed"
                else -> "Observed battery exposure"
            }
            val attention=evidence.recurringLowVoltage || (evidence.sustainedLowEvents ?: 0)>0 ||
                (evidence.aboveEnteredChargeLimitMinutes ?: 0)>0
            Text(headline,color=if(attention)C.warn else C.text,fontSize=18.sp,fontWeight=FontWeight.SemiBold)
            Text("${evidence.from} to ${evidence.through} · ${evidence.coveragePct.f1()}% measured interval coverage",
                color=C.dim,fontSize=T.cap)
            RowItem("Observed discharged charge",evidence.observedDischargeAh?.let{"${it.f1()} Ah"} ?: "Unknown")
            RowItem("Nominal discharge equivalents",evidence.nominalDischargeEquivalent?.let{it.f1()} ?: "Unknown",
                "Observed Ah ÷ rated bank Ah; not battery life used")
            RowItem("Sustained low voltage under load",evidence.sustainedLowEvents?.let{"$it events"} ?: "Unknown",
                evidence.warningV?.let{"Below configured ${it.f1()} V warning for at least 5 consecutive minutes; counted within each date"})
            if(attention)Text("Record an inspection or arrange a qualified equipment review. Do not change protection thresholds based on this report.",
                color=C.warn,fontSize=T.cap)
            TextButton(onClick={expanded=!expanded}){Text(if(expanded)"Hide care details" else "Care details")}
            if(expanded) {
                RowItem("Qualified days","${evidence.qualifiedDays} / ${evidence.days.size}","95% coverage and no gap over 10 minutes")
                RowItem("Observed charge",evidence.observedChargeAh?.let{"${it.f1()} Ah"} ?: "Unknown")
                RowItem("Lowest observed bank voltage",evidence.observedMinV?.let{"${it.f1()} V"} ?: "Unknown")
                RowItem("Observed low-voltage intervals",evidence.lowLoadedMinutes?.let{"$it min"} ?: "Unknown")
                RowItem("Qualified days with sustained events",evidence.qualifiedLowDays?.toString() ?: "Unknown")
                RowItem("Above entered current limit",evidence.aboveEnteredChargeLimitMinutes?.let{"$it min"} ?: "No confirmed limit",
                    evidence.enteredChargeLimitA?.let{"Owner-entered ${it.f1()} A; check manufacturer specifications"})
                Text("Measured intervals only. Missing minutes are not filled. Legacy history is not yet installation-bound. This report cannot measure electrolyte, usable capacity, internal temperature or remaining battery life.",
                    color=C.dim,fontSize=T.cap)
            }
        }
    }
}
