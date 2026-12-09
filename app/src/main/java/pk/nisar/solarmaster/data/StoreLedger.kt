package pk.nisar.solarmaster.data

import pk.nisar.solarmaster.core.ExecutionLedger

/** Single-use execution grants, kept on the phone so a restart can never use one twice. Only the most recent ones are needed. */
object StoreLedger : ExecutionLedger {
    @Synchronized override fun begin(grantId: String): Boolean {
        val used = Store.s("grid_grants_used", "").split(",").filter { it.isNotEmpty() }
        if (grantId in used) return false
        Store.set("grid_grants_used", (used + grantId).takeLast(50).joinToString(","))
        return true
    }
}
