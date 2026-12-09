package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.Status

class HomePowerEvidenceTest {
    private val zone=MeterAccounting.zone
    private val time=VendorObservation.timestampMs("12:00 9-Dec-26",zone)!!
    private val now=time+60_000L
    private fun status()=Status(acVolt=230.0,acFreq=50.0,acWatt=400.0,acAmp=2.0,outVolt=230.0,outFreq=50.0,
        pvVolt=300.0,pvWatt=1800.0,pvAmp=6.0,pvEff=0.0,temp1=40.0,temp2=42.0,fan=0.0,
        loadW=900.0,loadVA=950.0,loadPct=28.0,loadA=4.0,battVolt=24.0,battPct=80.0,
        chgA=12.0,chgW=288.0,disA=0.0,disW=0.0,mode="Battery",error="",chargeMode="Solar first",
        lastUpdate="12:00 9-Dec-26",updateAgeMin=1,fetchedAt=time+30_000,
        observedPvW=1800.0,observedLoadW=900.0,observedAcW=400.0,observedBattV=24.0,
        observedChargeA=12.0,observedDischargeA=0.0,observedSoc=80.0,observedTempsC=listOf(40.0,42.0))
    private fun read(s:Status?,at:Long=now,demo:Boolean=false)=HomePowerEvidence.fromStatus(s,at,zone,demo)
    @Test fun freshValidatedMeasurementsOnly(){
        val p=read(status())
        assertEquals(HomeReadingQuality.LIVE,p.quality)
        assertEquals(1800.0,p.solarW!!,0.0)
        assertEquals(288.0,p.batteryDcW!!,0.0)
        assertEquals(400.0,p.inverterGridW!!,0.0)
        assertEquals(42.0,p.inverterTemperatureC!!,0.0)
    }
    @Test fun staleSourceOrTransportSuppressesCurrentReadings(){
        for(p in listOf(read(status(),time+181_000),read(status().copy(updateAgeMin=5)),
            read(status().copy(lastUpdate="invalid")),read(status().copy(fetchedAt=now+1)),
            read(status().copy(fetchedAt=time-1)))){
            assertEquals(HomeReadingQuality.STALE,p.quality)
            assertNull(p.solarW);assertNull(p.inverterGridW);assertNull(p.reportedPct)
        }
    }
    @Test fun missingObservedValuesDoNotUseLegacyDefaults(){
        val p=read(status().copy(observedPvW=null,observedAcW=null,observedLoadW=null,observedBattV=null,observedSoc=null))
        assertEquals(HomeReadingQuality.PARTIAL,p.quality)
        assertNull(p.solarW);assertNull(p.inverterGridW);assertNull(p.inverterLoadW);assertNull(p.batteryDcW);assertNull(p.reportedPct)
    }
    @Test fun measuredZeroDoesNotClaimBreakerIsOff(){
        val p=read(status().copy(observedAcW=0.0,acKnown=false,observedPvW=0.0,observedLoadW=0.0))
        assertEquals(HomeReadingQuality.LIVE,p.quality)
        assertEquals(0.0,p.inverterGridW!!,0.0)
        assertEquals(0.0,p.solarW!!,0.0)
    }
    @Test fun contradictoryAndNonfiniteChannelsStayUnknown(){
        val p=read(status().copy(observedPvW=Double.NaN,observedAcW=-1.0,observedLoadW=Double.POSITIVE_INFINITY,
            observedChargeA=10.0,observedDischargeA=8.0,observedTempsC=listOf(Double.NaN,1000.0),observedSoc=101.0))
        assertEquals(HomeReadingQuality.PARTIAL,p.quality)
        assertNull(p.solarW);assertNull(p.inverterGridW);assertNull(p.inverterLoadW);assertNull(p.batteryDcW)
        assertNull(p.inverterTemperatureC);assertNull(p.reportedPct)
    }
    @Test fun measuredDischargeUsesDcDirectionAndMissingCurrentDoesNotBecomeIdle(){
        assertEquals(-240.0,read(status().copy(observedChargeA=0.0,observedDischargeA=10.0)).batteryDcW!!,0.0)
        assertNull(read(status().copy(observedDischargeA=null)).batteryDcW)
        assertEquals(0.0,read(status().copy(observedChargeA=0.0)).batteryDcW!!,0.0)
    }
    @Test fun demoIsExplicitAndNoDataIsUnavailable(){
        assertEquals(HomeReadingQuality.UNAVAILABLE,read(null).quality)
        val demo=read(status().copy(lastUpdate="just now",observedPvW=null),demo=true)
        assertEquals(HomeReadingQuality.DEMO,demo.quality);assertNull(demo.reportedAt)
        assertEquals(1800.0,demo.solarW!!,0.0)
    }
}
