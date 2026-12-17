package pk.nisar.solarmaster.core

import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer
import java.math.BigDecimal

/**
 * The QR code printed on the IESCO bill is plain text: consumer and reference number, the units, and the three charge
 * blocks with their totals. It is exact, so it beats reading digits from a photo. It does NOT hold the reading date or
 * the meter readings, so those still come from the photo reader. Nothing here keeps the text or the numbers.
 */
object IescoBillQr {
    private val header = Regex("""-+\s*([A-Z. ]+?)\s*=\s*(\d{1,9}(?:\.\d{1,2})?)\s*-+""")

    /** Finds a QR in plain grey/colour pixels (ARGB ints). Returns its text, or null. */
    fun decode(pixels: IntArray, width: Int, height: Int): String? {
        if (width < 21 || height < 21 || pixels.size < width * height) return null
        val source = RGBLuminanceSource(width, height, pixels)
        val hints = mapOf(DecodeHintType.TRY_HARDER to true, DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE))
        for (binarizer in listOf({ HybridBinarizer(source) }, { GlobalHistogramBinarizer(source) })) {
            val text = runCatching { MultiFormatReader().decode(BinaryBitmap(binarizer()), hints).text }.getOrNull()
            if (text != null) return text
        }
        return null
    }

    /** null when the text is not an IESCO bill QR. */
    fun parse(text: String): BillScanDraft? {
        if (text.length > 4000) return null
        val pairs = HashMap<String, String>()
        val totals = HashMap<String, BigDecimal>()
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            header.find(line)?.let { totals[it.groupValues[1].trim().uppercase()] = BigDecimal(it.groupValues[2]) }
            if (line.startsWith("-")) continue
            val i = line.indexOf(':')
            if (i > 0) pairs.putIfAbsent(line.substring(0, i).trim().uppercase(), line.substring(i + 1).trim())
        }
        val units = pairs["UNITS"]?.takeIf { it.matches(Regex("""\d{1,6}""")) } ?: return null
        val consumer = BillIdentity.normalize(BillIdentity.CONSUMER, pairs["CONSUMER ID"].orEmpty()) ?: return null
        val energy = totals["ENERGY DETAILS"] ?: return null
        val taxes = totals["TAXES"] ?: BigDecimal.ZERO
        val fpa = totals["FPA DETAILS"] ?: BigDecimal.ZERO
        val fields = linkedMapOf("Billed units" to units, "Bill amount" to energy.add(taxes).add(fpa).setScale(2).toPlainString())
        val identity = linkedMapOf(BillIdentity.CONSUMER to consumer)
        BillIdentity.normalize(BillIdentity.REFERENCE, pairs["REF NO"].orEmpty())?.let { identity[BillIdentity.REFERENCE] = it }
        return BillScanDraft(fields, null, setOf("Bill amount"), listOf(
            "Units and account numbers were read from the bill's QR code, so they are exact.",
            "The amount is the QR's three totals added up. Check it against 'payable within due date' on the paper bill.",
            "The QR has no reading date or meter readings. Fill those in from the paper bill."), true, identity)
    }

    /** QR figures win. The photo/OCR draft (may be null) only adds what the QR does not have, such as the dates and readings. */
    fun merge(qr: BillScanDraft, other: BillScanDraft?): BillScanDraft {
        if (other == null) return qr
        val warnings = mutableListOf<String>()
        val photoUnits = other.fields["Billed units"]
        if (photoUnits != null && photoUnits != qr.fields["Billed units"]) warnings += "The photo reading of units ($photoUnits) differs from the QR. The QR value is used."
        val fields = other.fields + qr.fields
        return BillScanDraft(fields, other.classification, qr.ambiguous + other.ambiguous.filterNot { it == "Billed units" || it == "Bill amount" },
            qr.warnings.take(2) + warnings + other.warnings.filterNot { it.startsWith("Verify the account identifiers") }, true, other.identity + qr.identity)
    }
}
