package pk.nisar.solarmaster.data

/**
 * LAI-FINAL-06: authority and identity captured when background work is queued, and checked again at every point where that work
 * commits something authoritative — a learning result, a shared knowledge row, an AI request (which spends the allowance), an archive
 * record. If the phone lost authority, the controller generation changed, or the installation or any equipment epoch changed in the
 * meantime, the work stops and commits nothing: a job begun under a previous controller cannot write the new controller's knowledge
 * or spend its allowance.
 */
object AsyncAuthority {
    data class Token(val installation: String, val authority: String, val inverter: String?, val epochs: Map<String, String?>)

    /** Tests substitute the source of truth. */
    @Volatile internal var current: () -> Token? = {
        PlanOutcomeRepository.binding()?.let { b -> Token(b.installation, b.authority, b.equipment, EquipmentProfiles.epochs()) }
    }

    fun capture(): Token? = runCatching { current() }.getOrNull()
    fun still(t: Token): Boolean = runCatching { current() == t }.getOrDefault(false)
}
