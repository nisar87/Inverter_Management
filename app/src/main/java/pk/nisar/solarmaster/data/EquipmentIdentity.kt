package pk.nisar.solarmaster.data

import pk.nisar.solarmaster.core.EquipmentKind

/**
 * One identity per physical piece of equipment (CP1-04), the same on every phone of an installation:
 *  - linked: the server's `equipment.epoch`, written by the controller only;
 *  - standalone: a local random id.
 * A new identity begins only with the first identity or a recorded physical replacement. Credential rotation and controller transfer
 * never change it. Inverter operations, their review and the readings history are bound to it.
 */
object EquipmentIdentity {
    const val INVERTER = "inverter"
    const val BREAKER = "breaker"
    /** LAI-FINAL-02: the solar array has its own epochs (panels replaced, added or re-oriented), independent of the inverter. */
    const val ARRAY = "array"

    private fun newId() = java.util.UUID.randomUUID().toString().replace("-", "")
    private fun localKey(kind: String) = "equipment_local_$kind"
    private fun boundAssetKey(kind: String) = "equipment_bound_asset_$kind"

    /** The identity in force now, or null when unknown (a member that has not yet read it from the server). Never invents one for a member. */
    fun current(kind: String): String? =
        if (DeviceLinkRepository.member) DeviceLinkRepository.sharedEquipment(kind)
        else Store.s(localKey(kind), "").ifEmpty { null }

    /** The local date the current identity began, in the installation's zone; null when unknown. */
    fun since(kind: String): java.time.LocalDate? {
        val ms = if (DeviceLinkRepository.member) DeviceLinkRepository.sharedEquipmentSince(kind)
            else Store.l(localKey(kind) + "_at", 0).takeIf { it > 0 }
                // An identity created before start times were kept: it binds days from now on; earlier days need the owner's confirmation.
                ?: if (current(kind) != null) System.currentTimeMillis().also { Store.quiet(localKey(kind) + "_at", it) } else null
        return ms?.let { java.time.Instant.ofEpochMilli(it).atZone(pk.nisar.solarmaster.core.MeterAccounting.zone).toLocalDate() }
    }
    private fun newLocal(kind: String): String = newId().also { Store.quiet(localKey(kind), it); Store.quiet(localKey(kind) + "_at", System.currentTimeMillis()) }

    /**
     * Makes sure an identity exists, for a phone allowed to decide. A standalone phone creates its local id; the controller of an
     * installation records the first identity on the server (or adopts the one it already has). Others get what is known, or null.
     */
    @Synchronized fun ensure(kind: String): String? {
        current(kind)?.let { return it }
        if (!DeviceLinkRepository.mayDecide()) return null
        return if (!DeviceLinkRepository.member) newLocal(kind)
        else DeviceLinkRepository.publishEquipment(kind, newId(), "initial")
    }

    /**
     * Durable recovery of a physical replacement recorded in the equipment book (CP1-04): the book's active asset is the source of
     * truth, committed first; this reconciles the identity to it whenever it runs (after the replacement, at start-up, on refresh),
     * so a crash between the two cannot leave readings of new equipment under the old identity. Only a phone allowed to decide writes.
     * The first binding after an upgrade adopts the present asset without starting a new identity.
     */
    @Synchronized fun reconcileWithBook(activeAssetId: (EquipmentKind) -> String?) {
        if (!Store.ready || !DeviceLinkRepository.mayDecide()) return
        for ((kind, bookKind) in listOf(INVERTER to EquipmentKind.INVERTER, BREAKER to EquipmentKind.BREAKER, ARRAY to EquipmentKind.PANELS)) {
            // Every installation has an identity even when the owner never filled in the equipment book.
            ensure(kind)
            val asset = activeAssetId(bookKind) ?: continue
            val bound = Store.s(boundAssetKey(kind), "")
            when {
                bound == asset -> Unit
                bound.isEmpty() -> { ensure(kind) ?: continue; Store.quiet(boundAssetKey(kind), asset) }
                else -> {
                    val next = if (!DeviceLinkRepository.member) newLocal(kind)
                        else DeviceLinkRepository.publishEquipment(kind, newId(), "replacement") ?: continue
                    if (next.isNotEmpty()) Store.quiet(boundAssetKey(kind), asset)
                }
            }
        }
    }
}
