package pk.nisar.solarmaster.data

import org.json.JSONObject
import pk.nisar.solarmaster.core.IntensiveReceiptPage
import pk.nisar.solarmaster.data.db.AiConsultation
import pk.nisar.solarmaster.data.db.HistoryDatabase
import java.util.concurrent.atomic.AtomicBoolean

/** IL-06: recover paid replies without spending or changing planning knowledge.
 * The canonical receipt may already be in transit from a former controller. A separate archival
 * key never overwrites its eventual verdict or duplicates its booked cost. The central ledger
 * remains the financial source of truth. All records use the existing Room archive and sync.
 */
object IntensiveReceiptRepository {
    private val queued=AtomicBoolean(false)
    internal fun applyPage(db:HistoryDatabase,installation:String,page:IntensiveReceiptPage,
        valid:()->Boolean,now:Long):Boolean{
        if(!valid())return false
        return runCatching{
            db.runInTransaction(Runnable{
                check(valid())
                for(r in page.receipts){
                    check(valid())
                    val suffix=page.campaignId+"|"+r.key
                    val canonical=installation+"|il-receipt|"+suffix
                    val recovered=installation+"|il-recovered|"+suffix
                    if(db.experience().consultation(canonical)!=null||db.experience().consultation(recovered)!=null)continue
                    val ev=JSONObject().put("schema","consult-2").put("campaignId",page.campaignId)
                        .put("receipt",r.key).put("serverEvidence",r.evidence).put("phase",r.phase)
                        .put("ledgerCostMicroUsd",r.costMicroUsd).put("costEstimated",r.costEstimated)
                        .put("validationHold",r.hold ?: JSONObject.NULL)
                        .put("eventType",r.eventType ?: JSONObject.NULL).put("eventAt",r.eventAt ?: JSONObject.NULL)
                        .put("reviewDay",r.reviewDay ?: JSONObject.NULL)
                    val reason=if(r.hold==null)"Recovered from the paid-response journal; not replayed or applied. Original adjudication may arrive by synchronization."
                        else "Recovered held response: "+r.hold.replace('_',' ')+". Never applied."
                    check(db.experience().insertConsultation(AiConsultation(requestKey=recovered,installation=installation,
                        trigger=r.trigger,schemaVersion=2,evidence=ev.toString(),provider="anthropic",model=r.model,
                        response=r.response.toString(),validation="RECOVERED_REVIEW",validationReason=reason,
                        costMicroUsd=null,createdAt=r.generatedAt,answeredAt=maxOf(r.generatedAt+1,now)))!=-1L)
                }
                check(valid())
            })
            true
        }.getOrDefault(false)
    }

    /** Called from the existing free status loop. All I/O runs on the single experience worker;
     * at most one four-receipt page per cycle. Cursor advances only after the entire DB commit.
     * A daily replay also repairs a phone DB restored behind its preferences. */
    fun recover(){
        val campaign=DeviceLinkRepository.currentAiStatus()?.intensive?.campaignId ?:return
        val session=DeviceLinkRepository.liveSession() ?:return
        val token=AsyncAuthority.capture() ?:return
        if(!DeviceLinkRepository.member||!DeviceLinkRepository.mayRunAutonomous()||!queued.compareAndSet(false,true))return
        ExperienceRepository.run{
            try{
                fun valid()=session.current()&&DeviceLinkRepository.member&&DeviceLinkRepository.mayRunAutonomous()&&
                    AsyncAuthority.still(token)&&DeviceLinkRepository.installationScope()==token.installation
                if(!valid())return@run
                val db=ExperienceRepository.database() ?:return@run
                val prefix="intensive_receipt_"+token.installation+"_"+campaign
                val now=System.currentTimeMillis()
                var after=Store.l(prefix+"_after",0L)
                val swept=Store.l(prefix+"_sweep",0L)
                if(swept==0L||now<swept||now-swept>=86_400_000L){
                    after=0L;Store.quiet(prefix+"_after",0L);Store.quiet(prefix+"_sweep",now)
                }
                val reply=session.link.intensiveReceipts(campaign,after)
                val page=reply.value?.takeIf{reply.ok} ?:return@run
                if(!valid())return@run
                if(applyPage(db,token.installation,page,::valid,now)&&valid())Store.quiet(prefix+"_after",page.upTo)
            }finally{queued.set(false)}
        }
    }
}
