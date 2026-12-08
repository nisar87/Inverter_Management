package pk.nisar.solarmaster.core

import java.math.BigDecimal
import java.time.LocalDate

/** Decimal units and currency are kept as hundredths. Unknown components remain null. */
data class BillDetails(val readingDate: String, val units: Long, val amount: Long,
    val previous: Long?, val current: Long?, val classification: String, val fpa: Long?,
    val taxes: Long?, val fees: Long?, val subsidy: Long?) {
    fun validate(today: LocalDate) {
        require(LocalDate.parse(readingDate) <= today) { "Reading date is in the future." }
        require(units >= 0 && listOfNotNull(previous,current).all { it >= 0 })
        require(classification in setOf("Unknown","Protected","Unprotected"))
    }
}

object BillInput {
    val labels = listOf("Reading date","Billed units","Bill amount","Previous reading","Current reading","FPA","Taxes","Fees","Subsidy")
    private val aliases = mapOf("units consumed" to "Billed units","total units" to "Billed units",
        "amount payable within due date" to "Bill amount","present reading" to "Current reading")
    private val decimal = Regex("""-?(?:\d{1,12}|\d{1,3}(?:,\d{3}){1,3})(?:\.\d{1,2})?""")

    fun hundredths(text: String): Long? {
        val input = text.trim().removePrefix("PKR").trim()
        return if (decimal.matches(input)) BigDecimal(input.replace(",","")).movePointRight(2).longValueExact() else null
    }

    /** Read explicitly labelled lines only. Conflicting candidates require manual entry. */
    fun extract(text: String): Map<String,String> {
        require(text.length <= 65536) { "Paste up to 64 KB of bill text." }
        val keys = labels.associateBy { it.lowercase() } + aliases
        val matches = mutableMapOf<String,MutableSet<String>>()
        for (line in text.lineSequence()) {
            val key = keys[line.substringBefore(':').trim().lowercase()] ?: continue
            val value = line.substringAfter(':',"").trim()
            if (value.isEmpty() || value.length > 32) continue
            val valid = if (key=="Reading date") runCatching { LocalDate.parse(value) }.isSuccess else hundredths(value)!=null
            if (valid) matches.getOrPut(key) { mutableSetOf() }.add(value)
        }
        return matches.mapNotNull { (k,v) -> v.singleOrNull()?.let { k to it } }.toMap()
    }

    fun review(fields: Map<String,String>, classification: String, today: LocalDate): BillDetails {
        fun number(label: String, required: Boolean=false): Long? {
            val value = fields[label].orEmpty().trim()
            if (!required && value.isEmpty()) return null
            return hundredths(value) ?: error("Enter a valid number for $label.")
        }
        val date = runCatching { LocalDate.parse(fields["Reading date"].orEmpty().trim()) }.getOrNull()
            ?: error("Use YYYY-MM-DD for the reading date.")
        return BillDetails(date.toString(),number("Billed units",true)!!,number("Bill amount",true)!!,
            number("Previous reading"),number("Current reading"),classification,number("FPA"),number("Taxes"),
            number("Fees"),number("Subsidy")).also { it.validate(today) }
    }

    fun display(raw: Long): String = BigDecimal.valueOf(raw,2).stripTrailingZeros().toPlainString()
}
