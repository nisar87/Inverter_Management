package pk.nisar.solarmaster

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*

class BillingProofPolicyTest{
    private val at=1_800_000_000_000L
    private val v=BillingReviewContext("a".repeat(32),3,0,"b".repeat(32),"c".repeat(32),2,at,
        "d".repeat(64),"e".repeat(64),"f".repeat(64),"load-one","sel-"+"a".repeat(32))
    private val p=BillingPrivateProof(v,at+1000)
    private val registry=BillingRegistryView(v.streamId,4,listOf(
        BillingMeterEvidence(0,BillingBinding(v.accountEpoch,v.sourceEpoch,at,2),null,emptyList()),
        BillingMeterEvidence(1,null,null,emptyList())))
    @Test fun onlyExplicitUnchangedReviewCreatesProof(){
        assertEquals(p,BillingProofPolicy.confirm(v,v,true,p.confirmedAt))
        assertNull(BillingProofPolicy.confirm(v,v,false,p.confirmedAt))
        assertNull(BillingProofPolicy.confirm(v,null,true,p.confirmedAt))
        assertNull(BillingProofPolicy.confirm(v,v.copy(selectionId="sel-"+"b".repeat(32)),true,p.confirmedAt))
        assertNull(BillingProofPolicy.confirm(v,v.copy(registryRev=4),true,p.confirmedAt))
        assertNull(BillingProofPolicy.confirm(v,v,true,at-1))
    }
    @Test fun storedProofIsStrictAndDoesNotContainRawAccountNumber(){
        val raw=BillingProofPolicy.encode(p)
        assertEquals(p,BillingProofPolicy.decode(raw))
        assertNull(BillingProofPolicy.decode(JSONObject(raw).put("meter","0").toString()))
        assertNull(BillingProofPolicy.decode(JSONObject(raw).put("consumerId","synthetic").toString()))
        assertNull(BillingProofPolicy.decode(JSONObject(raw).put("confirmedAt",at-1).toString()))
    }
    @Test fun tokenSourceAccountOrBindingChangesInvalidateProof(){
        fun matches(r:BillingRegistryView=registry,id:String=v.privateIdentityDigest,scope:String=v.linkScope,load:String=v.loadGeneration)=
            BillingProofPolicy.matches(p,r,id,scope,load,at+2000)
        assertTrue(matches())
        assertFalse(matches(id="1".repeat(64)));assertFalse(matches(scope="2".repeat(64)));assertFalse(matches(load="changed"))
        assertFalse(matches(r=registry.copy(streamId="3".repeat(32))))
        assertFalse(matches(r=registry.copy(rev=1)))
        val old=registry.meters[0]
        assertFalse(matches(r=registry.copy(meters=listOf(old.copy(binding=old.binding!!.copy(rev=4)),registry.meters[1]))))
    }
}
