package pk.nisar.solarmaster.core

/** Whether readings of a source may be treated as coming from the current equipment. */
enum class Continuity { VERIFIED, UNVERIFIED }

/** Where a source's readings came from. Live readings are preferred over imports, imports over legacy rows, for the same instant. */
enum class SourceOrigin(val priority: Int) { LIVE(0), IMPORT(1), LEGACY(2) }

/**
 * One history source: readings from one piece of equipment, gathered under one credential, in one equipment epoch.
 * Three different events are kept apart (AUD-04):
 *  - credential rotation or reprovisioning: a new provisional source in the SAME epoch, UNVERIFIED until the owner confirms;
 *  - controller transfer between phones: no new source at all (equipment identity does not depend on which phone polls);
 *  - physical equipment replacement: a new epoch; earlier sources never count for the new equipment.
 */
data class HistorySource(val key: String, val kind: String, val origin: SourceOrigin, val equipmentEpoch: Long,
                         val continuity: Continuity, val credentialRef: String?)

object HistoryIdentity {
    const val INVERTER = "inverter"
    const val BREAKER = "breaker"

    /**
     * Sources whose readings may enter learning and safety calculations: the current live source (its own readings come from the
     * equipment as configured now) and every VERIFIED source of the current epoch. Legacy, imported and rotated sources join only
     * after the owner confirms them.
     */
    fun trusted(all: List<HistorySource>, kind: String, currentKey: String?, currentEpoch: Long): List<String> {
        // A stale pointer to a source of earlier equipment never admits its readings (CP1-04).
        val current = all.firstOrNull { it.key == currentKey && it.kind == kind && it.equipmentEpoch == currentEpoch }
        // A provisional current source (new credential, not yet confirmed) stands alone: it is not mixed with earlier readings.
        if (current != null && current.continuity != Continuity.VERIFIED) return listOf(current.key)
        return all.filter { it.kind == kind && it.equipmentEpoch == currentEpoch && (it.key == current?.key || it.continuity == Continuity.VERIFIED) }
            .map { it.key }
    }

    /**
     * What a write of live readings should use. Returns the current source when it still matches the credential reference; otherwise
     * a new provisional source is needed. [verifiedOnCreate] is true only for the very first live source of an epoch.
     */
    sealed class Decision {
        data class Use(val key: String) : Decision()
        data class Create(val verifiedOnCreate: Boolean) : Decision()
    }

    fun forLiveWrite(all: List<HistorySource>, kind: String, currentKey: String?, credentialRef: String, currentEpoch: Long): Decision {
        val current = all.firstOrNull { it.key == currentKey && it.kind == kind && it.origin == SourceOrigin.LIVE }
        if (current != null && current.credentialRef == credentialRef && current.equipmentEpoch == currentEpoch) return Decision.Use(current.key)
        val anyLiveInEpoch = all.any { it.kind == kind && it.origin == SourceOrigin.LIVE && it.equipmentEpoch == currentEpoch }
        return Decision.Create(verifiedOnCreate = !anyLiveInEpoch)
    }

    /** For the same instant, keep one row: the most direct origin wins; ties keep the first. */
    fun <T> dedupe(rows: List<T>, time: (T) -> Long, origin: (T) -> SourceOrigin): List<T> =
        rows.groupBy(time).toSortedMap().values.map { same -> same.minByOrNull { origin(it).priority }!! }
}
