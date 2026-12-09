package pk.nisar.solarmaster.data

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File

/** Full-resolution camera output in app-private cache, using temporary URI access.
 * Never use a provider-supplied filename as a path. Interrupted captures are swept later. */
object BillCameraFiles {
    private val namePattern=Regex("bill-[A-Za-z0-9_-]{5,80}\\.jpg")
    private fun dir(context:Context)=File(context.cacheDir,"bill-capture")
    fun create(context:Context):String {
        val d=dir(context)
        check(d.isDirectory || d.mkdirs()){"Photo storage unavailable"}
        val now=System.currentTimeMillis()
        d.listFiles()?.filter{it.isFile && namePattern.matches(it.name) &&
            now-it.lastModified()>24*3600_000L}?.forEach{it.delete()}
        return File.createTempFile("bill-",".jpg",d).name
    }
    fun file(context:Context,name:String?):File? {
        if(name==null || !namePattern.matches(name)) return null
        val d=dir(context)
        val f=File(d,name)
        return f.takeIf{it.canonicalFile.parentFile==d.canonicalFile && it.isFile}
    }
    fun uri(context:Context,name:String):Uri=FileProvider.getUriForFile(context,
        context.packageName+".files",file(context,name) ?: error("Photo unavailable"))
    fun delete(context:Context,name:String?) {
        runCatching {
            val f=file(context,name) ?: return
            val uri=FileProvider.getUriForFile(context,context.packageName+".files",f)
            runCatching{context.revokeUriPermission(uri,android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION)}
            f.delete()
        }
    }
}
