package pk.nisar.solarmaster.data

import kotlinx.coroutines.flow.MutableStateFlow
import pk.nisar.solarmaster.core.*

/** T03: the owner's whole-house history, kept per installation scope on this phone and in the recovery package. */
object WholeHouseHistoryRepository {
    private fun key() = "whole_house_history_" + DeviceLinkRepository.evidenceScope()
    val entries = MutableStateFlow<List<WholeHouseEntry>>(emptyList())
    fun load(): List<WholeHouseEntry> = WholeHouseHistory.decode(Store.s(key(), "[]")).also { entries.value = it }
    private fun save(list: List<WholeHouseEntry>) { Store.quiet(key(), WholeHouseHistory.encode(list)); entries.value = list }

    /** Imports an owner-exported file. Returns a plain report; conflicts are listed and nothing already recorded is changed. */
    @Synchronized fun importFile(bytes: ByteArray, now: Long = System.currentTimeMillis()): String {
        val today = MeterAccounting.date(now)
        val (values, bad) = WholeHouseHistory.parse(String(bytes, Charsets.UTF_8), today)
        val existing = load()
        val r = WholeHouseHistory.merge(existing, values, "tuya-file", WholeHouseHistory.fingerprint(bytes), now, bad)
        if (r.accepted.isNotEmpty()) save(existing + r.accepted)
        return buildString {
            append(if (r.accepted.isEmpty()) "No new whole-house values." else "Added ${r.accepted.size} whole-house values.")
            if (r.duplicates > 0) append(" ${r.duplicates} were already recorded.")
            if (r.conflicts.isNotEmpty()) append(" ${r.conflicts.size} differ from what is recorded (for example ${r.conflicts.first().first}); correct them by hand if the new value is right.")
            if (r.rejected.isNotEmpty()) append(" ${r.rejected.size} lines could not be used (${r.rejected.first()}).")
            append(" These are whole-house totals (both meters and the pump together) and are not split between the meters.")
        }
    }

    @Synchronized fun correct(period: String, kwh: Double, now: Long = System.currentTimeMillis()): Boolean {
        val next = WholeHouseHistory.correct(load(), period, kwh, now, MeterAccounting.date(now)) ?: return false
        save(next); return true
    }
}
