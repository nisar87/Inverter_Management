package pk.nisar.solarmaster.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.media.ExifInterface
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import pk.nisar.solarmaster.core.BillScanDraft
import pk.nisar.solarmaster.core.BillWord
import pk.nisar.solarmaster.core.BillPhotoCrop
import pk.nisar.solarmaster.core.BillPhotoQuality
import pk.nisar.solarmaster.core.IescoBillQr
import pk.nisar.solarmaster.core.IescoBillScan
import pk.nisar.solarmaster.core.MeterAccounting
import pk.nisar.solarmaster.ui.Demo
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.math.ceil
import kotlin.math.sqrt

enum class BillScanSource(val provenance: String) {
    PDF("confirmed_pdf_ocr"), IMAGE("confirmed_image_ocr")
}
data class LocalBillScan(val source: BillScanSource, val draft: BillScanDraft)
class BillScanException(message: String) : Exception(message)

/** Explicit user-initiated scan only. The QR code on the bill is read first (exact); then the owner's server may read the photo with AI first (see BillAiReader); otherwise bundled Latin OCR on the phone.
 * The document provider supplies a content URI; the app never requests broad storage access.
 * Private temporary files are bounded and removed, and raw OCR / images never enter Store or Room.
 * ML Kit may send its own SDK diagnostic metrics. The photo goes only to the owner's own server, and only when the phone is linked to it.
 */
object BillScanner {
    const val MAX_FILE_BYTES = 20L * 1024 * 1024
    private const val MAX_SIDE = 3200
    private const val MAX_RENDER_PIXELS = 8_000_000L
    private const val MAX_INPUT_PIXELS = 80_000_000L
    private val lock = ReentrantLock()

    /** Must run off the main thread. One scan at a time prevents unbounded bitmap allocations. */
    fun scan(context: Context, uri: Uri, crop:BillPhotoCrop=BillPhotoCrop()): LocalBillScan {
        if (Demo.on) throw BillScanException("Scanning is disabled in demo mode.")
        if (uri.scheme != "content") throw BillScanException("Choose a bill using the document picker.")
        if (!lock.tryLock()) throw BillScanException("A bill scan is already in progress.")
        var temp: File? = null
        try {
            val dir=File(context.cacheDir,"bill-scan")
            if (!dir.isDirectory && !dir.mkdirs()) throw BillScanException("Temporary storage is unavailable.")
            // Clean up leftovers from interrupted process death, without touching other cache files.
            dir.listFiles()?.filter { it.isFile && it.name.startsWith("scan-") && it.name.endsWith(".tmp") }
                ?.forEach { it.delete() }
            val file=File.createTempFile("scan-", ".tmp", dir)
            temp=file
            context.contentResolver.openInputStream(uri)?.use { input ->
                file.outputStream().use { output ->
                    val buffer=ByteArray(32*1024)
                    var total=0L
                    while(true) {
                        if (Thread.currentThread().isInterrupted) throw BillScanException("Scan interrupted.")
                        val n=input.read(buffer)
                        if(n<0) break
                        if(n==0) continue
                        total+=n
                        if(total>MAX_FILE_BYTES) throw BillScanException("Choose a PDF or photo smaller than 20 MB.")
                        output.write(buffer,0,n)
                    }
                }
            } ?: throw BillScanException("The selected file could not be opened.")
            return read(file,crop)
        } catch (e: BillScanException) {
            throw e
        } catch (e: Exception) {
            // Exception details may contain private filenames/URIs; never echo or log them.
            throw BillScanException("This bill could not be read. Try a clear single-page PDF or photo.")
        } finally {
            temp?.delete()
            lock.unlock()
        }
    }

    /** Internal file adapter also used by synthetic instrumentation fixtures. */
    internal fun read(file: File,crop:BillPhotoCrop=BillPhotoCrop()): LocalBillScan {
        if(file.length() !in 1..MAX_FILE_BYTES) throw BillScanException("Choose a non-empty file smaller than 20 MB.")
        val signature=ByteArray(5)
        val bytes=FileInputStream(file).use { it.read(signature) }
        val pdf=bytes==5 && String(signature,Charsets.US_ASCII)=="%PDF-"
        if(!crop.valid || (pdf && !crop.isDefault)) throw BillScanException("Invalid photo crop.")
        val original=if(pdf) renderPdf(file) else decodeImage(file)
        val bitmap=if(crop.isDefault) original else try {
            val b=crop.bounds(original.width,original.height) ?: throw BillScanException("Crop is too small. Keep the whole bill visible.")
            Bitmap.createBitmap(original,b[0],b[1],b[2],b[3]).also{if(it!==original)original.recycle()}
        } catch(e:Exception) { original.recycle();throw e }
        val quality=if(pdf) null else runCatching{photoQuality(bitmap)}.getOrNull()
        // The QR printed on the bill is exact. When it is found, the photo reader only adds the dates and readings.
        val qr=runCatching{qrDraft(bitmap)}.getOrNull()
        if(qr==null) return readText(bitmap,pdf,quality)
        val other=runCatching{readText(bitmap,pdf,quality)}.getOrNull()?.draft
        return LocalBillScan(if(pdf) BillScanSource.PDF else BillScanSource.IMAGE,IescoBillQr.merge(qr,other))
    }

    private fun qrDraft(bitmap: Bitmap): BillScanDraft? {
        val w=bitmap.width; val h=bitmap.height
        val px=IntArray(w*h)
        bitmap.getPixels(px,0,w,0,0,w,h)
        return IescoBillQr.decode(px,w,h)?.let(IescoBillQr::parse)
    }

    private fun readText(bitmap: Bitmap,pdf: Boolean,quality: String?): LocalBillScan {
        // First choice: the owner's server reads the photo with AI. Any problem there falls through to the reader on this phone.
        run {
            val ai=runCatching{BillAiReader.read(bitmap)}.getOrNull()
            if(ai!=null) {
                bitmap.recycle()
                return LocalBillScan(if(pdf) BillScanSource.PDF else BillScanSource.IMAGE,
                    if(quality==null) ai else ai.copy(warnings=listOf(quality)+ai.warnings))
            }
        }
        val recognizer=try{TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)}catch(e:Exception){bitmap.recycle();throw e}
        var task: Task<Text>?=null
        try {
            val pending=recognizer.process(InputImage.fromBitmap(bitmap,0))
            task=pending
            val text=Tasks.await(pending,45,TimeUnit.SECONDS)
            val words=text.textBlocks.asSequence().flatMap{it.lines.asSequence()}
                .flatMap{it.elements.asSequence()}.take(3501).mapNotNull { element ->
                    val b=element.boundingBox ?: return@mapNotNull null
                    BillWord(element.text,b.left,b.top,b.right,b.bottom)
                }.toList()
            val draft=IescoBillScan.extract(words,MeterAccounting.date(System.currentTimeMillis()))
            return LocalBillScan(if(pdf) BillScanSource.PDF else BillScanSource.IMAGE,
                if(quality==null) draft else draft.copy(warnings=listOf(quality)+draft.warnings))
        } finally {
            // On timeout the native task may still be consuming the bitmap. Let its reference keep it
            // alive rather than recycling memory underneath the recognizer.
            try { recognizer.close() } finally { if(task?.isComplete != false) bitmap.recycle() }
        }
    }

    private fun renderPdf(file: File): Bitmap {
        val fd=ParcelFileDescriptor.open(file,ParcelFileDescriptor.MODE_READ_ONLY)
        val renderer=try { PdfRenderer(fd) } catch(e:Exception) { fd.close(); throw e }
        return renderer.use { pdf ->
            if(pdf.pageCount!=1) throw BillScanException("Select one single-page bill at a time.")
            pdf.openPage(0).use { page ->
                val w=page.width; val h=page.height
                if(w !in 1..20_000 || h !in 1..20_000) throw BillScanException("Unsupported PDF page dimensions.")
                val scale=minOf(MAX_SIDE.toDouble()/maxOf(w,h),sqrt(MAX_RENDER_PIXELS.toDouble()/w/h))
                val width=ceil(w*scale).toInt()
                val height=ceil(h*scale).toInt()
                if(width<500 || height<500) throw BillScanException("The PDF page is too narrow or short to scan.")
                val bitmap=Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888)
                try {
                    bitmap.eraseColor(Color.WHITE)
                    page.render(bitmap,null,null,PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                    bitmap
                } catch(e:Exception) { bitmap.recycle(); throw e }
            }
        }
    }

    /** Bounded preview of the captured file, respecting EXIF, before OCR. IO only. */
    internal fun preview(file:File):Bitmap {
        if(file.length() !in 1..MAX_FILE_BYTES) throw BillScanException("Choose a photo smaller than 20 MB.")
        return decodeImage(file,1000,1_000_000L)
    }

    private fun photoQuality(bitmap:Bitmap):String? {
        if(minOf(bitmap.width,bitmap.height)<900)
            return "The image is small for a full bill. Retake at higher resolution if digits are unclear."
        val scale=minOf(1.0,640.0/maxOf(bitmap.width,bitmap.height))
        val small=Bitmap.createScaledBitmap(bitmap,(bitmap.width*scale).toInt().coerceAtLeast(2),
            (bitmap.height*scale).toInt().coerceAtLeast(2),true)
        try {
            val pixels=IntArray(small.width*small.height)
            small.getPixels(pixels,0,small.width,0,0,small.width,small.height)
            for(i in pixels.indices) {
                val p=pixels[i]
                pixels[i]=(77*Color.red(p)+150*Color.green(p)+29*Color.blue(p))/256
            }
            return BillPhotoQuality.warning(pixels,small.width,small.height)
        } finally { if(small!==bitmap)small.recycle() }
    }

    private fun decodeImage(file:File,maxSide:Int=MAX_SIDE,maxPixels:Long=MAX_RENDER_PIXELS):Bitmap {
        val bounds=BitmapFactory.Options().apply { inJustDecodeBounds=true }
        BitmapFactory.decodeFile(file.absolutePath,bounds)
        val w=bounds.outWidth; val h=bounds.outHeight
        if(w<400 || h<400 || w.toLong()*h>MAX_INPUT_PIXELS ||
            bounds.outMimeType !in setOf("image/jpeg","image/png","image/webp","image/heif","image/heic"))
            throw BillScanException("Choose a clear JPEG, PNG, WebP or supported HEIF bill image.")
        var sample=1
        while(maxOf(w,h).toLong()/sample>maxSide || w.toLong()*h/(sample.toLong()*sample)>maxPixels)
            sample*=2
        val decoded=BitmapFactory.decodeFile(file.absolutePath,BitmapFactory.Options().apply {
            inSampleSize=sample
            inPreferredConfig=Bitmap.Config.ARGB_8888
        }) ?: throw BillScanException("The photo could not be decoded.")
        val orientation=runCatching { ExifInterface(file.absolutePath).getAttributeInt(
            ExifInterface.TAG_ORIENTATION,ExifInterface.ORIENTATION_NORMAL) }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
        val transform=Matrix()
        when(orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> transform.setScale(-1f,1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> transform.setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> transform.setScale(1f,-1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { transform.setRotate(90f); transform.postScale(-1f,1f) }
            ExifInterface.ORIENTATION_ROTATE_90 -> transform.setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> { transform.setRotate(-90f); transform.postScale(-1f,1f) }
            ExifInterface.ORIENTATION_ROTATE_270 -> transform.setRotate(-90f)
        }
        if(transform.isIdentity) return decoded
        return try {
            Bitmap.createBitmap(decoded,0,0,decoded.width,decoded.height,transform,true).also {
                if(it!==decoded) decoded.recycle()
            }
        } catch(e:Exception) { decoded.recycle(); throw e }
    }
}
