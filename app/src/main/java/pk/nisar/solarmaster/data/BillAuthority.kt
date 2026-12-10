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

    /** The authority now: the installation scope and controller generation, or this phone alone. */
    fun current(): String? {
        val repo = DeviceLinkRepository
        if (!repo.member) return "standalone"
        if (!repo.mayDecide()) return null
        val gen = repo.state.value.status?.generation ?: return null
        return repo.evidenceScope() + "|" + gen
    }

    /** Recorded inside the same transaction as the bill row. */
    fun capture(id: Long) { current()?.let { Store.quiet(key(id), it) } }

    fun of(id: Long): String = Store.s(key(id), "")

    /** May this bill be uploaded now? Only under the authority that confirmed it. */
    fun uploadable(id: Long): Boolean = uploadable(of(id), current())

    /** Pure rule: only a bill confirmed under exactly the authority in force now, and never a standalone one. */
    fun uploadable(recorded: String, now: String?): Boolean = recorded.isNotEmpty() && recorded != "standalone" && recorded == now

    /**
     * The owner reviews a held bill on the current controller and adopts it: it will be uploaded under this authority. Only the
     * controller may do this, and only for a bill this phone holds.
     */
    fun adopt(id: Long): Boolean { val now = current() ?: return false; if (now == "standalone") return false; Store.quiet(key(id), now); return true }

    /** What became of [id]: [sent] and [refusal] come from the sync outbox of the current scope. */
    fun status(id: Long, sent: Boolean, refusal: String?, fromServer: Boolean): Status = when {
        fromServer || sent -> Status.CONFIRMED
        refusal != null -> Status.REJECTED
        !DeviceLinkRepository.member -> Status.LOCAL
        uploadable(id) -> Status.PENDING
        else -> Status.NEEDS_REVIEW
    }
}
