package pk.nisar.solarmaster.data

import android.graphics.Bitmap
import android.util.Base64
import pk.nisar.solarmaster.core.BillIdentity
import pk.nisar.solarmaster.core.BillInput
import pk.nisar.solarmaster.core.BillScanDraft
import java.io.ByteArrayOutputStream
import java.time.LocalDate

/**
 * Asks the owner's server to read a few printed figures from the bill photo with AI. The server keeps its own small spending cap.
 * Anything wrong or missing here is not an error: the caller falls back to reading on the phone, and every value is still
 * shown to the owner as an editable draft. The photo is sent once, shrunk, and is never stored by this code.
 */
object BillAiReader {
    private const val MAX_SIDE = 1500
    private const val MAX_BYTES = 900_000

    internal fun jpeg(bitmap: Bitmap): ByteArray? {
        val scale = minOf(1.0, MAX_SIDE.toDouble() / maxOf(bitmap.width, bitmap.height))
        val small = if (scale < 1.0) Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).toInt().coerceAtLeast(1), (bitmap.height * scale).toInt().coerceAtLeast(1), true) else bitmap
        try {
            for (q in intArrayOf(80, 65, 50)) {
                val out = ByteArrayOutputStream()
                small.compress(Bitmap.CompressFormat.JPEG, q, out)
                if (out.size() in 1..MAX_BYTES) return out.toByteArray()
            }
            return null
        } finally { if (small !== bitmap) small.recycle() }
    }

    /** Turns the server's values into the same draft the on-phone reader makes. Values of the wrong shape are dropped, never fixed up. */
    internal fun draft(values: Map<String, String>): BillScanDraft? {
        val fields = linkedMapOf<String, String>()
        values["readingDate"]?.takeIf { runCatching { LocalDate.parse(it) }.isSuccess }?.let { fields["Reading date"] = it }
        fun num(key: String, label: String) { values[key]?.takeIf { BillInput.hundredths(it) != null }?.let { fields[label] = it } }
        num("billedUnits", "Billed units"); num("billAmount", "Bill amount"); num("previousReading", "Previous reading"); num("currentReading", "Current reading")
        val identity = linkedMapOf<String, String>()
        values["consumerId"]?.let { BillIdentity.normalize(BillIdentity.CONSUMER, it) }?.let { identity[BillIdentity.CONSUMER] = it }
        values["referenceNumber"]?.let { BillIdentity.normalize(BillIdentity.REFERENCE, it) }?.let { identity[BillIdentity.REFERENCE] = it }
        values["meterNumber"]?.let { BillIdentity.normalize(BillIdentity.SERIAL, it) }?.let { identity[BillIdentity.SERIAL] = it }
        if (fields.size < 3) return null
        val warnings = mutableListOf("Read by AI from your photo. Check every figure against the paper bill.")
        val prev = fields["Previous reading"]?.let(BillInput::hundredths); val curr = fields["Current reading"]?.let(BillInput::hundredths)
        val billed = fields["Billed units"]?.let(BillInput::hundredths)
        if (prev != null && curr != null && billed != null && (curr < prev || curr - prev != billed))
            warnings += "Printed readings and billed units differ. Verify the multiplier, adjustments or meter replacement."
        if (identity.size < BillIdentity.labels.size) warnings += "Verify the account identifiers or retake the photo."
        return BillScanDraft(fields, values["classification"]?.takeIf { it == "Protected" || it == "Unprotected" }, emptySet(), warnings, true, identity)
    }

    /** null = not linked, not reachable, or the AI could not read enough: use the on-phone reader instead. Runs off the main thread. */
    fun read(bitmap: Bitmap): BillScanDraft? {
        val link = DeviceLinkRepository.linkOrNull() ?: return null
        val bytes = jpeg(bitmap) ?: return null
        val r = runCatching { link.billRead(Base64.encodeToString(bytes, Base64.NO_WRAP)) }.getOrNull() ?: return null
        return if (r.ok) r.value?.let(::draft) else null
    }
}
