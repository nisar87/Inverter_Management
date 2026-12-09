package pk.nisar.solarmaster.data

import pk.nisar.solarmaster.core.*

/** A short-lived receipt, not a persisted bill or a fallback estimate.
 * Consumers call current() again when rendering; do not retain a separate
 * numeric cache. The local credential/origin/session can never be re-used
 * across unlink, re-enrolment or a change of installation. */
internal class FinanceReceipt(
    private val snapshot:SharedFinanceEnvelope,
    private val session:DeviceLinkRepository.LiveSession,
    private val confirmed:AuthorityState,
    private val beganMono:Long
){
    fun current():SharedFinanceEnvelope?{
        if(!session.current() || !DeviceLinkRepository.member)return null
        val mono=DeviceLinkRepository.monoClock()
        val link=DeviceLinkRepository.state.value
        val authority=link.status ?:return null
        val last=link.lastOkMono ?:return null
        if(!link.linked || link.error!=null || mono-last !in 0..DeviceLinkRepository.INTENT_FRESH_MS ||
            authority.controllerId!=confirmed.controllerId || authority.you!=confirmed.you ||
            authority.generation!=confirmed.generation)return null
        val elapsed=mono-beganMono
        return snapshot.takeIf{SharedFinanceCodec.current(it,authority,elapsed,DeviceLinkRepository.wallClock()) &&
            session.current()}
    }
}

/** On-demand, read-only projection retrieval for either enrolled role. Never
 * executes tariff arithmetic, reads a vendor or writes to the server. A
 * failed fetch returns null, not the preceding successful value. No worker. */
internal object SharedFinanceRepository{
    fun pull():FinanceReceipt?=runCatching{
        if(!DeviceLinkRepository.member)return@runCatching null
        val session=DeviceLinkRepository.liveSession() ?:return@runCatching null
        val began=DeviceLinkRepository.monoClock()
        val r=session.link.financeProjection()
        val snapshot=r.value?.snapshot ?:return@runCatching null
        if(!r.ok || !session.current())return@runCatching null
        val a=session.link.status()
        val authority=a.value ?:return@runCatching null
        if(!a.ok || !session.current() || authority.you!=DeviceLinkRepository.deviceId() ||
            !SharedFinanceCodec.current(snapshot,authority,DeviceLinkRepository.monoClock()-began,
                DeviceLinkRepository.wallClock()))return@runCatching null
        FinanceReceipt(snapshot,session,authority,began).takeIf{it.current()!=null}
    }.getOrNull()
}
