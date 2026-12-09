package pk.nisar.solarmaster.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.*
import pk.nisar.solarmaster.ui.quality.EvidenceDisclosure
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics

@Composable
internal fun MaintenanceOutcomeCard(){
    if(Demo.on)return
    val link by DeviceLinkRepository.state.collectAsState()
    val version by Store.version.collectAsState()
    var now by remember{mutableLongStateOf(System.currentTimeMillis())}
    var run by remember{mutableIntStateOf(0)}
    var busy by remember{mutableStateOf(false)}
    var snapshot by remember{mutableStateOf<MaintenanceOutcomeSnapshot?>(null)}
    var expanded by remember{mutableStateOf(false)}
    LaunchedEffect(Unit){while(true){now=System.currentTimeMillis();delay(15_000)}}
    val allowed=remember(link,version,now){ProductAnalysis.allowed()}
    LaunchedEffect(run,allowed,version){
        snapshot=null
        if(run==0 || !allowed){busy=false;return@LaunchedEffect}
        busy=true
        try{snapshot=withContext(Dispatchers.IO){MaintenanceOutcomeRepository.review()};now=System.currentTimeMillis()}
        finally{busy=false}
    }
    val current=snapshot?.takeIf{MaintenanceOutcomeRepository.current(it,now)}
    Section("Maintenance outcomes")
    GCard(Modifier.fillMaxWidth().padding(bottom=8.dp)){
        Text("Before and after servicing",color=C.text,fontWeight=FontWeight.SemiBold)
        Text("Compare observations around recorded panel maintenance or inverter service. No extra inspection record is required.",color=C.dim,fontSize=T.cap)
        if(!allowed)Text("Awaiting authoritative maintenance analysis.",color=C.dim,fontSize=T.cap)
        OutlinedButton(onClick={run++;expanded=false},enabled=allowed && !busy,modifier=Modifier.fillMaxWidth()){
            Text(if(run==0)"Review service outcomes" else "Refresh comparison")
        }
        if(busy)LinearProgressIndicator(modifier=Modifier.fillMaxWidth())
        if(run>0 && !busy && current==null && allowed)
            Text("Comparison unavailable or expired. Confirm the installation location and refresh when evidence is available.",color=C.dim,fontSize=T.cap)
        MaintenanceOutcomeEvidence(current?.outcomes,expanded){expanded=!expanded}
    }
}

/** Pure rendering of the already-qualified snapshot; authority, freshness and
 * refresh state remain in the original host. No analysis or physical action. */
@Composable
internal fun MaintenanceOutcomeEvidence(outcomes:List<ServiceOutcome>?,expanded:Boolean,onToggle:()->Unit) {
    outcomes?.forEach{r->
        HorizontalDivider(Modifier.padding(vertical=8.dp))
        Text(if(r.area==ServiceArea.PANELS)"Solar panel maintenance" else "Inverter cooling",color=C.text,fontSize=T.title,fontWeight=FontWeight.SemiBold,
            modifier=Modifier.semantics { heading() })
        r.window?.let{Text("Recorded service: ${it.service}",color=C.dim,fontSize=T.cap)}
        when(r.state){
            OutcomeState.NO_SERVICE->Text("No completed service recorded.",color=C.dim,fontSize=T.cap)
            OutcomeState.WAITING->Text("Collecting seven complete days after servicing.",color=C.dim,fontSize=T.cap)
            OutcomeState.OUTSIDE_HISTORY->Text("Service predates the eligible history or installation configuration.",color=C.dim,fontSize=T.cap)
            OutcomeState.OVERLAPPING_SERVICE->Text("Other recorded service or equipment changes overlap the comparison.",color=C.dim,fontSize=T.cap)
            OutcomeState.INSUFFICIENT_EVIDENCE->Text("${r.pairs.size} / 3 comparable day pairs. Awaiting matched weather and measured operation.",color=C.dim,fontSize=T.cap)
            OutcomeState.READY->{
                val delta=r.typicalChange!!
                val prefix=if(delta>0)"+" else ""
                val unit=if(r.area==ServiceArea.PANELS)" percentage points" else "°C"
                Text(prefix+delta.f1()+unit,color=C.text,fontWeight=FontWeight.Bold,fontSize=T.title)
                Text(if(r.area==ServiceArea.PANELS)"Change in irradiation-normalized harvested yield ratio"
                    else "Change in matched-condition inverter temperature",color=C.dim,fontSize=T.cap)
                Text("${r.pairs.size} distinct day pairs · observed change, not proven service benefit",color=C.dim,fontSize=T.cap)
            }
        }
    }
    if(outcomes!=null){
        EvidenceDisclosure(expanded,"Comparison evidence","Hide comparison evidence",onToggle)
        if(expanded){
            outcomes.forEach{r->
                r.window?.let {
                    Text(if(r.area==ServiceArea.PANELS)"Panel comparison period" else "Cooling comparison period",
                        color=C.text,fontWeight=FontWeight.Medium,fontSize=T.cap)
                    RowItem("Before period", "${it.beforeFrom} – ${it.beforeThrough}")
                    RowItem("After period", "${it.afterFrom} – ${it.afterThrough}")
                }
                val beforeMedian=r.beforeMedian
                val afterMedian=r.afterMedian
                if(r.state==OutcomeState.READY && beforeMedian!=null && afterMedian!=null) {
                    val panel=r.area==ServiceArea.PANELS
                    val before=if(panel)(beforeMedian*100).f1()+"%" else beforeMedian.f1()+"°C"
                    val after=if(panel)(afterMedian*100).f1()+"%" else afterMedian.f1()+"°C"
                    RowItem("Recorded before / after medians","$before / $after",
                        "Separate medians of matched observations; not a causal service effect")
                }
                r.pairs.forEach{pair->
                    val panel=r.area==ServiceArea.PANELS
                    val before=if(panel)(pair.beforeValue*100).f1()+"%" else pair.beforeValue.f1()+"°C"
                    val after=if(panel)(pair.afterValue*100).f1()+"%" else pair.afterValue.f1()+"°C"
                    RowItem("${pair.before} / ${pair.after}","$before → $after",
                        if(panel)"Harvest / horizontal irradiation reference" else "${pair.matchedBins} operating bins · paired temperature change")
                }
            }
            Text("Service date excluded. Panel comparisons require complete measured energy and similar irradiance, outdoor temperature, output and battery throughput. Cooling compares similar operating bins. Weather archive can lag by a week. Unrecorded settings, shading, curtailment, ambient conditions and equipment identity can still affect results. This is not proof of soiling loss, a fault, savings or causation; no maintenance interval or control setting is changed.",color=C.dim,fontSize=T.cap)
        }
    }

}
