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
        return l.putTelemetry(gen, StatusJson.snapshot(s, wallMs, breaker)).ok
    }

    /** The master's breaker reading as the last pull saw it. Null until one arrives or after it goes stale. */
    val liveBreaker = kotlinx.coroutines.flow.MutableStateFlow<SharedBreaker?>(null)

    /** Any other phone: the master's latest reading as a [Status], or null when there is none or it is too old to call live. */
    fun pullLive(wallMs: Long = System.currentTimeMillis()): Status? {
        if (pk.nisar.solarmaster.ui.Demo.on) return null
        val l = DeviceLinkRepository.linkOrNull() ?: return null
        val page = l.sharedState(NO_EVENTS_SINCE).value ?: return null
        val t = page.telemetry ?: return null.also { liveBreaker.value = null }
        liveBreaker.value = t.breaker?.let { SharedBreaker(if (it.has("closed")) it.optBoolean("closed") else null, it.optBoolean("fresh", false) && wallMs - t.atMs <= LIVE_MAX_AGE_MS, it.optLong("readAtMs", 0)) }
        val j = t.status ?: return null
        if (wallMs - t.atMs > LIVE_MAX_AGE_MS) return StatusJson.fromJson(j, t.atMs, wallMs).copy(updateAgeMin = ((wallMs - t.atMs) / 60_000L).coerceAtLeast(5))
        return StatusJson.fromJson(j, t.atMs, wallMs)
    }
}

data class SharedBreaker(val closed: Boolean?, val fresh: Boolean, val readAtMs: Long)
