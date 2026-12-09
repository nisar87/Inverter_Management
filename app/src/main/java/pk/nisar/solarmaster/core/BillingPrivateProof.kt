package pk.nisar.solarmaster.core

import org.json.JSONObject

/** Local private proof. The account digest is derived from the locally reviewed
 * bill identity by the combined product identity adapter. It is not a server
 * identity, raw consumer number, or proof of utility eligibility. */
internal data class BillingReviewContext(
    val streamId:String,val registryRev:Long,val meter:Int,val accountEpoch:String,
    val sourceEpoch:String,val bindingRev:Long,val bindingAt:Long,val privateIdentityDigest:String,
    val linkScope:String,val counterFingerprint:String,val loadGeneration:String,val selectionId:String
){
    fun valid()=meter in 0..1 && BillingEvidenceCodec.validEpoch(streamId) &&
        BillingEvidenceCodec.validEpoch(accountEpoch) && BillingEvidenceCodec.validEpoch(sourceEpoch) &&
        bindingRev in 1..registryRev && registryRev<=BillingEvidenceCodec.MAX_REV &&
        bindingAt>0 && listOf(privateIdentityDigest,linkScope,counterFingerprint).all{it.matches(Regex("[0-9a-f]{64}"))} &&
        loadGeneration.isNotBlank() && loadGeneration.length<=128 && SelectionIdentity.valid(selectionId)
}
internal data class BillingPrivateProof(val review:BillingReviewContext,val confirmedAt:Long){
    fun association()=LocalBillingAssociation(review.streamId,review.meter,review.accountEpoch,review.sourceEpoch,
        review.bindingRev,confirmedAt,review.counterFingerprint,review.loadGeneration)
}

internal object BillingProofPolicy{
    /** Compare the exact review with a fresh snapshot. No network response
     * or previously stored proof constitutes the user's confirmation. */
    fun confirm(expected:BillingReviewContext,current:BillingReviewContext?,
        physicallyReviewed:Boolean,now:Long):BillingPrivateProof?=
        expected.takeIf{physicallyReviewed && it.valid() && it==current && now>=it.bindingAt}
            ?.let{BillingPrivateProof(it,now)}

    /** Later physical A-B-A selection changes need a new live ledger check,
     * not account re-registration. Local source, identity and binding changes
     * always invalidate the proof. The binding's original timestamp/revision
     * must match even if unrelated registry edits advanced the global revision. */
    fun matches(p:BillingPrivateProof,registry:BillingRegistryView,identityDigest:String,
        scope:String,load:String,now:Long):Boolean{
        val v=p.review
        val b=registry.meters.getOrNull(v.meter)?.takeIf{it.meter==v.meter}?.binding
        return v.valid() && p.confirmedAt in v.bindingAt..now && identityDigest==v.privateIdentityDigest &&
            scope==v.linkScope && load==v.loadGeneration && registry.streamId==v.streamId &&
            registry.rev>=v.registryRev && b?.accountEpoch==v.accountEpoch && b.sourceEpoch==v.sourceEpoch &&
            b.rev==v.bindingRev && b.confirmedAt==v.bindingAt
    }
    fun encode(p:BillingPrivateProof):String{
        val v=p.review
        require(v.valid() && p.confirmedAt>=v.bindingAt)
        return JSONObject().put("schema",1).put("streamId",v.streamId).put("registryRev",v.registryRev)
            .put("meter",v.meter).put("accountEpoch",v.accountEpoch).put("sourceEpoch",v.sourceEpoch)
            .put("bindingRev",v.bindingRev).put("bindingAt",v.bindingAt).put("identity",v.privateIdentityDigest)
            .put("linkScope",v.linkScope).put("counter",v.counterFingerprint).put("loadGeneration",v.loadGeneration)
            .put("selection",v.selectionId).put("confirmedAt",p.confirmedAt).toString()
    }
    fun decode(raw:String):BillingPrivateProof?=runCatching{
        require(raw.length in 1..2048)
        val j=JSONObject(raw)
        require(j.keys().asSequence().toSet()==setOf("schema","streamId","registryRev","meter","accountEpoch","sourceEpoch",
            "bindingRev","bindingAt","identity","linkScope","counter","loadGeneration","selection","confirmedAt"))
        fun t(k:String)=j.get(k) as? String ?:error("Invalid private proof")
        fun n(k:String):Long{
            val v=j.get(k);require(v is Number && v.toDouble().isFinite() && v.toDouble()==v.toLong().toDouble())
            return v.toLong()
        }
        require(n("schema")==1L && n("meter") in 0L..1L)
        val c=BillingReviewContext(t("streamId"),n("registryRev"),n("meter").toInt(),t("accountEpoch"),t("sourceEpoch"),
            n("bindingRev"),n("bindingAt"),t("identity"),t("linkScope"),t("counter"),t("loadGeneration"),t("selection"))
        BillingPrivateProof(c,n("confirmedAt")).also{require(c.valid() && it.confirmedAt>=c.bindingAt)}
    }.getOrNull()
}
