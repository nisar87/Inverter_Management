package pk.nisar.solarmaster.core

import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.util.Locale

/** Only encrypted bytes travel to the phone. The vault recovery key is never required or stored here. */
data class FinancialManifest(val installation:String,val seq:Long,val created:Long,val total:Long,val sha256:String) {
    fun json()=JSONObject().put("installation",installation).put("seq",seq).put("created",created).put("total",total).put("sha256",sha256)
    val name:String get()="finance-"+String.format(Locale.ROOT,"%013d",seq)+"-"+sha256+".smf"
    companion object{
        const val MAX_BYTES=48L*1024*1024
        val INSTALLATION=Regex("inst-[a-f0-9]{32}|origin-[a-f0-9]{16}")
        val SHA=Regex("[a-f0-9]{64}")
        fun integer(j:JSONObject,key:String,min:Long,max:Long):Long{
            val n=j.get(key) as? Number ?: error("invalid financial checkpoint number")
            val v=n.toLong();require(n.toDouble()==v.toDouble()&&v in min..max);return v
        }
        fun parse(j:JSONObject):FinancialManifest{
            val installation=j.getString("installation");require(INSTALLATION.matches(installation))
            val sha=j.getString("sha256");require(SHA.matches(sha))
            return FinancialManifest(installation,integer(j,"seq",1,9_999_999_999_999L),
                integer(j,"created",1,9_999_999_999_999L),integer(j,"total",1,MAX_BYTES),sha)
        }
    }
}
data class FinancialBackupPage(val manifest:FinancialManifest,val offset:Long,val nextOffset:Long,val chunk:String){
    companion object{
        const val CHUNK=96L*1024
        fun parse(j:JSONObject,seq:Long?,offset:Long):FinancialBackupPage{
            require(j.getString("status")=="ok")
            val m=FinancialManifest.parse(j)
            require(seq==null||m.seq==seq)
            val from=FinancialManifest.integer(j,"offset",0,m.total)
            val next=FinancialManifest.integer(j,"nextOffset",from,m.total)
            val chunk=j.getString("chunk")
            require(from==offset&&(from%CHUNK==0L||from==m.total))
            require(chunk.all{it.code in 32..126}&&chunk.length.toLong()==next-from)
            if(seq==null)require(from==0L&&next==0L&&chunk.isEmpty())
            else require(next==minOf(m.total,from+CHUNK))
            return FinancialBackupPage(m,from,next,chunk)
        }
    }
}
object FinancialBackupCopy{
    const val ROOT="SolarMaster-finance"
    private val NAME=Regex("finance-(\\d{13})-([a-f0-9]{64})\\.smf")
    /** Discard only an incomplete local chunk after a crash. The final digest checks the entire file. */
    fun resumeOffset(file:File,m:FinancialManifest):Long{
        if(!file.exists())return 0
        require(file.isFile&&file.length()<=m.total)
        val n=file.length()
        val aligned=if(n==m.total)n else n/FinancialBackupPage.CHUNK*FinancialBackupPage.CHUNK
        if(n!=aligned)RandomAccessFile(file,"rw").use{it.setLength(aligned);it.fd.sync()}
        return aligned
    }
    fun append(file:File,m:FinancialManifest,p:FinancialBackupPage){
        require(p.manifest==m&&p.offset==file.length()&&p.nextOffset==minOf(m.total,p.offset+FinancialBackupPage.CHUNK))
        val bytes=p.chunk.toByteArray(Charsets.US_ASCII)
        require(bytes.size.toLong()==p.nextOffset-p.offset)
        RandomAccessFile(file,"rw").use{it.seek(p.offset);it.write(bytes);it.fd.sync()}
    }
    /** Refuse stale or ambiguous copies. Never delete any existing off-host financial record. */
    fun store(svc:DriveService,ownInstallation:String,m:FinancialManifest,file:File,
        saved:ResumableUpload.Progress?,save:(ResumableUpload.Progress?)->Unit,valid:()->Boolean,
        sleep:(Long)->Unit={Thread.sleep(it)}):DriveFile{
        require(ownInstallation==m.installation&&FinancialManifest.INSTALLATION.matches(ownInstallation))
        require(file.isFile&&file.length()==m.total)
        val (sha,md5)=ArchiveFormat.digests(file);require(sha==m.sha256)
        fun checkAuthority(){if(!valid())throw DriveException("financial backup authority changed")}
        val guarded=object:DriveService by svc{
            override fun folder(name:String,parent:String?):String{checkAuthority();return svc.folder(name,parent)}
            override fun list(folderId:String):List<DriveFile>{checkAuthority();return svc.list(folderId)}
            override fun startUpload(name:String,parent:String,size:Long):String{checkAuthority();return svc.startUpload(name,parent,size)}
            override fun status(session:String,total:Long):UploadStatus{checkAuthority();return svc.status(session,total)}
            override fun putChunk(session:String,data:ByteArray,offset:Long,total:Long):UploadStatus{checkAuthority();return svc.putChunk(session,data,offset,total)}
            override fun download(fileId:String,out:java.io.OutputStream){checkAuthority();svc.download(fileId,out)}
            override fun delete(fileId:String)=false
        }
        val folder=guarded.folder(VaultCopy.folderName(ownInstallation),guarded.folder(ROOT,null))
        val existing=guarded.list(folder).mapNotNull{v->NAME.matchEntire(v.name)?.let{v to it.groupValues[1].toLong()}}
        if(existing.any{it.second>m.seq})throw DriveException("newer financial backup already exists")
        if(existing.any{(v,seq)->seq==m.seq&&(v.name!=m.name||v.size!=m.total||v.md5!=null&&v.md5!=md5)})
            throw DriveException("conflicting financial backup sequence")
        val result=ResumableUpload.upload(guarded,folder,m.name,FileSource(file),md5,sha,saved,
            {p->checkAuthority();save(p)},{ms->checkAuthority();sleep(ms);checkAuthority()})
        checkAuthority()
        return result
    }
}
