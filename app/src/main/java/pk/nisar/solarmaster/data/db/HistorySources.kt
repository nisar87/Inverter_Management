package pk.nisar.solarmaster.data.db

import androidx.room.*
import pk.nisar.solarmaster.core.Continuity
import pk.nisar.solarmaster.core.HistoryIdentity
import pk.nisar.solarmaster.core.HistorySource
import pk.nisar.solarmaster.core.SourceOrigin
import pk.nisar.solarmaster.data.Store

/** See [HistorySource]. [credentialRef] is a local salted digest; it never leaves the phone and cannot recover the credential. */
@Entity(tableName = "history_source")
data class HistorySourceRow(@PrimaryKey val sourceKey: String, val kind: String, val origin: String, val createdAt: Long,
    val credentialRef: String?, val equipmentEpoch: Long, val continuity: String, val note: String) {
    fun model() = HistorySource(sourceKey, kind, runCatching { SourceOrigin.valueOf(origin.uppercase()) }.getOrDefault(SourceOrigin.LEGACY),
        equipmentEpoch, runCatching { Continuity.valueOf(continuity) }.getOrDefault(Continuity.UNVERIFIED), credentialRef)
}

@Dao
interface HistorySourceDao {
    @Query("SELECT * FROM history_source") fun all(): List<HistorySourceRow>
    @Insert(onConflict = OnConflictStrategy.ABORT) fun add(row: HistorySourceRow)
    /** Only sources recorded in the current equipment epoch can be confirmed; a recorded replacement is never undone this way. */
    @Query("UPDATE history_source SET continuity='VERIFIED', note=:note WHERE sourceKey IN (:keys) AND kind=:kind AND equipmentEpoch=:epoch")
    fun confirm(keys: List<String>, kind: String, epoch: Long, note: String): Int
    @Query("UPDATE history_source SET note=:note WHERE sourceKey=:key") fun note(key: String, note: String): Int
}

/**
 * The registry of history sources and the owner's two decisions: "these readings came from my current equipment" and
 * "this equipment was replaced". Nothing here guesses continuity.
 */
object HistorySources {
    private fun epochKey(kind: String) = "history_epoch_$kind"
    private fun currentKey(kind: String) = "history_source_$kind"

    fun epoch(kind: String): Long = Store.l(epochKey(kind), 1).coerceAtLeast(1)

    /**
     * Follows the installation's equipment identity (CP1-04): when it differs from the one this phone's epoch was bound to, the next
     * local epoch begins and the live pointer is cleared, so nothing recorded for earlier equipment can count for the new one. An
     * unknown identity changes nothing. Recoverable: it is re-evaluated on every call.
     */
    @Synchronized fun syncEpoch(kind: String): Long {
        val eq = pk.nisar.solarmaster.data.EquipmentIdentity.current(kind) ?: return epoch(kind)
        val bound = Store.s("history_epoch_eq_$kind", "")
        if (bound != eq) {
            if (bound.isNotEmpty()) { Store.quiet(epochKey(kind), epoch(kind) + 1); Store.quiet(currentKey(kind), "") }
            Store.quiet("history_epoch_eq_$kind", eq)
            // Every model, forecast and audit derived from earlier equipment is rebuilt (CP1-04).
            if (bound.isNotEmpty()) Store.newLoadGeneration()
        }
        return epoch(kind)
    }

    /** A local salted digest of the identifier the readings are fetched with. Local only; never logged or shared. */
    fun credentialRef(kind: String): String {
        var salt = Store.s("history_ref_salt", "")
        if (salt.isEmpty()) { salt = java.util.UUID.randomUUID().toString(); Store.quiet("history_ref_salt", salt) }
        val id = if (kind == HistoryIdentity.BREAKER) Store.tuyaId else Store.apiKey
        return java.security.MessageDigest.getInstance("SHA-256").digest("$salt|$kind|$id".toByteArray())
            .take(12).joinToString("") { "%02x".format(it) }
    }

    /** The source a new live reading is written under, creating a provisional one after a credential or configuration change. */
    @Synchronized fun liveKey(db: HistoryDatabase, kind: String, now: Long = System.currentTimeMillis()): String {
        val all = db.sources().all().map { it.model() }
        val ref = credentialRef(kind)
        val epochNow = syncEpoch(kind)
        return when (val d = HistoryIdentity.forLiveWrite(all, kind, Store.s(currentKey(kind), ""), ref, epochNow)) {
            is HistoryIdentity.Decision.Use -> d.key
            is HistoryIdentity.Decision.Create -> {
                val key = "$kind-" + java.util.UUID.randomUUID().toString().replace("-", "").take(16)
                db.sources().add(HistorySourceRow(key, kind, "live", now, ref, epoch(kind),
                    if (d.verifiedOnCreate) "VERIFIED" else "UNVERIFIED",
                    if (d.verifiedOnCreate) "First live readings of this equipment" else "New credential or configuration: confirm it is the same equipment"))
                Store.quiet(currentKey(kind), key)
                key
            }
        }
    }

    /** CP1-05: the import source for content identity [key], created once in the current epoch; an existing one is reused. */
    @Synchronized fun beginImport(db: HistoryDatabase, kind: String, key: String, now: Long = System.currentTimeMillis()) {
        if (db.sources().all().any { it.sourceKey == key }) return
        db.sources().add(HistorySourceRow(key, kind, "import", now, null, syncEpoch(kind), "UNVERIFIED", "Import in progress"))
    }

    fun finishImport(db: HistoryDatabase, key: String, readings: Int, conflicts: Int) =
        db.sources().note(key, "Imported by the owner: $readings readings" + if (conflicts > 0) ", $conflicts conflicting minutes left out" else "")

    /** Every import source of [kind] in [epoch], verified or not: duplicate detection spans all of them. */
    fun importKeys(db: HistoryDatabase, kind: String, epoch: Long): List<String> =
        db.sources().all().filter { it.kind == kind && it.origin == "import" && it.equipmentEpoch == epoch }.map { it.sourceKey }

    fun trusted(db: HistoryDatabase, kind: String): List<String> {
        val epochNow = syncEpoch(kind)
        return HistoryIdentity.trusted(db.sources().all().map { it.model() }, kind, Store.s(currentKey(kind), "").ifEmpty { null }, epochNow)
    }

    fun household(db: HistoryDatabase, kind: String): List<String> {
        val epochNow = syncEpoch(kind)
        return HistoryIdentity.household(db.sources().all().map { it.model() }, kind, Store.s(currentKey(kind), "").ifEmpty { null }, epochNow)
    }

    fun unverified(db: HistoryDatabase, kind: String): List<HistorySourceRow> =
        db.sources().all().filter { it.kind == kind && it.model().continuity == Continuity.UNVERIFIED }

    /**
     * CP1-04: the owner confirms that readings of [kind] between two dates came from [identity], the current equipment. Readings of
     * unconfirmed sources in the range (not the provisional live source) move to one verified source per origin, keyed the same on
     * every phone; a minute two unconfirmed sources disagree on stays unconfirmed. A confirmation for other equipment changes nothing.
     * Idempotent: applying it again finds nothing left to move. Returns (moved, conflicting).
     */
    @Synchronized fun confirmRange(db: HistoryDatabase, kind: String, identity: String, range: pk.nisar.solarmaster.core.DayBinding.Range,
                                   now: Long = System.currentTimeMillis()): Pair<Int, Int> {
        if (pk.nisar.solarmaster.data.EquipmentIdentity.current(kind) != identity) return 0 to 0
        val epochNow = syncEpoch(kind)
        val currentKey = Store.s(currentKey(kind), "")
        val rows = db.sources().all().filter { it.kind == kind && it.model().continuity == Continuity.UNVERIFIED && it.sourceKey != currentKey }
        if (rows.isEmpty()) return 0 to 0
        val originOf = rows.associate { it.sourceKey to it.origin }
        val zone = pk.nisar.solarmaster.core.MeterAccounting.zone
        val fromSec = range.from.atStartOfDay(zone).toEpochSecond(); val toSec = range.to.plusDays(1).atStartOfDay(zone).toEpochSecond()
        val base = pk.nisar.solarmaster.core.RangeConfirm.sourceKey(kind, identity, range)
        fun target(origin: String): String {
            val key = "$base-${origin.take(6)}".take(48)
            if (db.sources().all().none { it.sourceKey == key })
                db.sources().add(HistorySourceRow(key, kind, origin, now, null, epochNow, "VERIFIED", "Owner confirmed ${range.from} to ${range.to}: same equipment"))
            return key
        }
        return db.runInTransaction(java.util.concurrent.Callable {
            if (kind == HistoryIdentity.BREAKER) {
                val found = db.breaker().rangeFor(rows.map { it.sourceKey }, fromSec, toSec)
                val plan = pk.nisar.solarmaster.core.RangeConfirm.plan(found, { it.epochSec }, { it.copy(sourceKey = "").toString() })
                val movedAt = plan.move.map { it.epochSec }.toSet()
                plan.move.groupBy { originOf[it.sourceKey] ?: "legacy" }.forEach { (o, list) -> val k = target(o); db.breaker().insert(list.map { it.copy(sourceKey = k) }) }
                db.breaker().delete(found.filter { it.epochSec in movedAt })
                plan.move.size to plan.conflictMinutes.size
            } else {
                val found = db.telemetry().rangeFor(rows.map { it.sourceKey }, fromSec / 60, toSec / 60)
                val plan = pk.nisar.solarmaster.core.RangeConfirm.plan(found, { it.minute }, { History.fingerprint(it) })
                val movedAt = plan.move.map { it.minute }.toSet()
                plan.move.groupBy { originOf[it.sourceKey] ?: "legacy" }.forEach { (o, list) -> val k = target(o); list.chunked(1000).forEach { c -> db.telemetry().insert(c.map { it.copy(sourceKey = k) }) } }
                found.filter { it.minute in movedAt }.chunked(1000).forEach { db.telemetry().delete(it) }
                plan.move.size to plan.conflictMinutes.size
            }
        })
    }

    /** The owner confirms that these sources' readings came from the current equipment. */
    fun confirmSameEquipment(db: HistoryDatabase, kind: String, keys: List<String>): Int =
        if (keys.isEmpty()) 0 else db.sources().confirm(keys, kind, epoch(kind), "Owner confirmed: same equipment")

}
