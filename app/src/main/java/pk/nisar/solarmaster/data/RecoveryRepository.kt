package pk.nisar.solarmaster.data

import pk.nisar.solarmaster.core.RecoveryPackage
import pk.nisar.solarmaster.data.db.BillRecord
import pk.nisar.solarmaster.data.db.History

/** GAP-15: makes and restores the owner's encrypted recovery package. Run off the main thread. */
object RecoveryRepository {
    fun create(passphrase: CharArray, now: Long = System.currentTimeMillis()): String {
        val db = History.meterDatabase()
        val bills = db?.bills()?.pendingAfter(0, 100_000).orEmpty().map {
            RecoveryPackage.Bill(it.meter, it.revision, it.savedAt, it.provenance, RoomSyncStore.detailsOf(it.details))
        }
        val days = Store.daysSnapshot()
        val content = RecoveryPackage.Content(now, EquipmentIdentity.current(EquipmentIdentity.INVERTER), Store.allPrefs().filterValues { it != null }
            .mapValues { it.value!! }, days, days.mapNotNull { d -> Store.dayTag(d.date)?.let { d.date to it } }.toMap(), bills)
        return RecoveryPackage.seal(RecoveryPackage.encode(content), passphrase, now)
    }

    /**
     * Restores settings, daily totals and bills. Restored bills carry no confirming authority: on a linked phone they are held for the
     * owner's review on the controller and never uploaded on their own. Existing bills are never replaced. Returns a plain message.
     */
    fun restore(text: String, passphrase: CharArray): String {
        val plain = RecoveryPackage.open(text, passphrase) ?: return "Wrong passphrase, or the file was changed. Nothing was restored."
        val c = RecoveryPackage.decode(plain) ?: return "That file is not a recovery package this version can read. Nothing was restored."
        Store.restorePrefs(c.prefs)
        val tags = RecoveryPackage.restoredTags(c, EquipmentIdentity.current(EquipmentIdentity.INVERTER))
        Store.putDays(c.days) { tags[it] }
        var added = 0; var kept = 0
        History.meterDatabase()?.let { db ->
            db.runInTransaction(Runnable {
                val dao = db.bills()
                for (b in c.bills.sortedWith(compareBy({ it.meter }, { it.details["readingDate"] as? String }, { it.revision }))) {
                    val details = runCatching { RoomSyncStore.detailsFrom(b.details) }.getOrNull() ?: continue
                    if (dao.exact(b.meter, details.readingDate, b.revision) != null) { kept++; continue }
                    val previous = if (b.revision > 1) dao.exact(b.meter, details.readingDate, b.revision - 1) ?: continue else null
                    dao.add(BillRecord(meter = b.meter, revision = b.revision, previousId = previous?.id, savedAt = b.savedAt,
                        provenance = b.provenance, details = details)); added++
                }
            })
        }
        Store.bump()
        return "Restored ${c.prefs.size} settings, ${c.days.size} days and $added bills" + (if (kept > 0) " ($kept already here)" else "") + "."
    }
}
