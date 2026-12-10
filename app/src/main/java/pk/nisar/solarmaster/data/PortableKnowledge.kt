package pk.nisar.solarmaster.data

/**
 * Item 7: keys of portable installation knowledge. Read through [key], which moves a value left under this phone's old
 * membership scope to the installation scope once (never overwriting). Recovery maps such keys from any scope to the current
 * installation scope when the package belongs to this installation.
 */
object PortableKnowledge {
    val FAMILIES = listOf("plan_outcomes_", "whole_house_history_", "shared_reports_")
    fun family(key: String): String? = FAMILIES.firstOrNull { key.startsWith(it) }

    @Synchronized fun key(family: String): String {
        val scope = DeviceLinkRepository.installationScope()
        val k = family + scope
        if (scope != "member-unlinked") {
            val legacy = family + DeviceLinkRepository.evidenceScope()
            if (legacy != k && Store.s(k, "").isEmpty()) Store.s(legacy, "").takeIf { it.isNotEmpty() }?.let { Store.quiet(k, it); Store.quiet(legacy, "") }
        }
        return k
    }
}
