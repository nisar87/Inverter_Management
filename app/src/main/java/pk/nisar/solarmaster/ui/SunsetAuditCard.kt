package pk.nisar.solarmaster.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.ui.quality.EvidenceDisclosure

@Composable
internal fun SunsetAuditCard(audit:SunsetPathAudit?){
    var expanded by remember{mutableStateOf(false)}
    GCard(Modifier.fillMaxWidth().padding(bottom=8.dp)){
        Text("Sunset outlook validation",color=C.text,fontWeight=FontWeight.SemiBold)
        if(audit==null){
            Text("Awaiting recorded outlooks and verified current measurements.",color=C.dim,fontSize=T.cap)
            return@GCard
        }
        val matched=audit.scores.sumOf{it.count}
        Text(if(matched==0)"Collecting measured evidence" else "$matched completed outlook comparisons",
            color=C.text,fontSize=T.body,fontWeight=FontWeight.Medium)
        Text("Checks charge and discharge current paths, not actual battery charge percentage.",color=C.dim,fontSize=T.cap)
        EvidenceDisclosure(expanded,"Validation evidence","Hide validation evidence"){expanded=!expanded}
        if(expanded){
            RowItem("Issued / elapsed","${audit.issued} / ${audit.elapsed}")
            RowItem("Elapsed but unscored",audit.unscored.toString(),"Incomplete or invalid measured current path")
            audit.scores.forEach{s->
                HorizontalDivider(Modifier.padding(vertical=5.dp))
                Text("${s.lead.title} lead · ${s.count} comparisons",color=C.text,fontWeight=FontWeight.Medium)
                RowItem("Charge / discharge MAE","${s.chargeMaeAh.f1()} / ${s.dischargeMaeAh.f1()} Ah")
                RowItem("Signed bias","${s.chargeBiasAh.f1()} / ${s.dischargeBiasAh.f1()} Ah",
                    "Charge / discharge prediction minus observation")
                RowItem("Within recorded scenario ranges","${s.chargeInside} / ${s.dischargeInside}",
                    "Charge / discharge out of ${s.count} comparisons")
            }
            Text("First new outlook per local date and lead band; complete verified live current intervals only. The path starts at its estimated-charge reference (up to two minutes before issuance). Historical sunset times may differ. This tests measured current throughput, not calibrated capacity, SOC, health, backup time or an electrical control decision. Local 14-day evidence only.",color=C.dim,fontSize=T.cap)
        }
    }
}
