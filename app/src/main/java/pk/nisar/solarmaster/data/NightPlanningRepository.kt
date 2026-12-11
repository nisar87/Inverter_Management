package pk.nisar.solarmaster.data

import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.db.History

enum class NightPlanStatus { SITE_REQUIRED, UNSUPPORTED_PROFILE, INSUFFICIENT_HISTORY, UNAVAILABLE, MASTER_REQUIRED, READY }

/** A local advisory snapshot; no command fields, network operations or private source identifiers. */
data class NightPlan(val status: NightPlanStatus, val generatedMinute: Long,
    val demand: NightDemandForecast? = null, val assessment: NightBatteryAssessment? = null,
    val lowestCoveragePct: Double? = null, val typicalNightW: Double? = null,
    internal val configuration: String = "")

/** Runs inside the existing battery refresh, not a separate job. Legacy history lacks installation IDs.
 * Until source-bound synchronization is complete, this is explicitly advisory and must not authorize control.
 */
object NightPlanningRepository {
    private const val CACHE_MS = 30 * 60_000L
    private val allowedSources = setOf("import", "live_verified_v2", "live_verified_v3")
    private data class Cache(val key: String, val date: java.time.LocalDate,
                             val at: Long, val profile: NightDemandProfile?)
    private var cache: Cache? = null

    private fun key(p: SystemProfile, site: SolarSite?): String =
        listOf(BatteryRepository.profileKey(p), p.reservePct, p.ratedW,
            site?.let { WeatherRepository.key(it) } ?: "", Store.loadGeneration()).joinToString("|")

    /** UI freshness/identity guard only. No database work. */
    fun isCurrent(plan: NightPlan, profile: SystemProfile, now: Long): Boolean =
        now / 60_000L - plan.generatedMinute in 0..3 &&
            plan.configuration == key(profile, WeatherRepository.site()) &&
            (plan.status == NightPlanStatus.MASTER_REQUIRED || ProductAnalysis.allowed())

    @Synchronized fun refresh(p: SystemProfile, charge: ReserveEstimate?,
                              now: Long = System.currentTimeMillis()): NightPlan {
        val minute = now / 60_000L
        val site = WeatherRepository.site()
        val k = key(p, site)
        fun unavailable(status: NightPlanStatus) = NightPlan(status, minute, configuration = k)
        if (!ProductAnalysis.allowed()) { cache = null; return unavailable(NightPlanStatus.MASTER_REQUIRED) }
        if (site == null) { cache = null; return unavailable(NightPlanStatus.SITE_REQUIRED) }
        if (!p.isFlooded || p.ratedW !in 1.0..65_000.0 || p.bankWh !in 1.0..1_000_000.0 ||
            p.reservePct !in 0.0..90.0) {
            cache = null
            return unavailable(NightPlanStatus.UNSUPPORTED_PROFILE)
        }
        val today = MeterAccounting.date(now)
        val trainingStart = runCatching { java.time.LocalDate.parse(Store.s("weather_training_from","")) }
            .getOrDefault(today.minusDays(NightDemand.LOOKBACK_NIGHTS.toLong()))
        return try {
            val prior = cache
            val learned = if (prior != null && prior.key == k && prior.date == today && now - prior.at in 0 until CACHE_MS) {
                prior.profile
            } else {
                val windows = (1L..NightDemand.LOOKBACK_NIGHTS.toLong()).mapNotNull {
                    val day = today.minusDays(it)
                    if (day < trainingStart) null else NightDemand.window(day, site.latitude, site.longitude)
                }.filter { it.endMinute <= minute }
                val start = windows.minOfOrNull { it.startMinute }
                val end = windows.maxOfOrNull { it.endMinute }
                val db = History.meterDatabase() ?: error("History unavailable")
                val rows = if (start != null && end != null) pk.nisar.solarmaster.data.db.History.household(db,start, end + 1) else emptyList()
                val samples = rows.filter { it.source in allowedSources }.map { DemandMinute(it.minute, it.loadW) }
                NightDemand.learn(samples, windows, minute, p.ratedW * 1.5).also {
                    cache = Cache(k, today, now, it)
                }
            } ?: return unavailable(NightPlanStatus.INSUFFICIENT_HISTORY)
            val window = NightDemand.nextWindow(minute, site.latitude, site.longitude)
                ?: return unavailable(NightPlanStatus.SITE_REQUIRED)
            val demand = NightDemand.forecast(learned, window, minute)
                ?: return unavailable(NightPlanStatus.UNAVAILABLE)
            val assessment = NightBatteryPlanning.assess(demand, p.bankWh, p.reservePct, charge, minute)
                ?: return unavailable(NightPlanStatus.UNSUPPORTED_PROFILE)
            if (!ProductAnalysis.allowed() || k != key(SystemProfile.current(), WeatherRepository.site())) {
                cache = null
                return unavailable(NightPlanStatus.UNAVAILABLE)
            }
            NightPlan(NightPlanStatus.READY, minute, demand, assessment,
                learned.lowestCoveragePct, learned.overall.typicalW, k)
        } catch (e: Exception) {
            cache = null
            unavailable(NightPlanStatus.UNAVAILABLE)
        }
    }
}
