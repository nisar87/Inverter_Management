package pk.nisar.solarmaster.data.db

import android.content.Context
import androidx.room.*
import org.json.JSONObject
import pk.nisar.solarmaster.core.*

/** A dedicated inbox/outbox. Do not project these records into the legacy
 * unscoped telemetry table: the stream is an installation, not a phone. */
@Entity(tableName="minute_cursor")
data class MinuteCursor(@PrimaryKey val scope:String,val streamId:String,val rev:Long,val writeIssue:String?=null)

@Entity(tableName="minute_inbox",primaryKeys=["scope","streamId","rev"],
    indices=[Index(value=["scope","streamId","minute"],unique=true)])
data class MinuteInbox(val scope:String,val streamId:String,val rev:Long,val minute:Long,
    val by:String,val generation:Long,val receivedAt:Long,val evidence:String)

@Entity(tableName="minute_outbox",primaryKeys=["scope","streamId","minute"],
    indices=[Index(value=["scope","streamId","generation","owner","loadGeneration","minute"])])
data class MinuteOutbox(val scope:String,val streamId:String,val minute:Long,
    val generation:Long,val owner:String,val loadGeneration:String,val evidence:String)

@Dao
interface SharedMinuteDao{
    @Query("SELECT * FROM minute_cursor WHERE scope=:scope") fun cursor(scope:String):MinuteCursor?
    @Insert(onConflict=OnConflictStrategy.REPLACE) fun setCursor(cursor:MinuteCursor)
    @Insert fun insertInbox(rows:List<MinuteInbox>)
    @Query("SELECT COUNT(*) FROM minute_inbox") fun inboxCount():Int
    // Each cursor advances only with its committed contiguous rows. Summing
    // these tiny metadata records avoids a table scan on every history page.
    @Query("SELECT COALESCE(SUM(rev),0) FROM minute_cursor") fun committedRows():Long
    @Query("SELECT COUNT(*) FROM minute_inbox WHERE scope=:scope AND streamId=:stream") fun inboxCount(scope:String,stream:String):Int
    @Query("SELECT * FROM minute_inbox WHERE scope=:scope AND streamId=:stream AND minute=:minute") fun received(scope:String,stream:String,minute:Long):MinuteInbox?
    @Query("SELECT * FROM minute_inbox WHERE scope=:scope AND streamId=:stream AND minute>=:from AND minute<:to ORDER BY minute LIMIT :limit")
    fun range(scope:String,stream:String,from:Long,to:Long,limit:Int):List<MinuteInbox>
    @Insert(onConflict=OnConflictStrategy.IGNORE) fun queue(row:MinuteOutbox):Long
    @Query("SELECT * FROM minute_outbox WHERE scope=:scope AND streamId=:stream AND minute=:minute")
    fun queued(scope:String,stream:String,minute:Long):MinuteOutbox?
    @Query("SELECT COUNT(*) FROM minute_outbox") fun outboxCount():Int
    @Query("SELECT COUNT(*) FROM minute_outbox WHERE scope=:scope AND streamId=:stream") fun pendingCount(scope:String,stream:String):Int
    @Query("SELECT COUNT(*) FROM minute_outbox WHERE scope=:scope AND streamId=:stream AND generation=:gen AND owner=:owner AND loadGeneration=:load")
    fun eligibleCount(scope:String,stream:String,gen:Long,owner:String,load:String):Int
    @Query("SELECT * FROM minute_outbox WHERE scope=:scope AND streamId=:stream AND generation=:gen AND owner=:owner AND loadGeneration=:load ORDER BY minute LIMIT :limit")
    fun pending(scope:String,stream:String,gen:Long,owner:String,load:String,limit:Int):List<MinuteOutbox>
    @Delete fun remove(rows:List<MinuteOutbox>):Int
}

@Database(entities=[MinuteCursor::class,MinuteInbox::class,MinuteOutbox::class],version=1,exportSchema=true)
abstract class SharedMinuteDatabase:RoomDatabase(){
    abstract fun minutes():SharedMinuteDao
}

internal object SharedMinuteStorage{
    @Volatile private var database:SharedMinuteDatabase?=null
    @Synchronized fun init(ctx:Context){
        if(database==null)database=Room.databaseBuilder(ctx.applicationContext,SharedMinuteDatabase::class.java,"shared_minutes.db").build()
    }
    fun store(scope:String):RoomMinuteStore?=database?.let{RoomMinuteStore(it,scope)}
}

/** This identity is captured at acquisition, never reassigned after a transfer,
 * key edit or token recovery. The old pending row stays visible for review. */
data class MinuteWriter(val generation:Long,val owner:String,val loadGeneration:String){
    fun valid()=generation>0 && owner.matches(Regex("[0-9a-f]{64}")) && loadGeneration.isNotBlank() && loadGeneration.length<=128
}
enum class MinuteStage{STAGED,ALREADY_RECORDED,NOT_BOUND,CAPACITY,IDENTITY_CHANGED}
data class MinuteCounts(val revision:Long,val pending:Int,val held:Int,val issue:String?)

class RoomMinuteStore(private val db:SharedMinuteDatabase,private val scope:String){
    companion object{const val MAX_INBOX=400_000;const val MAX_OUTBOX=20_000}
    init{require(scope.matches(Regex("[0-9a-f]{64}")))}
    private val dao get()=db.minutes()
    fun cursor():MinuteCursor?=dao.cursor(scope)

    /** Only capture new measured observations when a real stream has already
     * been established. A legacy local import is never staged automatically. */
    fun stage(sample:SharedMinuteSample,writer:MinuteWriter,stillMine:()->Boolean):MinuteStage{
        require(writer.valid())
        val evidence=SharedMinuteCodec.encode(sample).toString()
        var result=MinuteStage.IDENTITY_CHANGED
        db.runInTransaction(Runnable{
            if(!stillMine())return@Runnable
            val c=dao.cursor(scope)
            if(c==null){result=MinuteStage.NOT_BOUND;return@Runnable}
            if(dao.received(scope,c.streamId,sample.minute)!=null || dao.queued(scope,c.streamId,sample.minute)!=null){
                result=MinuteStage.ALREADY_RECORDED;return@Runnable
            }
            if(dao.outboxCount()>=MAX_OUTBOX){result=MinuteStage.CAPACITY;return@Runnable}
            if(!stillMine())return@Runnable
            val row=MinuteOutbox(scope,c.streamId,sample.minute,writer.generation,writer.owner,writer.loadGeneration,evidence)
            result=if(dao.queue(row)==-1L)MinuteStage.ALREADY_RECORDED else MinuteStage.STAGED
            check(stillMine()){ "History capture identity changed" }
        })
        return result
    }

    /** Atomic page + cursor. A failed apply, conflicting stream, duplicate
     * minute, capacity error or identity change leaves the old cursor intact. */
    fun commit(page:SharedMinutePage,stillMine:()->Boolean):Boolean{
        var committed=false
        db.runInTransaction(Runnable{
            if(!stillMine())return@Runnable
            val c=dao.cursor(scope)
            val previous=c?.rev ?:0L
            require(SharedMinuteCodec.streamValid(page.streamId))
            if(c!=null && c.streamId!=page.streamId)return@Runnable
            if(page.upTo-page.rows.size!=previous || page.upTo>page.rev ||
                page.more!=(page.upTo<page.rev) || page.rows.size>SharedMinuteCodec.MAX_PAGE)return@Runnable
            require(page.rows.withIndex().all{(i,row)->row.rev==previous+i+1})
            require(page.rows.map{it.sample.minute}.distinct().size==page.rows.size)
            val rows=page.rows.map{r->MinuteInbox(scope,page.streamId,r.rev,r.sample.minute,r.by,r.generation,r.receivedAt,
                SharedMinuteCodec.encode(r.sample).toString())}
            if(dao.committedRows()+rows.size>MAX_INBOX)error("Shared history storage capacity")
            if(!stillMine())return@Runnable
            if(rows.isNotEmpty())dao.insertInbox(rows)
            // The authenticated immutable server record is stronger evidence
            // than a lost upload ACK. Settle only exact equal facts, even for a
            // former controller; keep disputed or unobserved facts pending.
            for(record in page.rows){
                val queued=dao.queued(scope,page.streamId,record.sample.minute) ?:continue
                if(SharedMinuteCodec.decode(JSONObject(queued.evidence))==record.sample)
                    check(dao.remove(listOf(queued))==1)
            }
            dao.setCursor(MinuteCursor(scope,page.streamId,page.upTo,c?.writeIssue))
            check(stillMine()){ "History page identity changed" }
            committed=true
        })
        return committed
    }

    fun pending(writer:MinuteWriter,limit:Int=SharedMinuteCodec.MAX_BATCH):List<MinuteOutbox>{
        require(writer.valid() && limit in 1..SharedMinuteCodec.MAX_BATCH)
        val c=dao.cursor(scope) ?:return emptyList()
        if(c.writeIssue!=null)return emptyList()
        return dao.pending(scope,c.streamId,writer.generation,writer.owner,writer.loadGeneration,limit)
    }

    /** A lost response leaves the batch pending; server exact retry is safe.
     * Delete only the same immutable rows after a matching complete ACK. */
    fun acknowledge(rows:List<MinuteOutbox>,ack:SharedMinuteAck,writer:MinuteWriter,stillMine:()->Boolean):Boolean{
        if(rows.isEmpty() || rows.size!=ack.accepted+ack.duplicates || rows.size>SharedMinuteCodec.MAX_BATCH)return false
        var committed=false
        db.runInTransaction(Runnable{
            val c=dao.cursor(scope) ?:return@Runnable
            if(!stillMine() || c.streamId!=ack.streamId || c.writeIssue!=null)return@Runnable
            if(rows.map{it.minute}.distinct().size!=rows.size || rows.any{it.scope!=scope || it.streamId!=c.streamId ||
                it.generation!=writer.generation || it.owner!=writer.owner || it.loadGeneration!=writer.loadGeneration ||
                dao.queued(scope,c.streamId,it.minute)!=it})return@Runnable
            check(dao.remove(rows)==rows.size)
            check(stillMine()){ "History acknowledgment identity changed" }
            committed=true
        })
        return committed
    }

    /** Keep disputed evidence; stop repeated conflicting writes. Resolving
     * this flag requires a future explicit owner review, not a retry loop. */
    fun blockWrites(streamId:String,reason:String,stillMine:()->Boolean){
        require(reason in setOf("minute_conflict","history_full","history_too_old","invalid"))
        db.runInTransaction(Runnable{
            val c=dao.cursor(scope) ?:return@Runnable
            if(stillMine() && c.streamId==streamId)dao.setCursor(c.copy(writeIssue=reason))
        })
    }

    fun counts(writer:MinuteWriter?):MinuteCounts{
        val c=dao.cursor(scope) ?:return MinuteCounts(0,0,0,null)
        val pending=dao.pendingCount(scope,c.streamId)
        val eligible=if(writer==null || c.writeIssue!=null)0 else dao.eligibleCount(scope,c.streamId,writer.generation,writer.owner,writer.loadGeneration)
        return MinuteCounts(c.rev,pending,(pending-eligible).coerceAtLeast(0),c.writeIssue)
    }
    /** Caller supplies a confirmed stream/scope; this never includes legacy
     * imported rows, rows staged but not acknowledged, or another stream. */
    fun records(from:Long,to:Long,limit:Int=120):List<SharedMinuteRecord>{
        require(from>=0 && to>from && limit in 1..1440)
        val c=dao.cursor(scope) ?:return emptyList()
        return dao.range(scope,c.streamId,from,to,limit).map{
            SharedMinuteRecord(it.rev,it.by,it.generation,it.receivedAt,SharedMinuteCodec.decode(JSONObject(it.evidence)))
        }
    }
}
