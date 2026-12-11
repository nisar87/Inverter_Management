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
     * LAI-05: household evidence (how much the home uses, when) does not belong to one inverter. Verified sources of EVERY equipment
     * epoch count, plus whatever [trusted] admits now. Equipment-specific learning (battery, harvest, efficiency) keeps using
     * [trusted] only, so a replacement never inherits old equipment's measurements as facts about itself.
     */
    fun household(all: List<HistorySource>, kind: String, currentKey: String?, currentEpoch: Long): List<String> =
        (all.filter { it.kind == kind && it.continuity == Continuity.VERIFIED }.map { it.key } + trusted(all, kind, currentKey, currentEpoch)).distinct()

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
    fun <T> dedupe(rows: List<T>, time: (T) -> Long, origin: (T) -> SourceOrigin, fingerprint: ((T) -> String)? = null): List<T> =
        rows.groupBy(time).toSortedMap().values.mapNotNull { same ->
            val best = same.minOf { origin(it).priority }
            val top = same.filter { origin(it).priority == best }
            // CP1-04: equal-priority readings for one instant are never chosen between arbitrarily. Identical ones are one reading;
            // different ones are a conflict, and that instant is left out.
            when {
                top.size == 1 -> top.single()
                fingerprint != null && top.map(fingerprint).toSet().size == 1 -> top.first()
                else -> null
            }
        }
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

/**
 * CP1-04: daily totals are bound to the inverter they were measured by. A day is tagged with the installation's current inverter
 * identity only when the day is not before that identity began (a vendor back-fill can return days measured by earlier equipment).
 * Untagged days (recorded before identities existed, restored from a backup, or older than the identity) and days of other equipment
 * are kept and shown, but only days of the current identity, or inside a range the owner confirmed for it, feed models.
 */
object DayBinding {
    data class Range(val from: java.time.LocalDate, val to: java.time.LocalDate) {
        operator fun contains(d: java.time.LocalDate) = !d.isBefore(from) && !d.isAfter(to)
        fun encode() = "$from..$to"
        companion object {
            fun parse(s: String): Range? = runCatching {
                val (a, b) = s.split(".."); Range(java.time.LocalDate.parse(a), java.time.LocalDate.parse(b)).takeIf { !it.to.isBefore(it.from) }
            }.getOrNull()
        }
    }

    /**
     * FINAL-03: the tag after writing a day. A known identity always applies; an unknown one keeps the old tag only when the stored
     * values did not change, so changed values never inherit an older measurement's trust.
     */
    fun nextTag(sameValues: Boolean, oldTag: String?, newTag: String?): String? = newTag ?: if (sameValues) oldTag else null

    fun tagFor(date: java.time.LocalDate, identity: String?, identitySince: java.time.LocalDate?): String? =
        if (identity == null || identitySince == null || date.isBefore(identitySince)) null else identity

    fun trusted(date: java.time.LocalDate, tag: String?, identity: String?, confirmed: List<Range>): Boolean =
        identity != null && (tag == identity || (tag == null && confirmed.any { date in it }))
}

/**
 * CP1-04: confirming a date range of earlier readings as the current equipment's. Pure plan: readings of the unconfirmed sources
 * inside the range move to one verified source; a minute held by two unconfirmed sources with different values is left unconfirmed.
 */
object RangeConfirm {
    data class Plan<T>(val move: List<T>, val conflictMinutes: List<Long>)

    fun <T> plan(rows: List<T>, minute: (T) -> Long, fingerprint: (T) -> String): Plan<T> {
        val move = ArrayList<T>(); val conflicts = ArrayList<Long>()
        for ((m, same) in rows.groupBy(minute).toSortedMap()) {
            if (same.map(fingerprint).toSet().size == 1) move += same.first() else conflicts += m
        }
        return Plan(move, conflicts)
    }

    /** A stable verified-source key for one confirmation, the same on every phone. */
    fun sourceKey(kind: String, identity: String, range: DayBinding.Range): String {
        val md = java.security.MessageDigest.getInstance("SHA-256").digest("$kind|$identity|${range.encode()}".toByteArray())
        return "conf-" + md.take(10).joinToString("") { "%02x".format(it) }
    }
}
