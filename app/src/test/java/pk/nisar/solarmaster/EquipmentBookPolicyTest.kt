package pk.nisar.solarmaster

import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*

class EquipmentBookPolicyTest {
    private val today=LocalDate.of(2026,12,9)
    private val details=EquipmentDetails("Flooded battery bank","2026-08-01","2026-08-03","2027-08-01",12300000)
    private fun record(id:String,type:EquipmentRecordKind,asset:String="asset1",date:String="2026-12-01",related:String?=null)=
        EquipmentRecord(id,asset,type,date,"Actual observation",null,related)
    @Test fun unknownDatesAndCostsStayUnknown() {
        val unknown=EquipmentDetails("Inverter",null,null,null,null)
        assertEquals(unknown,unknown.validate(today))
        assertEquals(WarrantyWindow.UNKNOWN,EquipmentBookPolicy.warranty(unknown,today))
    }
    @Test fun actualDatesAndRecordedWarrantyValidation() {
        assertEquals(details,details.validate(today))
        assertEquals(WarrantyWindow.RECORDED_FUTURE_DATE,EquipmentBookPolicy.warranty(details,today))
        assertEquals(WarrantyWindow.ENDS_TODAY,EquipmentBookPolicy.warranty(details.copy(warrantyUntil=today.toString()),today))
        assertEquals(WarrantyWindow.ENDS_SOON,EquipmentBookPolicy.warranty(details.copy(warrantyUntil=today.plusDays(30).toString()),today))
        assertEquals(WarrantyWindow.EXPIRED,EquipmentBookPolicy.warranty(details.copy(warrantyUntil=today.minusDays(1).toString()),today))
        assertTrue(runCatching{details.copy(installedOn="2026-12-10").validate(today)}.isFailure)
        assertTrue(runCatching{details.copy(installedOn="2026-07-01").validate(today)}.isFailure)
        assertTrue(runCatching{details.copy(warrantyUntil="2025-01-01").validate(today)}.isFailure)
        assertTrue(runCatching{details.copy(purchaseCost=-1).validate(today)}.isFailure)
    }
    @Test fun serviceAndRepairDoNotCloseIssue() {
        val issue=record("issue1",EquipmentRecordKind.ISSUE)
        val repair=record("repair1",EquipmentRecordKind.REPAIR,date="2026-12-02")
        assertEquals(listOf(issue),EquipmentBookPolicy.outstanding(listOf(issue,repair)))
        val closed=record("close1",EquipmentRecordKind.RESOLUTION,date="2026-12-03",related="issue1")
        EquipmentBookPolicy.validateAppend(closed,listOf(issue,repair),details,today)
        assertTrue(EquipmentBookPolicy.outstanding(listOf(issue,repair,closed)).isEmpty())
        assertTrue(runCatching{EquipmentBookPolicy.validateAppend(closed.copy(id="close2"),listOf(issue,closed),details,today)}.isFailure)
    }
    @Test fun invalidAndForeignResolutionsCannotHideIssue() {
        val issue=record("issue1",EquipmentRecordKind.ISSUE)
        val foreign=record("close1",EquipmentRecordKind.RESOLUTION,"asset2",related="issue1")
        val prior=record("close2",EquipmentRecordKind.RESOLUTION,date="2026-11-30",related="issue1")
        assertEquals(listOf(issue),EquipmentBookPolicy.outstanding(listOf(issue,foreign,prior)))
        assertTrue(runCatching{EquipmentBookPolicy.validateAppend(foreign,listOf(issue),details,today)}.isFailure)
        assertTrue(runCatching{EquipmentBookPolicy.validateAppend(prior,listOf(issue),details,today)}.isFailure)
    }
    @Test fun recordRequiresActualDateAndMeaningfulObservation() {
        val r=record("r",EquipmentRecordKind.SERVICE)
        r.validate(details,today)
        assertTrue(runCatching{r.copy(note=" ").validate(details,today)}.isFailure)
        assertTrue(runCatching{r.copy(date="2026-07-01").validate(details,today)}.isFailure)
        assertTrue(runCatching{r.copy(date="2026-12-10").validate(details,today)}.isFailure)
        assertTrue(runCatching{r.copy(relatedIssueId="issue1").validate(details,today)}.isFailure)
    }
}
