package pk.nisar.solarmaster.data.db

import androidx.room.*
import kotlinx.coroutines.flow.Flow
import pk.nisar.solarmaster.core.*
import java.util.concurrent.Callable

@Entity(tableName="confirmed_bill", indices=[Index(value=["meter","readingDate","revision"],unique=true)])
data class BillRecord(@PrimaryKey(autoGenerate=true) val id: Long=0, val meter: Int, val revision: Int,
    val previousId: Long?, val savedAt: Long, val provenance: String, @Embedded val details: BillDetails)

/** FINAL-05: who confirmed a bill (installation scope and controller generation) and for which billing account. */
@Entity(tableName="bill_authority")
data class BillAuthorityRow(@PrimaryKey val billId: Long, val authority: String, val accountEpoch: String?)

@Dao
interface BillAuthorityDao {
    @Insert(onConflict=OnConflictStrategy.REPLACE) fun put(row: BillAuthorityRow)
    @Query("SELECT * FROM bill_authority WHERE billId=:id") fun get(id: Long): BillAuthorityRow?
}

@Dao
interface BillDao {
    @Insert fun add(row: BillRecord): Long
    /** Shared-sync queries; no new schema. */
    @Query("SELECT * FROM confirmed_bill WHERE id > :after ORDER BY id LIMIT :limit") fun pendingAfter(after: Long, limit: Int): List<BillRecord>
    @Query("SELECT * FROM confirmed_bill WHERE meter=:meter AND readingDate=:date AND revision=:rev LIMIT 1") fun exact(meter: Int, date: String, rev: Int): BillRecord?

    @Query("SELECT * FROM confirmed_bill WHERE meter=:meter AND readingDate=:date ORDER BY revision DESC LIMIT 1")
    fun latest(meter: Int, date: String): BillRecord?

    @Query("SELECT * FROM confirmed_bill WHERE meter=:meter ORDER BY readingDate DESC, revision DESC LIMIT 1")
    fun newest(meter: Int): BillRecord?

    @Query("SELECT b.* FROM confirmed_bill b WHERE b.meter=:meter AND NOT EXISTS (SELECT 1 FROM confirmed_bill later WHERE later.meter=b.meter AND later.readingDate=b.readingDate AND later.revision>b.revision) ORDER BY b.readingDate DESC LIMIT 36")
    fun history(meter: Int): Flow<List<BillRecord>>
}

object BillRepository {
    private fun db() = History.meterDatabase() ?: error("Bill history unavailable.")

    fun history(meter: Int) = db().bills().history(meter)

    fun save(meter: Int, details: BillDetails, expectedId: Long?, imported: Boolean, now: Long=System.currentTimeMillis(), importProvenance: String?=null): Long {
        // New bills and corrections alike: one writer per installation (AUD-05, GAP-13).
        require(BillIdentityRepository.mayRecord()) { "Only the controller phone can record or correct bills for this installation." }
        require(meter in 0..1)
        require(importProvenance==null || (imported && importProvenance in setOf("confirmed_text","confirmed_pdf_ocr","confirmed_image_ocr")))
        val source=importProvenance ?: if(imported) "confirmed_text" else "confirmed_entry"
        details.validate(MeterAccounting.date(now))
        val db = db()
        return db.runInTransaction(Callable {
            val dao = db.bills()
            val old = dao.latest(meter,details.readingDate)
            if (old?.details==details) return@Callable old.id
            require(old?.id==expectedId) { "A bill already exists or has changed. Open it and review the correction." }
            val id=dao.add(BillRecord(meter=meter,revision=(old?.revision ?: 0)+1,previousId=old?.id,
                savedAt=now,provenance=source,details=details))
            // CP1-07: the authority that confirmed this bill; it is uploaded only under the same authority.
            require(BillIdentityRepository.mayRecord()){"This phone's role changed. Review the bill again on the controller phone."}
            // FINAL-05: the confirming authority and the bound account are part of the same transaction as the bill.
            db.billAuthority().put(BillAuthorityRow(id, pk.nisar.solarmaster.data.BillAuthority.current() ?: "",
                pk.nisar.solarmaster.data.BillAuthority.boundAccount(meter)))
            id
        })
    }
}
