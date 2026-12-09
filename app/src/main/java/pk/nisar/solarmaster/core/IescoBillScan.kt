package pk.nisar.solarmaster.core

import java.time.LocalDate
import java.util.Locale
import kotlin.math.abs

/** OCR word positions, in image pixels. Never retain the source image, raw OCR text or account details. */
data class BillWord(val text: String, val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val x: Double get() = (left.toDouble() + right) / 2
    val y: Double get() = (top.toDouble() + bottom) / 2
    val height: Int get() = bottom - top
}

data class BillScanDraft(
    val fields: Map<String, String>,
    val classification: String?,
    val ambiguous: Set<String>,
    val warnings: List<String>,
    val recognizedIesco: Boolean,
    val identity: Map<String,String> = emptyMap()
) {
    val needsReview: Set<String> get() =
        (listOf("Reading date", "Billed units", "Bill amount").filterNot(fields::containsKey) + ambiguous).toSet()
}

/** Conservative, layout-aware extraction for the IESCO English-labelled electricity bill.
 * Values belong to their header/row, not the nearest number anywhere on the page. Never read meter
 * units from the bill-history table, classify from unit count, infer amounts from components, or
 * select a physical meter using a guessed identity. All output is an editable draft.
 */
object IescoBillScan {
    private const val MAX_WORDS = 3500
    private data class Row(val words: MutableList<BillWord>) {
        val y get() = words.map { it.y }.average()
    }
    private data class Span(val row: Int, val words: List<BillWord>, val value: String = "") {
        val left get() = words.minOf { it.left }.toDouble()
        val right get() = words.maxOf { it.right }.toDouble()
        val x get() = (left + right) / 2
        val y get() = words.map { it.y }.average()
    }
    private fun key(s: String) = s.uppercase(Locale.ROOT).replace(Regex("[^A-Z0-9]"), "")
    private val months = listOf("JAN", "FEB", "MAR", "APR", "MAY", "JUN", "JUL", "AUG", "SEP", "OCT", "NOV", "DEC")
    private val namedDate = Regex("""^(\d{1,2})[ .-]+([A-Z]{3})[ .-]+(\d{2}|\d{4})$""")
    private val numericDate = Regex("""^(\d{1,2})[/-](\d{1,2})[/-](\d{4})$""")
    private val isoDate = Regex("""^\d{4}-\d{2}-\d{2}$""")

    internal fun date(text: String, today: LocalDate): String? {
        val clean = text.trim().uppercase(Locale.ROOT)
        val parsed = runCatching {
            when {
                isoDate.matches(clean) -> LocalDate.parse(clean)
                namedDate.matches(clean) -> {
                    val (d,m,y) = namedDate.matchEntire(clean)!!.destructured
                    LocalDate.of(if (y.length==2) 2000+y.toInt() else y.toInt(), months.indexOf(m)+1,d.toInt())
                }
                numericDate.matches(clean) -> {
                    val (d,m,y) = numericDate.matchEntire(clean)!!.destructured
                    LocalDate.of(y.toInt(),m.toInt(),d.toInt())
                }
                else -> null
            }
        }.getOrNull()
        return parsed?.takeIf { it.year >= 2000 && !it.isAfter(today) }?.toString()
    }

    fun extract(input: List<BillWord>, today: LocalDate): BillScanDraft {
        fun unavailable(reason: String) = BillScanDraft(emptyMap(),null,emptySet(),listOf(reason),false)
        if (input.isEmpty() || input.size > MAX_WORDS) return unavailable("No readable bill layout. Try a clearer single-page image.")
        val words = input.filter { it.text.isNotBlank() && it.text.length<=80 &&
            it.left>=0 && it.top>=0 && it.right in (it.left+1)..100_000 &&
            it.bottom in (it.top+1)..100_000 }
        if(words.size<4) return unavailable("No readable bill layout.")
        val h = words.map { it.height }.sorted()[words.size/2].toDouble().coerceAtLeast(2.0)
        val rows = mutableListOf<Row>()
        for (word in words.sortedBy { it.y }) {
            val row = rows.lastOrNull()
            if(row!=null && abs(row.y-word.y)<=h*0.55) row.words.add(word)
            else rows.add(Row(mutableListOf(word)))
        }
        rows.forEach { it.words.sortBy(BillWord::left) }

        fun labels(vararg names: String): List<Span> {
            val patterns=names.map { it.split(' ').map(::key) }
            return rows.flatMapIndexed { index,row ->
                row.words.indices.flatMap { i -> patterns.mapNotNull { p ->
                    if(i+p.size>row.words.size) return@mapNotNull null
                    val part=row.words.subList(i,i+p.size)
                    if(part.map { key(it.text) }==p &&
                        part.zipWithNext().all { (a,b)-> b.left-a.right<=h*3 })
                        Span(index,part.toList()) else null
                } }
            }.distinctBy { Triple(it.row,it.left,it.right) }
        }
        val company=labels("ISLAMABAD ELECTRIC SUPPLY COMPANY","IESCO")
        val meterInfo=labels("METER INFO","METER INFORMATION")
        if(company.isEmpty() || meterInfo.isEmpty()) return unavailable("IESCO meter-information layout not recognized. Enter the printed values manually.")

        val collected=mutableMapOf<String,MutableSet<String>>()
        val warnings=mutableListOf<String>()
        fun add(field: String, values: List<Span>) {
            if(values.isNotEmpty()) collected.getOrPut(field){linkedSetOf()}.addAll(values.map { it.value })
        }
        fun values(rowIndex: Int, kind: String): List<Span> {
            val r=rows[rowIndex].words
            if(kind=="date") return r.indices.flatMap { i ->
                (1..3).mapNotNull { n ->
                    if(i+n>r.size) return@mapNotNull null
                    val p=r.subList(i,i+n)
                    if(p.zipWithNext().any { (a,b)->b.left-a.right>h*3 }) return@mapNotNull null
                    date(p.joinToString(" "){it.text},today)?.let { Span(rowIndex,p.toList(),it) }
                }
            }.distinctBy { Triple(it.left,it.right,it.value) }
            return r.mapIndexedNotNull { i,w ->
                val raw=w.text.trim().removePrefix("Rs.").removePrefix("Rs").removePrefix("PKR").trim()
                if(kind=="classification") {
                    val value=when(key(raw)){"PROTECTED"->"Protected";"UNPROTECTED"->"Unprotected";else->null}
                    return@mapIndexedNotNull value?.let{Span(rowIndex,listOf(w),it)}
                }
                // A tax percentage is not a rupee value, even when OCR separates the percent sign.
                if(raw.contains('%') || (r.getOrNull(i+1)?.let { it.text.trim()=="%" && it.left-w.right<=h }==true))
                    return@mapIndexedNotNull null
                val value=BillInput.hundredths(raw) ?: return@mapIndexedNotNull null
                if(kind=="unsigned" && value<0) return@mapIndexedNotNull null
                Span(rowIndex,listOf(w),BillInput.display(value))
            }
        }
        fun inColumn(row:Int,kind:String,lo:Double,hi:Double) =
            values(row,kind).filter { it.x in lo..hi }
        fun below(anchor:Span,kind:String,lo:Double,hi:Double,maxHeights:Double=4.5,beforeY:Double=Double.MAX_VALUE):List<Span> {
            return rows.indices.asSequence().filter {
                rows[it].y<beforeY && rows[it].y-anchor.y in (h*0.45)..(h*maxHeights)
            }.map { inColumn(it,kind,lo,hi) }.firstOrNull { it.isNotEmpty() }.orEmpty()
        }
        fun sameRow(anchor:Span,kind:String,right:Double=Double.MAX_VALUE) =
            values(anchor.row,kind).filter { it.left>=anchor.right-h*0.25 && it.x<=right }

        // Read account identifiers only below their own labels and inside the current account/meter
        // column. Keep leading zeroes and prefixes; no O/0 or I/1 correction, barcode guessing or fuzzy matching.
        fun identityBelow(a:Span,label:String,lo:Double,hi:Double,beforeY:Double):List<Span> {
            val candidates=rows.indices.filter{
                rows[it].y<a.y+h*3.6 && rows[it].y>a.y+h*0.45 && rows[it].y<beforeY
            }.flatMap { index ->
                val groups=mutableListOf<MutableList<BillWord>>()
                for(w in rows[index].words.filter{it.left>=lo && it.right<=hi}) {
                    val last=groups.lastOrNull()
                    if(last!=null && w.left-last.last().right<=h*2.5) last.add(w)
                    else groups.add(mutableListOf(w))
                }
                groups.mapNotNull{g->
                    BillIdentity.normalize(label,g.joinToString(" "){it.text})?.let{Span(index,g,it)}
                }
            }
            return candidates.distinctBy{it.value}
        }
        val meterSectionY=meterInfo.minOf{it.y}
        val consumerLabels=labels("CONSUMER ID")
        val referenceLabels=labels("REFERENCE NO","REFERENCE NUMBER")
        for(a in referenceLabels.filter{it.y<meterSectionY}) {
            val right=labels("TRANSFORMER").filter{abs(it.y-a.y)<=h && it.left>a.left}.minOfOrNull{it.left} ?: a.left+h*35
            val next=consumerLabels.filter{it.y>a.y && abs(it.left-a.left)<=h*5}.minOfOrNull{it.y} ?: meterSectionY
            add(BillIdentity.REFERENCE,identityBelow(a,BillIdentity.REFERENCE,a.left-h*2,right-h*0.2,next))
        }
        for(a in consumerLabels.filter{it.y<meterSectionY}) {
            val right=labels("FEEDER").filter{abs(it.y-a.y)<=h && it.left>a.left}.minOfOrNull{it.left} ?: a.left+h*30
            val next=labels("NAME","NAME ADDRESS").filter{it.y>a.y && abs(it.left-a.left)<=h*5}.minOfOrNull{it.y} ?: meterSectionY
            add(BillIdentity.CONSUMER,identityBelow(a,BillIdentity.CONSUMER,a.left-h*2,right-h*0.2,next))
        }
        for(a in labels("METER NO","METER NUMBER").filter{m->meterInfo.any{m.y-it.y in 0.0..h*9}}) {
            val mf=labels("MF").filter{abs(it.y-a.y)<=h && it.left>a.left}.minOfOrNull{it.left} ?: continue
            add(BillIdentity.SERIAL,identityBelow(a,BillIdentity.SERIAL,a.left-h*2,mf-h*0.2,a.y+h*3.1))
        }

        // The reading and issue dates are adjacent; never use the due date or the bill-history month.
        for(a in labels("READING DATE")) {
            val issue=labels("ISSUE DATE").filter { abs(it.y-a.y)<=h && it.x>a.x }.minByOrNull { it.x }
            val hi=issue?.let { (it.x+a.x)/2 } ?: a.right+h*5
            val lo=a.left-h*3
            val due=labels("DUE DATE").filter { it.y>a.y && it.x in lo..(hi+h*6) }.minOfOrNull { it.y }
            val inline=sameRow(a,"date",hi)
            add("Reading date",if(inline.isNotEmpty()) inline else below(a,"date",lo,hi,3.6,due ?: Double.MAX_VALUE))
        }

        // Category on the current bill, not a tariff category or a guess from monthly units.
        for(a in labels("CATEGORY")) {
            val prior=rows[a.row].words.lastOrNull { it.right<=a.left }
            if(prior!=null && key(prior.text)=="TARIFF" && a.left-prior.right<h*3) continue
            val next=labels("SAN LOAD","SANLOAD").filter{abs(it.y-a.y)<=h && it.x>a.x}.minByOrNull{it.x}
            val hi=next?.let{(it.x+a.x)/2} ?: a.right+h*8
            val inline=sameRow(a,"classification",hi)
            add("Classification",if(inline.isNotEmpty()) inline else below(a,"classification",a.left-h*2,hi))
        }

        // A complete header triplet in the current meter section anchors the three data columns.
        // Do not use the repeated UNITS label in the historical table.
        val previous=labels("PREVIOUS READING")
        val present=labels("PRESENT READING","CURRENT READING")
        val units=labels("UNITS")
        for(p in previous) {
            if(meterInfo.none { p.y-it.y in 0.0..(h*9) }) continue
            val c=present.filter{it.x>p.x && abs(it.y-p.y)<=h}.minByOrNull{it.x} ?: continue
            val u=units.filter{it.x>c.x && abs(it.y-p.y)<=h}.minByOrNull{it.x} ?: continue
            val left=p.x-(c.x-p.x)*0.5
            val middle=(p.x+c.x)/2
            val next=(c.x+u.x)/2
            val right=u.x+(u.x-c.x)*0.85
            // Some IESCO layouts align the units number slightly higher than the other readings.
            // Resolve each column independently, but only in the immediate data row below its header.
            add("Previous reading",below(p,"unsigned",left,middle-0.01,3.0))
            add("Current reading",below(c,"unsigned",middle,next-0.01,3.0))
            add("Billed units",below(u,"unsigned",next,right,3.0))
        }

        // Only the explicit current total or payable-within-due-date amount. Do not use payment,
        // late-payment or past-bill amounts, or sum taxes/subsidies to invent a total.
        for(a in labels("GRAND TOTAL")) add("Bill amount",sameRow(a,"unsigned"))
        val historyStart=labels("BILL HISTORY").minOfOrNull{it.y} ?: Double.MAX_VALUE
        for(a in labels("PAYABLE WITHIN DUE DATE","AMOUNT PAYABLE WITHIN DUE DATE","PAYABLE WITHIN").filter{it.y<historyStart}) {
            val paid=labels("AMOUNT PAID").filter{abs(it.y-a.y)<=h*2 && it.x>a.x}.minByOrNull{it.x}
            val hi=paid?.let{(it.x+a.x)/2} ?: a.right+h*10
            val inline=sameRow(a,"unsigned",hi)
            // A receipt footer can have amounts to its right. Multiple different values remain ambiguous.
            if(inline.isNotEmpty()) add("Bill amount",inline)
            else {
                val near=below(a,"unsigned",a.left-h*2,hi,4.5)
                // In paid layout the amount under the left-hand label is distinct from amount paid.
                if(near.size==1) add("Bill amount",near)
            }
        }

        // The left charges column ends where the right arrears column begins.
        // Match named charge rows only; optional components remain unknown if layout/values conflict.
        val arrears=labels("ARREARS").firstOrNull()
        for((field,names) in listOf("Taxes" to arrayOf("TAXES"),"Subsidy" to arrayOf("SUBSIDIES","SUBSIDY"),
            "FPA" to arrayOf("TOTAL FPA"),"Fees" to arrayOf("FEES","TOTAL FEES"))) {
            for(a in labels(*names)) {
                val right=if(field!="FPA" && arrears!=null && arrears.x>a.x) arrears.left-h*0.2 else Double.MAX_VALUE
                add(field,sameRow(a,"signed",right))
            }
        }

        val ambiguous=collected.filterValues{it.size>1}.keys.toSet()
        val selected=collected.mapNotNull{(k,v)->v.singleOrNull()?.let{k to it}}.toMap()
        val fields=selected.filterKeys{it!="Classification" && it !in BillIdentity.labels}
        val identity=selected.filterKeys{it in BillIdentity.labels}
        if(ambiguous.isNotEmpty()) warnings+="Conflicting values were left blank for manual review."
        val prev=fields["Previous reading"]?.let(BillInput::hundredths)
        val curr=fields["Current reading"]?.let(BillInput::hundredths)
        val billed=fields["Billed units"]?.let(BillInput::hundredths)
        if(prev!=null && curr!=null && billed!=null && (curr<prev || curr-prev!=billed))
            warnings+="Printed readings and billed units differ. Verify the multiplier, adjustments or meter replacement."
        if(listOf("Reading date","Billed units","Bill amount").any{it !in fields})
            warnings+="Some required fields could not be read. Enter them from the original bill."
        if(selected["Classification"]==null) warnings+="Confirm the printed protected/unprotected category."
        if(identity.size<BillIdentity.labels.size) warnings+="Verify the account identifiers or retake the photo."
        return BillScanDraft(fields,selected["Classification"],ambiguous,warnings,true,identity)
    }
}
