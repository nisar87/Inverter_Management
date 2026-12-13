package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.Status

class AlertStatePolicyTest {
    private val at=VendorObservation.timestampMs("12:00 9-Dec-26",MeterAccounting.zone)!!
    private val now=at+60_000L
    private val idle=AlertLatch(false,0,0)
    private val active=AlertLatch(true,at,at)
    private fun step(old:AlertLatch,condition:AlertCondition,t:Long=now,sustain:Long=0,repeat:Long?=null)=
        AlertStatePolicy.evaluate(old,condition,t,sustain,repeat)
    private fun status()=Status(acVolt=230.0,acFreq=50.0,acWatt=400.0,acAmp=2.0,outVolt=230.0,outFreq=50.0,
        pvVolt=300.0,pvWatt=1800.0,pvAmp=6.0,pvEff=0.0,temp1=40.0,temp2=42.0,fan=0.0,
        loadW=900.0,loadVA=950.0,loadPct=28.0,loadA=4.0,battVolt=24.0,battPct=80.0,
        chgA=12.0,chgW=288.0,disA=0.0,disW=0.0,mode="Battery",error="",chargeMode="Solar first",
        lastUpdate="12:00 9-Dec-26",updateAgeMin=1,fetchedAt=at+30_000,
        observedPvW=1800.0,observedLoadW=900.0,observedAcW=400.0,observedBattV=24.0,
        observedChargeA=12.0,observedDischargeA=0.0,observedSoc=80.0,observedTempsC=listOf(40.0,42.0),alertMissing=emptyList())
    private fun evidence(s:Status=status(),t:Long=now)=AlertObservation.of(s,t,MeterAccounting.zone)
    @Test fun missingEvidenceCannotClearOrRepeatActiveAlarm(){
        val r=step(active,AlertCondition.UNKNOWN,now,repeat=1)
        assertTrue(r.state.active);assertEquals(AlertTransition.NONE,r.transition)
        assertEquals(AlertTransition.RECOVERED,step(r.state,AlertCondition.CLEAR).transition)
    }
    @Test fun unknownInterruptsPendingSustainedCondition(){
        val first=step(idle,AlertCondition.ACTIVE,sustain=60_000).state
        val unknown=step(first,AlertCondition.UNKNOWN,now+30_000,60_000)
        val resumed=step(unknown.state,AlertCondition.ACTIVE,now+120_000,60_000)
        assertFalse(resumed.state.active);assertEquals(AlertTransition.NONE,resumed.transition)
        assertEquals(AlertTransition.START,step(resumed.state,AlertCondition.ACTIVE,now+180_000,60_000).transition)
    }
    @Test fun existingRepeatAndExplicitDisableArePreserved(){
        assertEquals(AlertTransition.REPEAT,step(active,AlertCondition.ACTIVE,now,repeat=60_000).transition)
        assertEquals(AlertTransition.NONE,step(active,AlertCondition.ACTIVE,now,repeat=120_000).transition)
        val disabled=AlertStatePolicy.evaluate(active,AlertCondition.ACTIVE,now,0,null,false)
        assertFalse(disabled.state.active);assertEquals(AlertTransition.NONE,disabled.transition)
    }
    @Test fun clockRollbackDoesNotImmediatelyTriggerSustainedWarning(){
        val future=AlertLatch(false,now+1000,now+1000)
        val r=step(future,AlertCondition.ACTIVE,sustain=60_000)
        assertEquals(now,r.state.since);assertEquals(AlertTransition.NONE,r.transition)
    }
    @Test fun staleOrMalformedSourceCannotProvideElectricalMeasurements(){
        for(s in listOf(status().copy(lastUpdate="invalid"),status().copy(updateAgeMin=5),
            status().copy(fetchedAt=now+1),status().copy(fetchedAt=at-1))){
            val r=evidence(s)
            assertFalse(r.fresh);assertNull(r.load);assertNull(r.acVoltage);assertNull(r.temperature)
            assertNull(r.faultText)
        }
        val old=evidence(status().copy(updateAgeMin=15,fetchedAt=at+15*60_000),at+15*60_000)
        assertEquals(15L,old.ageMinutes!!);assertFalse(old.fresh);assertNull(old.batteryVoltage)
    }
    @Test fun missingChannelsAreUnknownButMeasuredZeroRemainsZero(){
        val r=evidence(status().copy(acVolt=0.0,acKnown=false,observedPvW=null,observedBattV=null,
            observedLoadW=0.0,observedTempsC=emptyList(),alertMissing=listOf("PV_Volt","Dev_Error","Inv_Fan")))
        assertNull(r.acVoltage);assertNull(r.pv);assertNull(r.pvVoltage);assertNull(r.batteryVoltage)
        assertNull(r.temperature);assertNull(r.faultText);assertNull(r.fan)
        assertEquals(0.0,r.load!!,0.0)
        assertEquals(AlertCondition.UNKNOWN,r.condition(r.pv){it<20})
        assertEquals(AlertCondition.ACTIVE,r.condition(r.load){it==0.0})
        assertEquals(0.0,evidence(status().copy(acVolt=0.0)).acVoltage!!,0.0)
    }
    @Test fun legacyAlertFieldMetadataIsNotTrustedAndRequiredFieldsRemainIndependent(){
        val legacy=evidence(status().copy(alertMissing=null))
        assertNull(legacy.acVoltage);assertNull(legacy.pvVoltage);assertNull(legacy.chargeW)
        assertNull(legacy.frequency);assertNull(legacy.faultText)
        assertEquals(900.0,legacy.load!!,0.0)
        val optional=evidence(status().copy(alertMissing=listOf("Inv_Fan"),missing=emptyList()))
        assertNull(optional.fan);assertEquals(230.0,optional.acVoltage!!,0.0)
    }
    @Test fun strictRawVoltageAndFrequencyParsingRejectMalformedInsteadOfInventingZero(){
        assertEquals(0.0,VendorObservation.voltageReading("0 V")!!,0.0)
        assertEquals(235.2,VendorObservation.voltageReading("235.2V")!!,0.0)
        assertEquals(510.0,VendorObservation.voltageReading("510 V")!!,0.0)
        assertEquals(49.9,VendorObservation.frequencyReading("49.9 Hz")!!,0.0)
        for(s in listOf("","n/a","bad 230V","-1 V","NaN","230 V / 240 V")){
            assertNull(VendorObservation.voltageReading(s))
        }
    }
    @Test fun wordsThatMeanNoFaultNeverRaiseAFaultWarningButRealFaultTextDoes(){
        for(ok in listOf("","No Error","no error","No Fault","none","Normal","OK","00")){
            assertEquals("'$ok' means healthy","",evidence(status().copy(error=ok)).faultText)
        }
        assertEquals("Fault 07",evidence(status().copy(error="Fault 07")).faultText)
        assertEquals("Grid Line Fail",evidence(status().copy(error="Grid Line Fail")).faultText)
    }
}
