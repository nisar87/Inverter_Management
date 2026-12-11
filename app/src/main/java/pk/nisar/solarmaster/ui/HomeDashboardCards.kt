package pk.nisar.solarmaster.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.*
import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs

private fun watts(w:Double?)=w?.let{"${abs(it).f0()} W"}
private val homeClock=DateTimeFormatter.ofPattern("HH:mm",Locale.ENGLISH)

@Composable
internal fun HomeEnergyCard(power:HomePower,onBattery:()->Unit={}) {
    var details by remember{mutableStateOf(false)}
    val known=power.quality in setOf(HomeReadingQuality.LIVE,HomeReadingQuality.PARTIAL,HomeReadingQuality.DEMO)
    val header=when(power.quality){
        HomeReadingQuality.LIVE->"Live inverter readings"
        HomeReadingQuality.PARTIAL->"Some readings unavailable"
        HomeReadingQuality.STALE->"Inverter readings are stale"
        HomeReadingQuality.UNAVAILABLE->"Inverter not connected"
        HomeReadingQuality.DEMO->"Demo · example readings"
    }
    val stamp=power.reportedAt?.let{Instant.ofEpochMilli(it).atZone(MeterAccounting.zone).format(homeClock)}
    val tint=when(power.quality){
        HomeReadingQuality.LIVE->C.batt
        HomeReadingQuality.DEMO->C.accentSoft
        else->C.warn
    }
    GCard(Modifier.fillMaxWidth().padding(bottom=12.dp)){
        Row(verticalAlignment=Alignment.CenterVertically){
            Column(Modifier.weight(1f)){
                Text("Energy flow",color=C.text,fontSize=T.title,fontWeight=FontWeight.Bold)
                Text(header,color=tint,fontSize=T.cap,fontWeight=FontWeight.Medium)
            }
            if(stamp!=null)Text(stamp,color=C.dim,fontSize=T.cap)
        }
        Spacer(Modifier.height(12.dp))
        if(!known){
            Text(if(power.quality==HomeReadingQuality.STALE) "Waiting for a fresh inverter report. Last readings are not shown as current." else
                "Live energy will appear when the inverter reports. Meter and maintenance records remain separate.",
                color=C.dim,fontSize=T.body)
        }
        val batteryLabel=when{
            power.batteryDcW==null->"Battery DC"
            power.batteryDcW>5->"Battery charging"
            power.batteryDcW< -5->"Battery discharging"
            else->"Battery near idle"
        }
        val batteryAction=if(power.quality==HomeReadingQuality.DEMO)null else onBattery
        BoxWithConstraints(Modifier.fillMaxWidth()){
            // Two columns retain their meaning only while each node has usable text width.
            // At very large fonts switch to a static, full-width reading list, not a
            // misleading diagram with connector lines pointing at rearranged nodes.
            val listLayout=maxWidth.value / LocalDensity.current.fontScale.coerceAtLeast(1f) < 175f
            Column(verticalArrangement=Arrangement.spacedBy(if(listLayout)8.dp else 0.dp)){
                if(listLayout){
                    EnergyNode("Solar",watts(power.solarW),Ic.Sun,C.solar,Modifier.fillMaxWidth())
                    EnergyNode("Inverter grid",watts(power.inverterGridW),Ic.GridOn,C.grid,Modifier.fillMaxWidth())
                    EnergyNode(batteryLabel,watts(power.batteryDcW),Ic.Battery,C.batt,Modifier.fillMaxWidth(),onClick=batteryAction)
                    EnergyNode("Inverter output",watts(power.inverterLoadW),Ic.House,C.load,Modifier.fillMaxWidth())
                }else{
                    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min),horizontalArrangement=Arrangement.spacedBy(8.dp)){
                        EnergyNode("Solar",watts(power.solarW),Ic.Sun,C.solar,Modifier.weight(1f).fillMaxHeight())
                        EnergyNode("Inverter grid",watts(power.inverterGridW),Ic.GridOn,C.grid,Modifier.weight(1f).fillMaxHeight())
                    }
                    EnergyJunction(power)
                    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min),horizontalArrangement=Arrangement.spacedBy(8.dp)){
                        EnergyNode(batteryLabel,watts(power.batteryDcW),Ic.Battery,C.batt,Modifier.weight(1f).fillMaxHeight(),onClick=batteryAction)
                        EnergyNode("Inverter output",watts(power.inverterLoadW),Ic.House,C.load,Modifier.weight(1f).fillMaxHeight())
                    }
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        Text("Inverter grid draw ≠ whole-house grid use.",color=C.dim,fontSize=T.cap)
        TextButton(onClick={details=!details}){Text(if(details)"Hide reading details" else "Reading details")}
        if(details){
            RowItem("Reported battery level",power.reportedPct?.let{"${it.f0()}%"} ?: "Unavailable",
                "Inverter-reported, not calibrated charge")
            RowItem("Battery voltage",power.batteryV?.let{"${it.f1()} V"} ?: "Unavailable")
            RowItem("Inverter temperature",power.inverterTemperatureC?.let{"${it.f0()}°C"} ?: "Unavailable")
            Text("Inverter grid draw does not establish physical breaker position. DC battery watts are estimated from simultaneous voltage and currents. Missing measurements are not zero. Inverter temperature is not battery temperature.",color=C.dim,fontSize=T.cap)
        }
    }
}

@Composable
private fun EnergyNode(label:String,value:String?,icon:ImageVector,color:Color,modifier:Modifier,onClick:(()->Unit)?=null){
    val shape=RoundedCornerShape(18.dp)
    Column(modifier.clip(shape).background(C.glass)
        .border(1.dp,C.line,shape)
        .then(if(onClick!=null)Modifier.clickable{onClick()}else Modifier)
        .padding(horizontal=12.dp,vertical=12.dp)){
        AppIcon(icon,color,22)
        Spacer(Modifier.height(4.dp))
        if(value==null){
            Text("—",color=C.dim,fontSize=18.sp,fontWeight=FontWeight.Bold)
            Text(label,color=C.text,fontSize=T.cap)
            Text("No reading",color=C.dim,fontSize=T.cap)
        }else{
            Text(value,color=color,fontSize=18.sp,fontWeight=FontWeight.Bold)
            Text(label,color=C.dim,fontSize=T.cap)
        }
    }
}

@Composable
private fun EnergyJunction(power:HomePower){
    val active= listOf(power.solarW,power.inverterGridW,power.inverterLoadW,power.batteryDcW?.let(::abs))
        .any{it!=null && it>5}
    val animate=active && !LocalReduceMotion.current
    // No infinite animation is created for stale/missing data or reduced-motion mode.
    val phase=if(animate){
        rememberInfiniteTransition(label="home energy").animateFloat(0f,1f,
            infiniteRepeatable(tween(1800,easing=LinearEasing)),label="home flow phase")
    }else remember{mutableStateOf(0.5f)}
    Box(Modifier.fillMaxWidth().height(86.dp).semantics{
        contentDescription=when{
            animate->"Inverter energy flow. Moving paths represent available current power observations."
            active->"Inverter energy flow. Static paths represent available current power observations."
            else->"Inverter energy flow. No active power path is shown."
        }
    }){
        Canvas(Modifier.matchParentSize()){
            val center=Offset(size.width/2,size.height/2)
            val topLeft=Offset(size.width*0.25f,0f);val topRight=Offset(size.width*0.75f,0f)
            val bottomLeft=Offset(size.width*0.25f,size.height);val bottomRight=Offset(size.width*0.75f,size.height)
            fun flow(from:Offset,to:Offset,color:Color,w:Double?){
                val flowing=w!=null && w>5
                drawLine(color.copy(alpha=if(flowing)0.55f else 0.12f),from,to,3.dp.toPx(),StrokeCap.Round)
                if(flowing){
                    val f=phase.value
                    val dot=Offset(from.x+(to.x-from.x)*f,from.y+(to.y-from.y)*f)
                    drawCircle(color.copy(alpha=0.18f),7.dp.toPx(),dot)
                    drawCircle(color,3.5.dp.toPx(),dot)
                }
            }
            flow(topLeft,center,C.solar,power.solarW)
            flow(topRight,center,C.grid,power.inverterGridW)
            val b=power.batteryDcW
            if(b!=null && b<0)flow(bottomLeft,center,C.batt,-b) else flow(center,bottomLeft,C.batt,b)
            flow(center,bottomRight,C.load,power.inverterLoadW)
        }
        Box(Modifier.align(Alignment.Center).size(58.dp).clip(CircleShape).background(C.card2)
            .border(1.dp,C.accentSoft.copy(alpha=0.55f),CircleShape),contentAlignment=Alignment.Center){
            AppIcon(Ic.Bolt,C.accentSoft,26)
        }
    }
}

internal data class HomePlanningRow(val label:String,val value:String,val note:String,val color:Color)

@Composable
internal fun HomePlanningPanel(rows:List<HomePlanningRow>,onForecast:()->Unit,onBattery:()->Unit){
    GCard(Modifier.fillMaxWidth().padding(bottom=8.dp)){
        Text("Plan ahead",color=C.text,fontSize=T.title,fontWeight=FontWeight.Bold)
        rows.forEachIndexed{i,row->
            if(i>0)HorizontalDivider(Modifier.padding(vertical=7.dp),color=C.line)
            Text(row.label,color=C.dim,fontSize=T.cap)
            Text(row.value,color=row.color,fontSize=20.sp,fontWeight=FontWeight.SemiBold)
            Text(row.note,color=C.dim,fontSize=T.cap)
        }
        Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(4.dp)){
            OutlinedButton(onClick=onForecast,modifier=Modifier.fillMaxWidth()){Text("Explore forecast")}
            TextButton(onClick=onBattery,modifier=Modifier.fillMaxWidth()){Text("Battery and nighttime plan")}
        }
    }
}

/** Reads previously calculated snapshots only. Linked publication belongs to the
 * shared-architecture integration, not a second calculation on the Home screen. */
@Composable
internal fun HomeOutlookCard(now:Long,onForecast:()->Unit,onBattery:()->Unit){
    val weather by WeatherRepository.state.collectAsState()
    val battery by BatteryRepository.state.collectAsState()
    val version by Store.version.collectAsState()
    val link by DeviceLinkRepository.state.collectAsState()
    val today=MeterAccounting.date(now)
    val profile=remember(version){SystemProfile.current()}
    val site=remember(version){WeatherRepository.site()}
    val allowed=remember(version,link,now){ProductAnalysis.allowed()}
    val usable=allowed && site!=null && weather.siteKey==WeatherRepository.key(site) &&
        WeatherPolicy.usable(weather.fetchedAt,now)
    val prediction=weather.predictions.firstOrNull{it.date==today.plusDays(1)}?.takeIf{usable}
    val grid=GridForecastRepository.current(weather.gridForecast,now)?.predictions?.firstOrNull{it.date==today.plusDays(1)}?.takeIf{usable}
    val band=grid?.let{if(WeatherPolicy.fresh(weather.fetchedAt,now))it.weather ?: it.baseline else it.baseline}
    val plan=battery.nightPlan?.takeIf{
        allowed && battery.profileKey==BatteryRepository.profileKey(profile) &&
            NightPlanningRepository.isCurrent(it,profile,now)
    }
    val charge=battery.reserve?.takeIf{allowed && battery.profileKey==BatteryRepository.profileKey(profile) &&
        now/60_000L-it.minute in 0..2 && it.uncertaintyPct in 0.0..30.0}
    val assessment=plan?.assessment
    val sunset=if(plan!=null) SunsetReadinessRepository.current(battery.sunset,profile,battery.anchor,charge,now) else null
    val rows= listOf(
        HomePlanningRow("Tomorrow · solar",
            prediction?.let{(it.harvestKwh ?: it.referenceKwh)?.let{v->"${v.f1()} kWh"}} ?: "Not available",
            when{
                !allowed->"Awaiting the master's shared outlook"
                site==null->"Confirm the installation location"
                prediction==null->"Awaiting a usable forecast"
                prediction.harvestKwh==null->"Reference estimate · learning"
                !WeatherPolicy.fresh(weather.fetchedAt,now)->"Expected harvest · cached weather"
                else->"Expected harvested solar energy"
            },C.solar),
        HomePlanningRow("Tomorrow · grid",
            band?.let{"${it.typicalKwh.f1()} kWh"} ?: "Learning",
            band?.let{"${it.lowKwh.f1()}–${it.highKwh.f1()} kWh historical scenario · whole-house counter"}
                ?:if(!allowed)"Awaiting the master" else "Needs qualified breaker history",C.grid),
        HomePlanningRow("Nighttime battery plan",when{
            assessment?.outcome==BackupFeasibility.FULL_BANK_SHORTFALL->"Backup likely needed"
            charge==null->"Charge not established"
            sunset?.feasibility==SunsetFeasibility.SCENARIO_SHORTFALL->"Sunset scenario shortfall"
            sunset?.feasibility==SunsetFeasibility.WITHIN_SCENARIOS->"Within sunset scenarios"
            sunset!=null->"Sunset readiness uncertain"
            assessment?.outcome==BackupFeasibility.CURRENT_CHARGE_SHORTFALL->"Present charge may fall short"
            assessment?.outcome==BackupFeasibility.POSSIBLY_COVERED->"Present charge within scenarios"
            else->"Readiness uncertain"
        },sunset?.let{"Sunset charge scenario ${it.lowPct.f0()}–${it.highPct.f0()}% · advisory only"}
            ?:plan?.demand?.let{"Typical inverter demand ${it.typicalKwh.f1()} kWh · advisory only"}
            ?:if(!allowed)"Awaiting the master" else "Review measured charge and learned nighttime demand",C.batt)
    )
    HomePlanningPanel(rows,onForecast,onBattery)
}

@Composable
internal fun HomeMeterPanel(names:List<String>,active:Int?,remaining:List<Long?>,onMeters:()->Unit){
    GCard(Modifier.fillMaxWidth().padding(bottom=8.dp).testTag("home-meter-panel"),onClick=onMeters){
        Row(verticalAlignment=Alignment.CenterVertically){
            Column(Modifier.weight(1f)){
                Text("Meter allowances",color=C.text,fontSize=T.title,fontWeight=FontWeight.Bold)
                Text("170 kWh operational target per meter",color=C.dim,fontSize=T.cap)
            }
            AppIcon(Ic.Chevron,C.dim,24)
        }
        if(active==null)Text("Confirm the active physical meter",color=C.warn,fontSize=T.cap)
        (0..1).forEach{i->
            Spacer(Modifier.height(10.dp))
            val left=remaining.getOrNull(i)?.takeIf{it in 0L..MeterLedger.TARGET_HUNDREDTHS}
            Text(names.getOrElse(i){"Meter ${i+1}"}+if(active==i)" · In use" else "",color=C.text,
                fontSize=T.body,fontWeight=FontWeight.SemiBold)
            Text(left?.let{"${(it/100.0).f1()} kWh left"} ?: "Check meter readings",
                color=if(left==null || left==0L)C.warn else C.batt,fontSize=20.sp,fontWeight=FontWeight.SemiBold)
            if(left!=null)LinearProgressIndicator(progress={(1.0-left/MeterLedger.TARGET_HUNDREDTHS.toDouble()).toFloat()},
                modifier=Modifier.fillMaxWidth().padding(top=4.dp),color=if(left<3400)C.warn else C.batt,trackColor=C.line)
        }
        Text("Calendar and billing limits must both be known. No allowance is invented from incomplete or stale readings.",color=C.dim,fontSize=T.cap)
    }
}
