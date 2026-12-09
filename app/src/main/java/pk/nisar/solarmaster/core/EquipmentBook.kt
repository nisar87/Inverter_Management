package pk.nisar.solarmaster.core

import java.time.LocalDate

enum class EquipmentKind(val title:String) {
    BATTERY("Battery bank"), INVERTER("Inverter"), PANELS("Solar panel array"), BREAKER("Grid breaker")
}
enum class EquipmentRecordKind(val title:String) {
    INSPECTION("Inspection"), SERVICE("Service"), REPAIR("Repair"), ISSUE("Issue found"), RESOLUTION("Issue resolved")
}
enum class WarrantyWindow { UNKNOWN, EXPIRED, ENDS_TODAY, ENDS_SOON, RECORDED_FUTURE_DATE }

/** Owner-confirmed records, not manufacturer claims or inferred purchase details. All dates optional
 * except actual service events. No automatic battery profile or protection changes. */
data class EquipmentDetails(val label:String,val purchasedOn:String?,val installedOn:String?,
    val warrantyUntil:String?,val purchaseCost:Long?) {
    fun validate(today:LocalDate):EquipmentDetails {
        require(label.isNotBlank() && label.length<=80 && label.none{it.isISOControl()}){"Enter a short equipment name."}
        val purchase=EquipmentBookPolicy.actualDate(purchasedOn,today)
        val installed=EquipmentBookPolicy.actualDate(installedOn,today)
        require(purchase==null || installed==null || purchase<=installed){"Purchase date cannot be after installation."}
        val warranty=warrantyUntil?.let{EquipmentBookPolicy.date(it)}
        require(warranty==null || (warranty<=today.plusYears(50) && (purchase==null || warranty>=purchase))){"Check the recorded warranty end date."}
        require(EquipmentBookPolicy.validCost(purchaseCost)){"Enter a valid non-negative purchase amount."}
        return this
    }
}

data class EquipmentRecord(val id:String,val assetId:String,val type:EquipmentRecordKind,
    val date:String,val note:String,val cost:Long?,val relatedIssueId:String?) {
    fun validate(details:EquipmentDetails,today:LocalDate) {
        require(id.isNotBlank() && id.length<=80 && assetId.isNotBlank() && assetId.length<=80)
        val d=EquipmentBookPolicy.actualDate(date,today) ?: error("Enter the actual record date.")
        val first=details.purchasedOn ?: details.installedOn
        require(first==null || d>=EquipmentBookPolicy.date(first)){"Record predates the registered equipment."}
        require(note.isNotBlank() && note.length<=500 && note.none{it.isISOControl() && it!='\n' && it!='\t'}){"Describe what was actually observed or completed."}
        require(EquipmentBookPolicy.validCost(cost)){"Enter a valid non-negative cost."}
        require((type==EquipmentRecordKind.RESOLUTION)==(relatedIssueId!=null)){"A resolution must identify the original issue."}
    }
}

object EquipmentBookPolicy {
    private val minDate=LocalDate.of(1900,1,1)
    fun date(s:String):LocalDate {
        val d=runCatching{LocalDate.parse(s)}.getOrNull() ?: error("Use YYYY-MM-DD for dates.")
        require(d>=minDate && d.year<=2200){"Date is outside the supported range."}
        return d
    }
    fun actualDate(s:String?,today:LocalDate):LocalDate?=s?.let{
        date(it).also{d->require(d<=today){"Actual dates cannot be in the future."}}
    }
    fun validCost(v:Long?):Boolean=v==null || v in 0..1_000_000_000_000L
    fun warranty(details:EquipmentDetails,today:LocalDate):WarrantyWindow {
        val end=details.warrantyUntil?.let{runCatching{date(it)}.getOrNull()} ?: return WarrantyWindow.UNKNOWN
        return when {
            end<today -> WarrantyWindow.EXPIRED
            end==today -> WarrantyWindow.ENDS_TODAY
            end<=today.plusDays(30) -> WarrantyWindow.ENDS_SOON
            else -> WarrantyWindow.RECORDED_FUTURE_DATE
        }
    }
    /** Only explicit, matching, later-or-same-date resolution records close an issue. Repairs and
     * inspections are separate records. Invalid/foreign resolution entries cannot hide a known issue. */
    fun outstanding(records:List<EquipmentRecord>):List<EquipmentRecord> {
        val byId=records.groupBy{it.id}
        val issues=records.filter{it.type==EquipmentRecordKind.ISSUE}
        val closed=records.filter{r->
            val issue=r.relatedIssueId?.let{byId[it]?.singleOrNull()}
            r.type==EquipmentRecordKind.RESOLUTION && byId[r.id]?.size==1 &&
                issue?.type==EquipmentRecordKind.ISSUE && issue.assetId==r.assetId &&
                runCatching{date(r.date)>=date(issue.date)}.getOrDefault(false)
        }.mapNotNull{it.relatedIssueId}.toSet()
        return issues.filter{it.id !in closed}
    }
    fun validateAppend(record:EquipmentRecord,existing:List<EquipmentRecord>,
                       details:EquipmentDetails,today:LocalDate) {
        record.validate(details,today)
        require(existing.none{it.id==record.id}){"Record already exists."}
        if(record.type==EquipmentRecordKind.RESOLUTION) {
            val issue=outstanding(existing).singleOrNull{it.id==record.relatedIssueId && it.assetId==record.assetId}
                ?: error("Issue is no longer open. Review the service history.")
            require(date(record.date)>=date(issue.date)){"Resolution cannot predate the issue."}
        }
    }
}
