package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*

class WorkPermissionTest {
    private val state=AuthorityState("phone-test",4,"active",0,true,"KEEP_OFF",2,null,"phone-test",true)
    private val permission=WorkPermission("https://solar.example.com","token-fingerprint",1000,WorkLease(4,"phone-test",15000,0))
    private fun valid(now:Long=1000,s:AuthorityState?=state,origin:String=permission.origin,key:String=permission.credential)=
        permission.valid(now,origin,key,s)
    @Test fun localWorkDoesNotDependOnManualIntent(){
        for(mode in listOf("AUTO","KEEP_ON","KEEP_OFF"))assertTrue(valid(s=state.copy(intentMode=mode)))
    }
    @Test fun timeIsMeasuredFromRequestAndExpiresAtBoundary(){
        assertTrue(valid(15999));assertFalse(valid(16000));assertFalse(valid(999))
    }
    @Test fun identityAndGenerationMustMatch(){
        assertFalse(valid(origin="https://elsewhere.example.com"));assertFalse(valid(key="other"))
        assertFalse(valid(s=state.copy(generation=5)));assertFalse(valid(s=state.copy(you="other")))
        assertFalse(valid(s=state.copy(controllerId="other")))
    }
    @Test fun unhealthyOrTransferringStatusCannotGrantPermission(){
        for(s in listOf(null,state.copy(state="transferring"),state.copy(controllerHealthy=false),
            state.copy(youAreController=false),state.copy(state="journal_fault")))assertFalse(valid(s=s))
    }
    @Test fun knownMembersCannotClearMembershipAsStandalone(){
        assertFalse(MembershipDeparture.mayUseStandalone(true));assertTrue(MembershipDeparture.mayUseStandalone(false))
    }
}
