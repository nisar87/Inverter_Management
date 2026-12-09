package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*
import java.time.LocalDate

/** Synthetic, non-customer fixtures matching the visible table structure, not private bill records. */
class IescoBillScanTest {
    private val today=LocalDate.of(2026,12,9)
    private fun bill(paid:Boolean=false, conflictingTotal:Boolean=false):List<BillWord> {
        val out=mutableListOf<BillWord>()
        fun line(x:Int,y:Int,text:String) {
            var left=x
            text.split(" ").forEach { token ->
                val w=token.length*6
                out+=BillWord(token,left,y,left+w,y+12)
                left+=w+4
            }
        }
        line(250,20,"ISLAMABAD ELECTRIC SUPPLY COMPANY")
        line(30,90,"CONSUMER DETAIL")
        line(300,110,"CATEGORY");line(430,110,"SAN LOAD")
        line(310,130,if(paid)"Unprotected" else "Protected");line(450,130,"1")
        line(650,90,"READING DATE");line(810,90,"ISSUE DATE")
        line(655,110,"23 NOV 26");line(815,110,"24 NOV 26")
        line(750,140,"DUE DATE");line(750,158,"09 DEC 26")
        line(650,185,"PAYABLE WITHIN");line(650,199,"DUE DATE")
        if(paid){line(810,185,"AMOUNT PAID");line(825,205,"2,460")}
        line(670,218,if(conflictingTotal)"2,999" else "2,460")
        line(30,250,"METER INFO")
        line(32,272,"METER NO");line(165,272,"MF");line(235,272,"PREVIOUS READING")
        line(375,272,"PRESENT READING");line(540,272,"UNITS")
        line(50,290,"S-P");line(95,290,"777777");line(165,290,"1")
        line(260,290,"10000");line(410,290,"10120");line(560,290,"120")
        line(30,360,"BILL CHARGES BREAKDOWN")
        line(30,385,"Total Electricity Charges");line(340,385,"3000");line(390,385,"Arrears");line(590,385,"0")
        line(30,405,"Subsidies");line(340,405,"800")
        line(30,425,"Taxes 12.5 %");line(340,425,"260");line(390,425,"W.E Credit");line(590,425,"0")
        line(390,450,"Total FPA");line(590,450,"-80")
        line(30,500,"Grand Total");line(580,500,"2460")
        line(30,600,"BILL HISTORY");line(50,620,"MONTH");line(150,620,"UNITS");line(250,620,"BILL")
        line(50,640,"OCT26");line(150,640,"999");line(250,640,"9999")
        return out
    }

    @Test fun extractsExactIdentityFromCurrentSectionsOnly() {
        val words=bill().toMutableList()
        fun line(x:Int,y:Int,t:String) {
            var left=x
            t.split(" ").forEach{v->
                val w=v.length*6
                words+=BillWord(v,left,y,left+w,y+12)
                left+=w+4
            }
        }
        line(30,110,"REFERENCE NO");line(30,130,"01 00200 0300004")
        line(30,150,"CONSUMER ID");line(30,170,"0001234567")
        line(185,110,"TRANSFORMER");line(185,150,"FEEDER")
        val r=IescoBillScan.extract(words,today)
        assertEquals("01002000300004",r.identity[BillIdentity.REFERENCE])
        assertEquals("0001234567",r.identity[BillIdentity.CONSUMER])
        assertEquals("SP777777",r.identity[BillIdentity.SERIAL])
        assertNotNull(BillIdentity.key(r.identity))
        assertFalse(r.fields.keys.any{it in BillIdentity.labels})
    }

    @Test fun currentBillNotHistoryOrLatePayment() {
        val r=IescoBillScan.extract(bill(),today)
        assertTrue(r.recognizedIesco)
        assertEquals("2026-11-23",r.fields["Reading date"])
        assertEquals("120",r.fields["Billed units"])
        assertEquals("10000",r.fields["Previous reading"])
        assertEquals("10120",r.fields["Current reading"])
        assertEquals("2460",r.fields["Bill amount"])
        assertEquals("Protected",r.classification)
        assertEquals("260",r.fields["Taxes"])
        assertEquals("800",r.fields["Subsidy"])
        assertEquals("-80",r.fields["FPA"])
        assertTrue(r.needsReview.isEmpty())
        assertFalse(r.fields.values.contains("777777"))
        assertNull(r.fields["Fees"])
    }

    @Test fun paidBillAndProtectedCategoryDoNotConfuse() {
        val r=IescoBillScan.extract(bill(paid=true),today)
        assertEquals("Unprotected",r.classification)
        assertEquals("2460",r.fields["Bill amount"])
    }

    @Test fun conflictingPayableIsNotSilentlySelected() {
        val r=IescoBillScan.extract(bill(conflictingTotal=true),today)
        assertNull(r.fields["Bill amount"])
        assertTrue("Bill amount" in r.ambiguous)
    }

    @Test fun staggeredMeterValuesStillBelongToTheirOwnColumns() {
        val words=bill().map { w ->
            if(w.top==290 && w.text in setOf("10000","10120")) w.copy(top=w.top+10,bottom=w.bottom+10) else w
        }
        val r=IescoBillScan.extract(words,today)
        assertEquals("10000",r.fields["Previous reading"])
        assertEquals("10120",r.fields["Current reading"])
        assertEquals("120",r.fields["Billed units"])
    }

    @Test fun unreadableReadingDateIsNotReplacedByTheDueDate() {
        val words=bill().filterNot{it.top==110 && it.left in 650..800}.map{
            if(it.top in setOf(140,158)) {
                val shift=if(it.top==140)24 else 34
                it.copy(left=it.left-70,right=it.right-70,top=it.top-shift,bottom=it.bottom-shift)
            } else it
        }
        val r=IescoBillScan.extract(words,today)
        assertNull(r.fields["Reading date"])
    }

    @Test fun missingCurrentUnitsAreNotInferredFromReadingsOrHistory() {
        val points=bill().filterNot{it.top==290 && it.text=="120"}
        val r=IescoBillScan.extract(points,today)
        assertNull(r.fields["Billed units"])
        assertTrue("Billed units" in r.needsReview)
        assertEquals("10120",r.fields["Current reading"])
    }

    @Test fun invalidOrFutureDatesAndUnknownLayoutAreRefused() {
        assertEquals("2024-02-29",IescoBillScan.date("29 FEB 24",today))
        assertEquals("2026-11-23",IescoBillScan.date("23/11/2026",today))
        assertNull(IescoBillScan.date("31 FEB 26",today))
        assertNull(IescoBillScan.date("10 DEC 26",today))
        assertNull(IescoBillScan.date("NOV 26",today))
        assertFalse(IescoBillScan.extract(emptyList(),today).recognizedIesco)
        assertFalse(IescoBillScan.extract(bill().filterNot{it.top==20},today).recognizedIesco)
    }

    @Test fun noClassificationInferredFromUnitsAndDifferenceOnlyWarns() {
        val words=bill().filterNot{it.text=="Protected"}.map {
            if(it.top==290 && it.text=="120") it.copy(text="140") else it
        }
        val r=IescoBillScan.extract(words,today)
        assertNull(r.classification)
        assertEquals("140",r.fields["Billed units"])
        assertTrue(r.warnings.any{it.contains("readings and billed units differ")})
    }
}
