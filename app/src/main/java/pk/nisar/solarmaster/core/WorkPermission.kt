package pk.nisar.solarmaster.core

/** Monotonic, identity-bound permission; the UI's much longer display-role
 * freshness is never a permission to do autonomous work. A positive vendor
 * wait is NOT a countdown that a phone can locally turn into permission. */
data class WorkPermission(val origin:String,val credential:String,val requestedAt:Long,val lease:WorkLease){
    fun valid(now:Long,currentOrigin:String,currentCredential:String,status:AuthorityState?):Boolean =
        origin==currentOrigin && credential==currentCredential &&
            requestedAt>=0 && now>=requestedAt && now-requestedAt<lease.validMs &&
            lease.validMs in 1..MAX_LEASE_MS && lease.vendorWaitMs in 0..3_900_000L &&
            status!=null && status.state=="active" && status.controllerHealthy &&
            status.youAreController && status.generation==lease.generation &&
            status.you==lease.you && status.controllerId==lease.you
    companion object { const val MAX_LEASE_MS=15_000L }
}

object MembershipDeparture {
    /** Re-enrolling or restoring a credential is safe; a UI confirmation is
     * not proof that an installation is isolated. Keep all remembered members
     * blocked from standalone until a separate isolation procedure exists. */
    fun mayUseStandalone(member:Boolean)=!member
}
