package pk.nisar.solarmaster.data

/**
 * CP1-07: the authority each locally confirmed bill (or correction) was recorded under, and what became of it.
 *
 * A bill is uploaded to the installation only under the exact authority that confirmed it (the same installation scope and the same
 * controller generation). A bill confirmed by an earlier controller, by this phone while it was standalone, or before a re-enrolment is
 * never uploaded under unrelated authority: it waits for the owner to review it on the current controller.
 */
object BillAuthority {
    enum class Status { CONFIRMED, PENDING, REJECTED, NEEDS_REVIEW, LOCAL }

    private fun key(id: Long) = "bill_auth_$id"
    private fun dao() = pk.nisar.solarmaster.data.db.History.meterDatabase()?.billAuthority()

    /** FINAL-05: the account bound to [meter] on the installation's billing registry, as this phone last read it; null when none. */
    fun boundAccount(meter: Int): String? = Store.s("billing_epoch_" + DeviceLinkRepository.evidenceScope() + "_" + meter, "").ifEmpty { null }
    fun rememberBoundAccounts(epochs: List<String?>) = epochs.forEachIndexed { m, e -> Store.quiet("billing_epoch_" + DeviceLinkRepository.evidenceScope() + "_" + m, e ?: "") }
    fun accountOf(id: Long): String? = runCatching { dao()?.get(id)?.accountEpoch }.getOrNull()

    /** The authority now: the installation scope and controller generation, or this phone alone. */
    fun current(): String? {
        val repo = DeviceLinkRepository
        if (!repo.member) return "standalone"
        if (!repo.mayDecide()) return null
        val gen = repo.state.value.status?.generation ?: return null
        return repo.evidenceScope() + "|" + gen
    }

    /** The confirming authority: from the bill's own transaction (earlier builds kept it in preferences). */
    fun of(id: Long): String = runCatching { dao()?.get(id)?.authority }.getOrNull() ?: Store.s(key(id), "")

    /** May this bill be uploaded now? Only under the authority that confirmed it, and for the account bound now. */
    fun uploadable(id: Long, meter: Int? = null): Boolean = uploadable(of(id), current()) &&
        (meter == null || accountOf(id) == boundAccount(meter))

    /** Pure rule: only a bill confirmed under exactly the authority in force now, and never a standalone one. */
    fun uploadable(recorded: String, now: String?): Boolean = recorded.isNotEmpty() && recorded != "standalone" && recorded == now

    /**
     * The owner reviews a held bill on the current controller and adopts it: it will be uploaded under this authority. Only the
     * controller may do this, and only for a bill this phone holds.
     */
    fun adopt(id: Long, meter: Int): Boolean {
        val now = current() ?: return false; if (now == "standalone") return false
        // The owner reviewed this bill on the current controller: it is confirmed for the account bound now.
        return runCatching { dao()!!.put(pk.nisar.solarmaster.data.db.BillAuthorityRow(id, now, boundAccount(meter))); true }.getOrDefault(false)
    }

    /** What became of [id]: [sent] and [refusal] come from the sync outbox of the current scope. */
    fun status(id: Long, sent: Boolean, refusal: String?, fromServer: Boolean, meter: Int? = null): Status = when {
        fromServer || sent -> Status.CONFIRMED
        refusal != null -> Status.REJECTED
        !DeviceLinkRepository.member -> Status.LOCAL
        uploadable(id, meter) -> Status.PENDING
        else -> Status.NEEDS_REVIEW
    }
}
