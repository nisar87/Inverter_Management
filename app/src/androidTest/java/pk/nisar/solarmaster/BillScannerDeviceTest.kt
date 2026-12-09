package pk.nisar.solarmaster

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import pk.nisar.solarmaster.data.BillScanner
import pk.nisar.solarmaster.data.BillScanSource
import java.io.File

/** Real render + bundled OCR smoke test using a synthetic, non-customer document. No network fixture. */
@RunWith(AndroidJUnit4::class)
class BillScannerDeviceTest {
    private fun draw(canvas: Canvas) {
        canvas.drawColor(Color.WHITE)
        val paint=Paint(Paint.ANTI_ALIAS_FLAG).apply { color=Color.BLACK; textSize=18f }
        fun line(x:Float,y:Float,value:String) { canvas.drawText(value,x,y,paint) }
        line(60f,55f,"ISLAMABAD ELECTRIC SUPPLY COMPANY")
        line(50f,110f,"CONSUMER DETAIL")
        line(340f,150f,"CATEGORY");line(350f,180f,"Protected")
        line(690f,110f,"READING DATE");line(870f,110f,"ISSUE DATE")
        line(695f,142f,"23 NOV 24");line(875f,142f,"24 NOV 24")
        line(35f,235f,"METER INFO")
        line(35f,270f,"METER NO");line(170f,270f,"MF")
        line(240f,270f,"PREVIOUS READING");line(460f,270f,"PRESENT READING");line(690f,270f,"UNITS")
        line(45f,303f,"TEST");line(175f,303f,"1");line(300f,303f,"5000")
        line(520f,303f,"5120");line(710f,303f,"120")
        line(35f,375f,"BILL CHARGES BREAKDOWN")
        line(35f,420f,"Grand Total");line(720f,420f,"2460")
        line(35f,500f,"BILL HISTORY")
        line(35f,540f,"MONTH");line(200f,540f,"UNITS");line(340f,540f,"BILL")
        line(35f,580f,"OCT24");line(200f,580f,"999");line(340f,580f,"9999")
    }
    private fun fixture(suffix:String):File = File.createTempFile("synthetic-bill-",suffix,
        InstrumentationRegistry.getInstrumentation().targetContext.cacheDir)

    @Test fun singlePagePdfRecognizedWithoutPrivateSource() {
        val file=fixture(".pdf")
        try {
            val pdf=PdfDocument()
            try {
                val page=pdf.startPage(PdfDocument.PageInfo.Builder(1050,720,1).create())
                draw(page.canvas); pdf.finishPage(page)
                file.outputStream().use { pdf.writeTo(it) }
            } finally { pdf.close() }
            val result=BillScanner.read(file)
            assertEquals(BillScanSource.PDF,result.source)
            assertTrue(result.draft.recognizedIesco)
            assertEquals("120",result.draft.fields["Billed units"])
            assertEquals("2460",result.draft.fields["Bill amount"])
        } finally { file.delete() }
    }

    @Test fun pngPhotoRecognized() {
        val file=fixture(".png")
        val bitmap=Bitmap.createBitmap(2100,1440,Bitmap.Config.ARGB_8888)
        try {
            val c=Canvas(bitmap); c.scale(2f,2f); draw(c)
            file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG,100,it) }
            val result=BillScanner.read(file)
            assertEquals(BillScanSource.IMAGE,result.source)
            assertTrue(result.draft.recognizedIesco)
            assertEquals("120",result.draft.fields["Billed units"])
        } finally { bitmap.recycle(); file.delete() }
    }
}
