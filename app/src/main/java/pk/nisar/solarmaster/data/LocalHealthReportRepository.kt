package pk.nisar.solarmaster.data

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import pk.nisar.solarmaster.R
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.db.History
import java.time.LocalDate

data class LocalReportSnapshot(val identity:String,val reports:List<PeriodicHealthReport>)

/** Bounded local reports, no AI call, vendor poll, control, new scheduler or shared
 * journal writes. A synchronized durable preference commit establishes first issue.
 * Shared publication/notification deduplication across master transfer is not yet implemented. */
internal object LocalHealthReportRepository {
    private const val PREFS="product_health_reports_v1"
    private const val LEDGER="ledger"
    private const val CHANNEL="installation_review"
    private const val WEEK_ID=640
    private const val MONTH_ID=641
    val version=MutableStateFlow(0)
    private fun identity(p:SystemProfile=SystemProfile.current()):String =
        ProductAnalysis.fingerprint(listOf(Store.loadGeneration(),Store.panelW,p,
            WeatherRepository.site()?.let{WeatherRepository.key(it)},Store.s("weather_training_from",""),
            SystemProfile.healthSince(),Store.s("vendor_zone","Asia/Karachi")).joinToString("|"))
    private fun prefs(ctx:Context)=ctx.applicationContext.getSharedPreferences(PREFS,Context.MODE_PRIVATE)
    private fun read(ctx:Context,key:String):List<PeriodicHealthReport>{
        val raw=prefs(ctx).getString(LEDGER,"").orEmpty()
        if(raw.isEmpty())return emptyList()
        val ledger=HealthReportCodec.decode(raw)
        return ledger.reports.takeIf{ledger.identity==key}.orEmpty()
    }
    fun current(snapshot:LocalReportSnapshot?,now:Long):LocalReportSnapshot?=
        snapshot?.takeIf{ProductAnalysis.allowed() && it.identity==identity() &&
            it.reports.none{r->r.issuedAt>now}}
    @Synchronized fun list(ctx:Context,now:Long=System.currentTimeMillis()):LocalReportSnapshot?{
        if(!ProductAnalysis.allowed())return null
        return try{
            val key=identity()
            val rows=read(ctx,key)
            if(rows.any{it.issuedAt>now} || !ProductAnalysis.allowed() || identity()!=key)null
            else LocalReportSnapshot(key,rows.asReversed())
        }catch(_:Exception){null}
    }

    /** Called on the existing maintenance worker's IO context. At most the two
     * latest eligible periods; after the first durable issue subsequent runs read
     * the small ledger only. An incomplete report is a frozen snapshot, not a total
     * interpolated from missing intervals or rewritten after the fact. */
    @Synchronized fun runDue(ctx:Context,now:Long=System.currentTimeMillis()){
        if(!ProductAnalysis.allowed())return
        val p=SystemProfile.current()
        val key=identity(p)
        val existing=read(ctx,key)
        if(existing.any{it.issuedAt>now})return
        val due=PeriodicHealthReports.due(now).filter{w->existing.none{it.window.key==w.key}}
        if(due.isEmpty())return
        val db=History.meterDatabase() ?:return
        val epoch=listOf(Store.s("weather_training_from",""),SystemProfile.healthSince())
            .filter{it.isNotBlank()}.map{LocalDate.parse(it).plusDays(1)}.maxOrNull()
        val weather=WeatherRepository.historicalWeather(now)
        var records=existing
        for(w in due){
            if(!ProductAnalysis.allowed() || identity()!=key)return
            val from=minOf(w.from,w.through.minusDays(29))
            val eligibleFrom=maxOf(from,epoch ?:from)
            val rows=pk.nisar.solarmaster.data.db.History.trusted(db,MeterAccounting.startOf(from)/60_000,
                MeterAccounting.startOf(w.through.plusDays(1))/60_000+1)
            val measured=HistoricalPerformance.analyze(rows.filter{it.source=="live_verified_v3"}.map{
                PerformanceMinute(it.minute,it.pvW,it.loadW,it.battV,it.chargeA,it.dischargeA)
            },from,w.through,w.through.plusDays(1),Store.panelW.toDouble()*1.5,p.ratedW*1.5,p.bankV) ?:continue
            val issuedAt=System.currentTimeMillis()
            if(issuedAt<now || issuedAt-now>5*60_000L)return
            val report=PeriodicHealthReports.create(w,issuedAt,measured.days,weather,Store.panelW/1000.0,
                p.ratedW,p.bankV,eligibleFrom) ?:continue
            if(!ProductAnalysis.allowed() || identity()!=key)return
            val next=PeriodicHealthReports.append(records,report)
            if(next==records)continue
            if(!prefs(ctx).edit().putString(LEDGER,HealthReportCodec.encode(HealthReportLedger(key,next))).commit())return
            records=next
            version.value=version.value+1
            // Optional digest, never overrides or mutes electrical alerts. The durable
            // issue precedes notify; a crash may lose delivery but cannot replay it.
            if(Store.b("local_health_report_notify",false) && ProductAnalysis.allowed() && identity()==key)
                notify(ctx,report)
        }
    }
    private fun notify(ctx:Context,report:PeriodicHealthReport){
        try{
            val manager=ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(NotificationChannel(CHANNEL,"Installation reviews",NotificationManager.IMPORTANCE_LOW)
                .apply{description="Optional weekly and monthly measured energy summaries"})
            val weekly=report.window.kind==HealthReportKind.WEEKLY
            val message=when(report.attention.firstOrNull()){
                ReportAttention.COVERAGE->"Some measurements are missing. Review monitoring coverage."
                ReportAttention.HIGH_DEMAND->"Repeated higher inverter demand. Review recent appliance use."
                ReportAttention.LOWER_SOLAR->"Repeated lower matched solar yield. Review operating conditions."
                else->"Measured summary ready. Open Energy → History."
            }
            val notification=Notification.Builder(ctx,CHANNEL).setSmallIcon(R.drawable.ic_stat)
                .setContentTitle(if(weekly)"Weekly installation review" else "Monthly installation review")
                .setContentText(message).setStyle(Notification.BigTextStyle().bigText(message))
                .setContentIntent(Notifier.openApp(ctx)).setAutoCancel(true).setOnlyAlertOnce(true)
                .setVisibility(Notification.VISIBILITY_PRIVATE).build()
            manager.notify(if(weekly)WEEK_ID else MONTH_ID,notification)
        }catch(_:Exception){/* Reports remain available even without notification permission. */}
    }
}
