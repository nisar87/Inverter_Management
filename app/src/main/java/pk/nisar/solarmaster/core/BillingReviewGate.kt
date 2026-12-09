package pk.nisar.solarmaster.core

import java.util.UUID

/** Ephemeral, local owner-review capability. Never stored, logged, uploaded or
 * used as authority to perform a physical operation. A process restart discards
 * every unfinished review. A ticket cannot be reconstructed from persisted proof. */
internal data class BillingReviewTicket(
    val context:BillingReviewContext,val authorityGeneration:Long,
    val issuedMono:Long,val nonce:String
){
    fun fresh(generation:Long,mono:Long):Boolean=
        authorityGeneration>0 && authorityGeneration==generation &&
            issuedMono>=0 && mono>=issuedMono && mono-issuedMono<=BillingReviewGate.MAX_AGE_MS
}

/** One current dialog per installation process, not a durable association.
 * Callers must independently refresh authority and the full review context.
 * Consuming BEFORE refresh prevents duplicate clicks and retries from silently
 * extending a review or rewriting its confirmation timestamp. */
internal class BillingReviewGate{
    companion object{const val MAX_AGE_MS=120_000L}
    private var pending:BillingReviewTicket?=null

    @Synchronized fun issue(context:BillingReviewContext,generation:Long,mono:Long):BillingReviewTicket?{
        pending=null
        if(!context.valid() || generation<=0 || mono<0)return null
        return BillingReviewTicket(context,generation,mono,UUID.randomUUID().toString()).also{pending=it}
    }

    @Synchronized fun consume(ticket:BillingReviewTicket,generation:Long,mono:Long,
        physicallyReviewed:Boolean):Boolean{
        if(pending!=ticket)return false
        pending=null
        return physicallyReviewed && ticket.fresh(generation,mono)
    }

    @Synchronized fun cancel(ticket:BillingReviewTicket){
        if(pending==ticket)pending=null
    }

    @Synchronized fun invalidate(){pending=null}
}
