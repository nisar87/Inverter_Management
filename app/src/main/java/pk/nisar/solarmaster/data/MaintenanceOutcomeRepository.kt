package pk.nisar.solarmaster.data

import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.db.History
import java.time.LocalDate
import java.util.concurrent.Callable

data class MaintenanceOutcomeSnapshot(val configuration:String,val generatedAt:Long,val outcomes:List<ServiceOutcome>)
/** On-demand bounded local review of recorded interventions and observed data.
 * No new worker, provider call, maintenance write, or automation input. */
internal object MaintenanceOutcomeRepository {
    private const val HISTORY_DAYS=45L
    private fun configuration():String {
        val p=SystemProfile.current()
        return ProductAnalysis.fingerprint(listOf(WeatherRepository.site()?.let{WeatherRepository.key(it)},
            Store.s("weather_training_from",""),Store.loadGeneration(),Store.panelW,p.ratedW,p.bankV,
            p.signature(),SystemProfile.healthSince()).joinToString("|"))
    }
    fun current(s:MaintenanceOutcomeSnapshot?,now:Long):Boolean =
        s!=null && ProductAnalysis.allowed() && s.configuration==configuration() &&
            now-s.generatedAt in 0..15*60_000L && MeterAccounting.date(now)==MeterAccounting.date(s.generatedAt)
    private fun area(task:String)=when(task){
        "PANELS"->ServiceArea.PANELS
        "FILTER","VENTILATION"->ServiceArea.INVERTER
        else->ServiceArea.OTHER
    }
    private fun equipment(kind:String)=when(kind){
        "PANELS"->ServiceArea.PANELS
        "INVERTER"->ServiceArea.INVERTER
        else->ServiceArea.OTHER
    }
    fun review(now:Long=System.currentTimeMillis()):MaintenanceOutcomeSnapshot? {
        if(!ProductAnalysis.allowed())return null
        val site=WeatherRepository.site() ?:return null
        val key=configuration()
        val today=MeterAccounting.date(now)
        val training=Store.s("weather_training_from","").let{
            if(it.isBlank())today.minusDays(HISTORY_DAYS) else runCatching{LocalDate.parse(it)}.getOrNull() ?:return null
        }
        val from=maxOf(today.minusDays(HISTORY_DAYS),training)
        if(from>=today)return null
        val p=SystemProfile.current()
        return try {
            val weather=WeatherRepository.historicalWeather(now)
            val db=History.meterDatabase() ?:return null
            val outcomes=db.runInTransaction(Callable{
                val marks=mutableListOf<ServiceMark>()
                val inspections=db.maintenance().inspections(1001)
                require(inspections.size<=1000){"Review history limit"}
                inspections.filter{it.outcome=="SERVICED"}.forEach{
                    val date=LocalDate.parse(it.lastChecked)
                    require(it.atMs in 1..now && MeterAccounting.date(it.atMs)==date)
                    marks+=ServiceMark(date,area(it.task))
                }
                val book=db.equipmentBook()
                val assets=book.assets()
                val byId=assets.associateBy{it.assetId}
                book.records().filter{it.type in setOf("SERVICE","REPAIR")}.forEach{
                    val asset=byId[it.assetId] ?:error("Unknown service asset")
                    val date=LocalDate.parse(it.date)
                    // An inactive asset's service is not a current asset anchor.
                    marks+=ServiceMark(date,if(asset.active)equipment(asset.kind) else ServiceArea.OTHER)
                }
                assets.forEach{
                    listOfNotNull(it.details.installedOn,it.retiredOn).forEach{date->
                        marks+=ServiceMark(LocalDate.parse(date),ServiceArea.OTHER)
                    }
                }
                require(marks.none{it.date>today}){"Future service date"}
                val scope=marks.distinct()
                val windows=listOf(ServiceArea.PANELS,ServiceArea.INVERTER).map{MaintenanceOutcomeAnalysis.window(it,scope,today,from)}
                if(windows.none{it.state==OutcomeState.INSUFFICIENT_EVIDENCE})return@Callable windows
                val rows=pk.nisar.solarmaster.data.db.History.trusted(db,MeterAccounting.startOf(from)/60_000L,
                    MeterAccounting.startOf(today)/60_000L+1)
                // Verified v3 has validated temperature and measured channels. Legacy import
                // identity is not established and is excluded from this intervention review.
                val verified=rows.filter{it.source=="live_verified_v3"}
                val panel=if(windows[0].state==OutcomeState.INSUFFICIENT_EVIDENCE){
                    val w=windows[0].window!!
                    val summary=HistoricalPerformance.analyze(verified.map{
                        PerformanceMinute(it.minute,it.pvW,it.loadW,it.battV,it.chargeA,it.dischargeA)
                    },w.beforeFrom,w.afterThrough,today,site.panelKw*1500,p.ratedW*1.5,p.bankV)
                    MaintenanceOutcomeAnalysis.panels(windows[0],summary?.days.orEmpty(),weather,site.panelKw)
                }else windows[0]
                val cooling=MaintenanceOutcomeAnalysis.cooling(windows[1],verified.map{
                    CoolingMinute(it.minute,EquipmentCare.temperatures(it.temps).maxOrNull(),it.loadW,it.pvW,
                        it.chargeA,it.dischargeA,it.mode,it.faultCode)
                },weather,p.ratedW,site.panelKw*1000,p.capAh)
                listOf(panel,cooling)
            })
            if(!ProductAnalysis.allowed() || configuration()!=key)null else MaintenanceOutcomeSnapshot(key,now,outcomes)
        }catch(_:Exception){null}
    }
}
