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
        if (!DeviceLinkRepository.mayRunAutonomous(mono)) return false
        if (mono - lastPushMono in 0..14_999L) return false
        val session=DeviceLinkRepository.liveSession() ?:return false
        lastPushMono = mono
        val b = pk.nisar.solarmaster.service.TuyaMonitor.state.value
        val breaker = StatusJson.breakerJson(b.reading?.closed, b.freshness == TuyaDecode.Freshness.FRESH || b.freshness == TuyaDecode.Freshness.UNCHANGED, b.readAt, b.reading?.watts)
        val snap = StatusJson.snapshot(s, wallMs, breaker)
        // A vendor pause (HTTP 403) belongs to the installation: the next master must honour it too.
        val pausedFor = Store.l("paused_until", 0) - wallMs
        if (pausedFor > 0) snap.put("pausedForMs", pausedFor.coerceAtMost(3_900_000L))
        if(!session.current() || !DeviceLinkRepository.mayRunAutonomous() || DeviceLinkRepository.state.value.status?.generation!=gen)return false
        return session.link.putTelemetry(gen,snap).ok && session.current()
    }

    /** The master's breaker reading as the last pull saw it. Null until one arrives, after it goes stale, and after ANY failed pull or change of role. */
    val liveBreaker = kotlinx.coroutines.flow.MutableStateFlow<SharedBreaker?>(null)

    /**
     * Any other phone: the master's latest reading as a [Status], or null when there is none, it is too old, it came from a previous
     * authority, or this pull failed. Age is the SERVER's measurement of when it received the reading (never the master's own clock, which
     * may be wrong or in the future), advanced by nothing else: a missing age means "not live".
     */
    @Synchronized fun pullLive(wallMs:Long=System.currentTimeMillis()):Status?{
        liveBreaker.value=null
        if(pk.nisar.solarmaster.ui.Demo.on)return null
        val session=DeviceLinkRepository.liveSession() ?:return null
        val began=DeviceLinkRepository.monoClock()
        val t=session.link.sharedState(NO_EVENTS_SINCE).value?.telemetry ?:return null
        // Verify the live authority after the snapshot response.
        val a=session.link.status().value ?:return null
        val elapsed=DeviceLinkRepository.monoClock()-began
        if(!session.current())return null
        val accepted=SharedLivePolicy.accept(t,a,elapsed,wallMs+elapsed) ?:return null
        if(!session.current())return null
        if(accepted.breakerClosed!=null && accepted.breakerAt!=null)
            liveBreaker.value=SharedBreaker(accepted.breakerClosed,true,accepted.breakerAt)
        return accepted.status?.takeIf(StatusJson::legacyDisplayEligible)
    }
}

data class SharedBreaker(val closed: Boolean?, val fresh: Boolean, val readAtMs: Long)
