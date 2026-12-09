package pk.nisar.solarmaster.data

import pk.nisar.solarmaster.core.*

/**
 * The master phone is the only collector. It sends its reading here; every other phone reads that reading instead of asking
 * the inverter vendor, so a secondary phone needs no inverter key and adds no vendor traffic. Nothing in this object can switch equipment.
 */
object SharedSync {
    /** Reading older than this is shown as stale rather than current. */
    const val LIVE_MAX_AGE_MS = 5 * 60_000L
    private const val NO_EVENTS_SINCE = 9_000_000_000_000_000L          // below the server's integer limit: asks for telemetry and open requests only
    @Volatile private var lastPushMono = 0L

    /** Master only, and only while the server confirms this phone as the controller. Returns true when the host accepted it. */
    fun pushTelemetry(s: Status, wallMs: Long = System.currentTimeMillis(), mono: Long = DeviceLinkRepository.monoClock()): Boolean {
        if (pk.nisar.solarmaster.ui.Demo.on) return false
        val st = DeviceLinkRepository.state.value
        val gen = st.status?.generation ?: return false
        if (st.role(mono) != DeviceRole.CONTROLLER) return false
        if (mono - lastPushMono in 0..14_999L) return false
        val l = DeviceLinkRepository.linkOrNull() ?: return false
        lastPushMono = mono
        val b = pk.nisar.solarmaster.service.TuyaMonitor.state.value
        val breaker = StatusJson.breakerJson(b.reading?.closed, b.freshness == TuyaDecode.Freshness.FRESH || b.freshness == TuyaDecode.Freshness.UNCHANGED, b.readAt, b.reading?.watts)
        val snap = StatusJson.snapshot(s, wallMs, breaker)
        // A vendor pause (HTTP 403) belongs to the installation: the next master must honour it too.
        val pausedFor = Store.l("paused_until", 0) - wallMs
        if (pausedFor > 0) snap.put("pausedForMs", pausedFor.coerceAtMost(3_900_000L))
        return l.putTelemetry(gen, snap).ok
    }

    /** The master's breaker reading as the last pull saw it. Null until one arrives, after it goes stale, and after ANY failed pull or change of role. */
    val liveBreaker = kotlinx.coroutines.flow.MutableStateFlow<SharedBreaker?>(null)

    /**
     * Any other phone: the master's latest reading as a [Status], or null when there is none, it is too old, it came from a previous
     * authority, or this pull failed. Age is the SERVER's measurement of when it received the reading (never the master's own clock, which
     * may be wrong or in the future), advanced by nothing else: a missing age means "not live".
     */
    fun pullLive(wallMs: Long = System.currentTimeMillis()): Status? {
        liveBreaker.value = null                                  // a failed pull leaves nothing behind that could be mistaken for current
        if (pk.nisar.solarmaster.ui.Demo.on) return null
        val l = DeviceLinkRepository.linkOrNull() ?: return null
        val page = l.sharedState(NO_EVENTS_SINCE).value ?: return null
        val t = page.telemetry ?: return null
        val active = DeviceLinkRepository.state.value.status
        if (active != null && t.generation != active.generation) return null          // reading from a previous master
        val age = t.ageMs ?: return null
        if (age < 0) return null
        val receivedAt = wallMs - age                              // the reading's time, translated to THIS phone's clock
        val br = t.breaker
        liveBreaker.value = br?.let {
            val readAge = age + (t.atMs - it.optLong("readAtMs", 0)).coerceAtLeast(0)          // both stamps are the master's own clock, so their difference is valid
            SharedBreaker(if (it.has("closed")) it.optBoolean("closed") else null, it.optBoolean("fresh", false) && readAge <= LIVE_MAX_AGE_MS, wallMs - readAge)
        }
        val j = t.status ?: return null
        val s = StatusJson.fromJson(j, receivedAt, wallMs)
        return if (age > LIVE_MAX_AGE_MS) s.copy(updateAgeMin = (age / 60_000L).coerceAtLeast(5)) else s
    }
}

data class SharedBreaker(val closed: Boolean?, val fresh: Boolean, val readAtMs: Long)
