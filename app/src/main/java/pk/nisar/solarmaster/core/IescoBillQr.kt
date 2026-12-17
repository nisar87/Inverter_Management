package pk.nisar.solarmaster.core

import java.math.BigDecimal

/**
 * The QR code printed on the IESCO bill is plain text: consumer and reference number, the units, and the three charge
 * blocks with their totals. It is exact, so no photo or AI is needed. It does NOT hold the reading date, the meter readings or the meter number. Nothing here keeps the text or the numbers.
 */
object IescoBillQr {
    private val header = Regex("""-+\s*([A-Z. ]+?)\s*=\s*(\d{1,9}(?:\.\d{1,2})?)\s*-+""")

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
            "The QR has no reading date or meter readings. Today's date is filled in as the reading date. Change it if the bill is older."), true, identity)
    }
}
