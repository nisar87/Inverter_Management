package pk.nisar.solarmaster.data

import org.json.JSONObject
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.db.*

data class MinuteSyncReport(val revision:Long=0,val downloaded:Int=0,val sent:Int=0,
    val pending:Int=0,val held:Int=0,val more:Boolean=false,val error:String?=null)

/** One bounded exchange per cycle, independent of heartbeat and commands.
 * The generation/source closure is rechecked before each write/ack. No vendor
 * API, no equipment operations, no paid requests. */
class MinuteSyncEngine(private val link:DeviceLink,private val store:RoomMinuteStore,
    private val stillMine:()->Boolean,private val writer:()->MinuteWriter?){
    fun cycle():MinuteSyncReport{
        var downloaded=0;var sent=0;var more=false
        fun report(error:String?=null):MinuteSyncReport{
            val c=store.counts(writer())
            return MinuteSyncReport(c.revision,downloaded,sent,c.pending,c.held,more,error ?:c.issue)
        }
        if(!stillMine())return MinuteSyncReport(error="identity_changed")
        val cursor=store.cursor()
        val pulled=link.minuteHistory(cursor?.streamId,cursor?.rev ?:0L)
        if(!stillMine())return MinuteSyncReport(error="identity_changed")
        val page=pulled.value ?:return report(pulled.reason ?: "history_unavailable")
        if(!pulled.ok || !store.commit(page,stillMine))return report("history_page_not_committed")
        downloaded=page.rows.size;more=page.more
        val w=writer() ?:return report()
        val batch=store.pending(w)
        if(batch.isEmpty())return report()
        fun mayWrite()=stillMine() && writer()==w
        if(!mayWrite())return report("identity_changed")
        val rows=batch.map{SharedMinuteCodec.decode(JSONObject(it.evidence))}
        val result=link.appendMinutes(page.streamId,w.generation,rows)
        if(!mayWrite())return report("identity_changed")
        val ack=result.value
        if(!result.ok || ack==null){
            val issue=result.reason ?: "history_write_unconfirmed"
            if(issue in setOf("minute_conflict","history_full","history_too_old","invalid"))
                store.blockWrites(page.streamId,issue,::mayWrite)
            return report(issue)
        }
        if(!store.acknowledge(batch,ack,w,::mayWrite))return report("history_ack_not_committed")
        sent=batch.size
        return report()
    }
}
