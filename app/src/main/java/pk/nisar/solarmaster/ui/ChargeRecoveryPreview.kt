package pk.nisar.solarmaster.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.ChargeRecoverySnapshot

/** Lead-owned advisory host, not a settings control or quality-owned card. */
@Composable internal fun ChargeRecoveryPreview(s:ChargeRecoverySnapshot?){
    GCard(Modifier.fillMaxWidth().padding(bottom=10.dp)){
        Text("Adaptive recovery",color=C.text,fontWeight=FontWeight.SemiBold)
        Text("Simulation only · 10–40 A hypothetical utility charging",color=C.dim,fontSize=T.cap)
        val scenario=s?.scenario
        if(scenario==null){
            Text("Waiting for qualified AC and battery evidence",color=C.dim,fontSize=13.sp)
        }else{
            val message=when(scenario.reason){
                RecoveryReason.NO_CONTINUOUS_INTERRUPTION->"No qualified long interruption"
                RecoveryReason.AC_UNAVAILABLE->"Monitoring unavailable AC input"
                RecoveryReason.VERIFY_RETURN->"Checking stable AC return"
                RecoveryReason.EVIDENCE_UNAVAILABLE->"Current reserve or battery evidence is unavailable"
                RecoveryReason.BOOST_SCENARIO->"Temporary recovery scenario"
                RecoveryReason.BASE_SCENARIO->"Normal-current scenario is sufficient for this planning window"
                RecoveryReason.SOLAR_DEFERRED->"Base-current scenario for now · reassess if solar or demand changes"
                RecoveryReason.RESERVE_RECOVERED->"Estimated recovery target reached · return to base scenario"
                RecoveryReason.WINDOW_ENDED->"Recovery window ended · review reserve"
                RecoveryReason.SCENARIO_LIMIT->"Entered current cap or observed charge needs review"
            }
            Text(message,color=C.text,fontSize=14.sp,fontWeight=FontWeight.Medium)
            if(s!!.interruptionMinutes>0)RowItem("Observed AC interruption","At least ${s.interruptionMinutes} min")
            scenario.currentA?.let{RowItem("Hypothetical utility current","$it A","Not an actual setting")}
            scenario.targetPct?.let{RowItem("Planning reserve target","${it.f0()}%")}
            scenario.solarMinutes?.let{RowItem("Useful solar reference","About $it min","Weather-based, not guaranteed charging")}
            if(scenario.reason==RecoveryReason.SOLAR_DEFERRED)Text("Temporary solar-dependent reserve target reached. The original recovery deadline remains unchanged.",color=C.dim,fontSize=T.cap)
            if(scenario.observedSolarOpportunity)Text("Sustained PV headroom and charging observed. Shorter planning window only; charging-source split is unknown.",color=C.dim,fontSize=T.cap)
            scenario.boostMinutes?.takeIf{scenario.currentA!=null && scenario.currentA>AdaptiveChargeRecovery.BASE_A}?.let{
                RowItem("Simulated boost window","Up to $it min","Reassess at each fresh observation")
            }
            if(scenario.targetMayNotBeReached)Text("The bank may not reach this reserve within the recovery window.",color=C.warn,fontSize=T.cap)
            if(scenario.fullReferenceReviewDue)Text("Full-charge reference needs review; no solar deferral is assumed.",color=C.warn,fontSize=T.cap)
            if(scenario.budgetUncertainOrLow)Text("Meter allowance is low or uncertain; electricity cost is not predicted here.",color=C.dim,fontSize=T.cap)
        }
        Text("No inverter settings are changed. Supported utility-current steps, total charging limits and battery temperature remain unverified.",
            color=C.dim,fontSize=T.cap)
    }
}
