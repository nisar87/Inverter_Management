package pk.nisar.solarmaster.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.ui.quality.EvidenceDisclosure
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Locale

@Composable
internal fun BatteryCycleCard(review:BatteryCycleReview?) {
    var details by remember{mutableStateOf(false)}
    GCard(Modifier.fillMaxWidth().padding(bottom=10.dp)){
        Text("Battery energy recovery",color=C.text,fontSize=T.title,fontWeight=FontWeight.SemiBold,
            modifier=Modifier.semantics { heading() })
        if(review==null){
            Text("Learning from independently verified full-charge references. No additional calibration routine is required.",color=C.dim,fontSize=T.cap)
            return@GCard
        }
        val ratio=review.typicalRatio
        if(ratio!=null){
            Text("${(ratio*100).f0()}%",color=C.batt,fontSize=25.sp,fontWeight=FontWeight.Bold)
            Text("Typical apparent DC energy recovery · ${review.cycles.size} comparable cycles",color=C.dim,fontSize=T.cap)
            val low=review.minimumRatio
            val high=review.maximumRatio
            if(low!=null && high!=null) Text("Recorded recovery range: ${(low*100).f0()}–${(high*100).f0()}%",
                color=C.text,fontSize=T.cap)
        }else if(review.inconsistentCycles>0){
            Text("Measurements need review",color=C.warn,fontWeight=FontWeight.SemiBold)
            Text("Some cycles recorded more discharge energy than charge energy. No efficiency aggregate is established.",color=C.dim,fontSize=T.cap)
        }else Text("${review.cycles.size} / 3 comparable cycles recorded",color=C.dim,fontSize=T.cap)
        Text("Observed inverter-side DC energy, not measured battery health, capacity or AC efficiency.",color=C.dim,fontSize=T.cap)
        EvidenceDisclosure(details,"Cycle evidence","Hide cycle evidence"){details=!details}
        if(details){
            RowItem("Full-charge references",review.references.toString(),"Last 14 days of matching configuration")
            RowItem("Excluded cycles",review.excluded.values.sum().toString())
            review.excluded.forEach{(reason,n)->
                Text(when(reason){
                    CycleExclusion.DURATION->"Reference interval too short or long"
                    CycleExclusion.MISSING_DATA->"Incomplete or ambiguous current/voltage history"
                    CycleExclusion.REFERENCE_CONDITIONS->"Incomparable endpoint conditions"
                    CycleExclusion.LOW_THROUGHPUT->"Insufficient energy throughput"
                }+" · $n",color=C.dim,fontSize=T.cap)
            }
            val fmt=remember { DateTimeFormatter.ofPattern("d MMM HH:mm",Locale.ENGLISH) }
            fun time(m:Long)=Instant.ofEpochSecond(m*60).atZone(MeterAccounting.zone).format(fmt)
            review.cycles.asReversed().forEach{c->
                HorizontalDivider(Modifier.padding(vertical=5.dp))
                Text("${time(c.fromMinute)} – ${time(c.toMinute)}",color=C.text,fontSize=T.cap,fontWeight=FontWeight.SemiBold)
                RowItem("DC charge / discharge","${c.chargeKwh.f2()} / ${c.dischargeKwh.f2()} kWh")
                RowItem("Current throughput","${c.chargeAh.f1()} / ${c.dischargeAh.f1()} Ah")
                RowItem("Apparent recovery",c.apparentEnergyRatio?.let{"${(it*100).f0()}%"} ?: "Inconsistent")
            }
            Text("Complete minute evidence and comparable confirmed reference endpoints are required. Temperature, actual capacity and measurement calibration are not established. Do not change charging limits or perform an extra discharge test to obtain this number. No controller input.",color=C.dim,fontSize=T.cap)
        }
    }
}
