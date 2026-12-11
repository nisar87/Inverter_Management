package pk.nisar.solarmaster.data

import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import pk.nisar.solarmaster.core.*
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Off-host copies use the already-authorized Drive service; no account authorization or provider call here.
 * Run independently of the experience/authority workers, with at most four download pages per minute.
 * Staging contains only encrypted envelopes. A partial file is not a completed backup. */
object FinancialBackupRepository{
    data class Status(val installation:String="",val verifiedAt:Long=0,val capturedAt:Long=0,val problem:String?=null)
    val status=MutableStateFlow(Status())
    private val worker=Executors.newSingleThreadExecutor()
    private val queued=AtomicBoolean(false)
    private const val INTERVAL=6*60*60_000L
    fun tick(){
        val campaign=DeviceLinkRepository.currentAiStatus()?.intensive ?:return
        if(campaign.campaignId==null||campaign.state=="reconciliation_required"||
            !DeviceLinkRepository.member||!DeviceLinkRepository.mayDecide())return
        val session=DeviceLinkRepository.liveSession() ?:return
        val installation=DeviceLinkRepository.installationScope()
        if(!FinancialManifest.INSTALLATION.matches(installation))return
        val generation=DeviceLinkRepository.state.value.status?.generation ?:return
        if(!queued.compareAndSet(false,true))return
        worker.execute{
            fun valid()=session.current()&&DeviceLinkRepository.member&&DeviceLinkRepository.mayDecide()&&
                DeviceLinkRepository.installationScope()==installation&&DeviceLinkRepository.state.value.status?.generation==generation
            val prefix="financial_backup_"+installation+"_"
            fun show(problem:String?=null){
                if(valid())status.value=Status(installation,Store.l(prefix+"verified",0),Store.l(prefix+"captured",0),problem)
            }
            try{
                if(!valid())return@execute
                val now=System.currentTimeMillis()
                val last=Store.l(prefix+"verified",0)
                val final=campaign.state=="complete"
                val pending=runCatching{FinancialManifest.parse(JSONObject(Store.s(prefix+"pending","")))}.getOrNull()
                    ?.takeIf{it.installation==installation}
                show()
                if(pending==null&&last>0&&now-last in 0 until INTERVAL&&(!final||Store.s(prefix+"final","")==campaign.campaignId))return@execute
                val svc=ArchiveRepository.service() ?:run{show("Connect Google Drive to keep encrypted financial backups.");return@execute}
                if(!valid())return@execute
                val dir=ArchiveRepository.cacheDir()?.let{File(it,"financial-"+VaultCopy.folderName(installation))} ?:run{show("Backup storage is unavailable.");return@execute}
                if(!dir.exists()&&!dir.mkdirs()){show("Backup storage is unavailable.");return@execute}
                val manifest=pending ?:run{
                    val r=session.link.financialBackup()
                    val m=r.value?.takeIf{r.ok}?.manifest ?:run{show("Encrypted financial checkpoint unavailable.");return@execute}
                    if(!valid()||m.installation!=installation)return@execute
                    Store.quiet(prefix+"pending_final",if(final)campaign.campaignId?:"" else "")
                    Store.quiet(prefix+"pending",m.json().toString())
                    m
                }
                val file=File(dir,manifest.name+".partial")
                // Only remove stale encrypted staging files in this installation's private cache.
                dir.listFiles()?.filter{it.name.endsWith(".smf.partial")&&it!=file}?.forEach{if(valid())it.delete()}
                var offset=FinancialBackupCopy.resumeOffset(file,manifest)
                repeat(4){
                    if(offset>=manifest.total)return@repeat
                    if(!valid())return@execute
                    val r=session.link.financialBackup(manifest.seq,offset)
                    val p=r.value?.takeIf{r.ok} ?:run{
                        if(r.code==409&&valid()){
                            Store.quiet(prefix+"pending","");Store.quiet(prefix+"pending_final","")
                            Store.secureSet(prefix+"upload","")
                            file.delete()
                        }
                        show("Financial checkpoint download will retry.");return@execute
                    }
                    if(!valid())return@execute
                    FinancialBackupCopy.append(file,manifest,p);offset=p.nextOffset
                }
                if(offset!=manifest.total){show("Encrypted financial backup downloading.");return@execute}
                // A corrupt local copy cannot trap subsequent attempts forever.
                if(ArchiveFormat.digests(file).first!=manifest.sha256){
                    if(valid()){file.delete();Store.secureSet(prefix+"upload","")}
                    show("Financial backup checksum mismatch; download will retry.");return@execute
                }
                val saved=runCatching{JSONObject(Store.secureGet(prefix+"upload")).let{
                    ResumableUpload.Progress(it.getString("name"),it.optString("session").ifEmpty{null},it.getLong("offset"),it.getLong("total"))
                }}.getOrNull()
                // The upload-session URL is private; do not write it to ordinary preferences or logs.
                FinancialBackupCopy.store(svc,installation,manifest,file,saved,{p->
                    check(Store.secureSet(prefix+"upload",p?.let{JSONObject().put("name",it.name)
                        .put("session",it.session?:"").put("offset",it.offset).put("total",it.total).toString() }?:""))
                },::valid)
                if(!valid())return@execute
                Store.quiet(prefix+"verified",System.currentTimeMillis())
                Store.quiet(prefix+"captured",manifest.created)
                // If completion happened while an older active snapshot was downloading, request another
                // manifest on the next tick. Only a snapshot requested in terminal state counts as final.
                val requestedFinal=Store.s(prefix+"pending_final","")
                if(requestedFinal==campaign.campaignId&&final)Store.quiet(prefix+"final",requestedFinal)
                Store.quiet(prefix+"pending","");Store.quiet(prefix+"pending_final","")
                file.delete();show()
            }catch(_:Exception){show("Financial backup pending; local electrical control is unchanged.")}
            finally{queued.set(false)}
        }
    }
}
