package pk.nisar.solarmaster.data

import org.json.JSONObject
import pk.nisar.solarmaster.core.DayBinding
import pk.nisar.solarmaster.core.HistoryIdentity

/**
 * CP1-04: the owner's confirmations that a date range of earlier readings and daily totals came from the current equipment.
 *
 * - Linked: a confirmation is one shared fact on the server (`history.confirm`), accepted only for the installation's current
 *   equipment; every phone applies the same fact to its own records, so all phones agree. It is never applied on one phone alone.
 * - Standalone: applied on this phone.
 * Applying is idempotent; a confirmation that arrives before this phone knows the identity is kept and applied once it does.
 */
object HistoryConfirmations {
    private const val KEY = "history_confirmations"

    data class Entry(val kind: String, val equipment: String, val range: DayBinding.Range, val applied: Boolean) {
        fun encode() = "$kind|$equipment|${range.encode()}|${if (applied) 1 else 0}"
        companion object {
            fun parse(s: String): Entry? = s.split("|").takeIf { it.size == 4 }?.let { f ->
                DayBinding.Range.parse(f[2])?.let { Entry(f[0], f[1], it, f[3] == "1") }
            }
        }
    }

    fun all(): List<Entry> = Store.s(KEY, "").split(";").mapNotNull { Entry.parse(it) }
    @Synchronized private fun save(list: List<Entry>) = Store.quiet(KEY, list.distinctBy { Triple(it.kind, it.equipment, it.range) }.joinToString(";") { it.encode() })

    /** Records a confirmation (from the owner on this phone, or from the server) and applies what can be applied now. */
    @Synchronized fun record(kind: String, equipment: String, range: DayBinding.Range) {
        if (kind !in setOf(HistoryIdentity.INVERTER, HistoryIdentity.BREAKER) || !Regex("^[a-f0-9]{32}$").matches(equipment)) return
        if (all().none { it.kind == kind && it.equipment == equipment && it.range == range }) save(all() + Entry(kind, equipment, range, false))
        applyPending()
    }

    /** Applies every recorded confirmation for the equipment in force now. Run off the main thread. */
    @Synchronized fun applyPending() {
        val db = pk.nisar.solarmaster.data.db.History.meterDatabase() ?: return
        val next = all().map { e ->
            if (e.applied || EquipmentIdentity.current(e.kind) != e.equipment) e
            else {
                runCatching {
                    pk.nisar.solarmaster.data.db.HistorySources.confirmRange(db, e.kind, e.equipment, e.range)
                    if (e.kind == HistoryIdentity.INVERTER) Store.addDayConfirmation(e.equipment, e.range)
                }.fold({ e.copy(applied = true) }, { e })
            }
        }
        val changed = next != all()
        save(next)
        // Newly trusted records: every derived model is rebuilt from them.
        if (changed) Store.newLoadGeneration()
    }

    /**
     * The owner confirms, on this phone, that [kind] records from [range] came from the equipment installed now. Returns null when
     * done, or why not. A linked phone records it on the server first; nothing changes locally if the server did not take it.
     */
    fun confirm(kind: String, range: DayBinding.Range): String? {
        val eq = EquipmentIdentity.current(kind) ?: return "The equipment identity is not known on this phone yet."
        if (DeviceLinkRepository.member) {
            val why = DeviceLinkRepository.publishConfirmation(kind, eq, range)
            if (why != null) return why
        }
        record(kind, eq, range)
        return null
    }

    fun encodePayload(kind: String, equipment: String, range: DayBinding.Range): JSONObject =
        JSONObject().put("kind", kind).put("equipment", equipment).put("from", range.from.toString()).put("to", range.to.toString())
}
