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

/**
 * CP1-05: owner imports are idempotent. The import's identity is a digest of its normalised readings, so the same file imported again
 * maps to the same source; and at most one imported reading exists per minute within an equipment epoch, so learning never has to
 * choose between two equal-priority imported rows. A different reading for a minute already imported is a conflict and is not stored.
 */
object ImportPlan {
    /** Upper bound on readings in one import: a year of minutes. Larger files are refused rather than partially loaded. */
    const val MAX_READINGS = 527_040
    /** Upper bound on the file read into memory. */
    const val MAX_BYTES = 96L * 1024 * 1024

    data class Plan<T>(val insert: List<T>, val duplicates: Int, val conflicts: Int, val conflictMinutes: List<Long>)

    /** Stable identity of a set of (minute, fingerprint) readings, independent of order and of in-file repetition. */
    fun identity(kind: String, epoch: Long, readings: List<Pair<Long, String>>): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        md.update("$kind|$epoch\n".toByteArray())
        readings.distinct().sortedWith(compareBy({ it.first }, { it.second })).forEach { md.update("${it.first}|${it.second}\n".toByteArray()) }
        return "import-" + md.digest().take(12).joinToString("") { "%02x".format(it) }
    }

    /**
     * [existing]: minute → fingerprint of readings already imported for this kind and epoch (any import source).
     * A minute repeated inside the file with different values is a conflict too; it is not stored from either copy.
     */
    fun <T> plan(incoming: List<T>, existing: Map<Long, String>, minute: (T) -> Long, fingerprint: (T) -> String): Plan<T> {
        val byMinute = incoming.groupBy(minute)
        val insert = ArrayList<T>(); var dup = 0; val conflicts = ArrayList<Long>()
        for ((m, rows) in byMinute.toSortedMap()) {
            val fps = rows.map(fingerprint).toSet()
            if (fps.size > 1) { conflicts += m; continue }
            val fp = fps.single(); val have = existing[m]
            when {
                have == null -> { insert += rows.first(); dup += rows.size - 1 }
                have == fp -> dup += rows.size
                else -> conflicts += m
            }
        }
        return Plan(insert, dup, conflicts.size, conflicts)
    }
}
