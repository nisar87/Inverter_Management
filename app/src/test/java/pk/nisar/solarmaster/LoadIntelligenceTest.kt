package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*
import java.time.LocalDate

class LoadIntelligenceTest {
    private val day=LocalDate.of(2026,12,9)
    private val now=MeterAccounting.startOf(day)+12*3600_000L+30*60_000L
    private fun grid(at:Long=now,w:Double=1500.0)=GridPowerPoint(at,w,230.0,w/230,1.0,true,0,true)
    @Test fun residualRequiresComparableFreshCoherentRealPower() {
        val g=grid()
        val i=InputPowerPoint(now-10_000,500.0,231.0)
        val p=LoadIntelligence.residual(g,i,true,now)!!
        assertEquals(1000.0,p.watts,0.0)
        assertNull(LoadIntelligence.residual(g,i,false,now))
        assertNull(LoadIntelligence.residual(g,i.copy(atMs=now-60_000),true,now))
        assertNull(LoadIntelligence.residual(g.copy(faultBits=null),i,true,now))
        assertNull(LoadIntelligence.residual(g.copy(amps=0.0),i,true,now))
        assertNull(LoadIntelligence.residual(g.copy(refreshed=false),i,true,now))
        assertNull(LoadIntelligence.residual(g,i.copy(watts=2500.0),true,now))
        assertNull(LoadIntelligence.residual(g,i.copy(volts=190.0),true,now))
        assertNull(LoadIntelligence.residual(g,i.copy(watts=Double.NaN),true,now))
    }
    @Test fun coarseProviderClockRequiresEveryPossibleObservationTimeWithinSkew() {
        assertFalse(LoadIntelligence.minuteComparable(now,now,now+59_999))
        assertTrue(LoadIntelligence.minuteComparable(now+30_000,now,now+59_999))
        assertTrue(LoadIntelligence.minuteComparable(now,now,now+1_000))
        assertFalse(LoadIntelligence.minuteComparable(now,now,now-1))
    }
    private fun trace(w:Double,start:Long=now)= (0..4).map { ExternalPower(start+it*60_000L,w,100.0) }
    @Test fun ownerLabelledStablePatternAndAmbiguousReadings() {
        val s=LoadIntelligence.learnPump(trace(100.0),trace(1200.0,now+600_000))!!
        assertEquals(true,LoadIntelligence.possiblePump(trace(1200.0).first(),s))
        assertEquals(false,LoadIntelligence.possiblePump(trace(100.0).first(),s))
        assertNull(LoadIntelligence.possiblePump(trace(600.0).first(),s))
        assertNull(LoadIntelligence.possiblePump(trace(1200.0).first(),null))
        assertNull(LoadIntelligence.learnPump(trace(100.0),trace(220.0)))
        assertNull(LoadIntelligence.learnPump(trace(100.0),trace(1200.0).map { it.copy(toleranceW=800.0) }))
    }
    @Test fun episodesDoNotBridgeUnknownOrGaps() {
        val s=LoadIntelligence.learnPump(trace(100.0),trace(1200.0,now+600_000))!!
        val e=LoadIntelligence.episodes(trace(1200.0),s).single()
        assertEquals(4L,e.observedMinutes)
        assertEquals(1100.0,e.meanW,0.00001)
        assertEquals(1100.0 * 4 / 60 / 1000,e.observedKwh,0.00001)
        assertTrue(LoadIntelligence.episodes(trace(1200.0).mapIndexed { index,p -> if(index==2) p.copy(watts=600.0) else p },s).isEmpty())
        assertTrue(LoadIntelligence.episodes(trace(1200.0).filterIndexed { i,_ -> i==0 || i==4 },s).isEmpty())
    }
    @Test fun persistedEpisodesSplitAtUnknownSamplesRevisionChangesAndDeviceReplacement() {
        val s = PumpSignature(100.0,1200.0,200.0)
        val p = ExternalPower(now,1200.0,100.0)
        fun append(at: Long, previousSample: Long?, previous: pk.nisar.solarmaster.data.db.PumpEpisode?,
                   source: String = "a", revision: String = "1") =
            pk.nisar.solarmaster.data.db.PumpEpisode.observe(source,revision,s,p.copy(atMs=at),previousSample,previous)!!
        val first = append(now,null,null)
        val next = append(now+60_000,now,first)
        assertEquals(1100.0/60,next.energyWh,1e-8)
        assertEquals(2,next.samples)
        val cost = next.costAt(60.0)!!
        assertEquals(0.8,cost.start,1e-8)
        assertEquals(1.4,cost.endInclusive,1e-8)
        assertNull(next.costAt(null))
        assertNull(next.copy(toleranceW=null).costAt(60.0))
        assertEquals(1,append(now+80_000,now+70_000,next).samples)
        assertEquals(1,append(now+120_000,next.throughMs,next,source="b").samples)
        assertEquals(1,append(now+120_000,next.throughMs,next,revision="2").samples)
        assertEquals(1,append(now+200_000,next.throughMs,next).samples)
    }

    @Test fun unusualDemandNeedsDistinctCoveredReferenceDaysAndSustainedLoad() {
        val base=(1L..10L).flatMap { d -> (0..24).map { minute -> grid(MeterAccounting.startOf(day.minusDays(d))+12*3600_000L+minute*60_000L,500.0) } }
        val recent=(0..5).map { grid(now-(5-it)*60_000L,1800.0) }
        val a=LoadIntelligence.anomaly(base+recent,now)!!
        assertEquals(500.0,a.referenceW,0.0)
        assertEquals(10,a.referenceDays)
        assertNull(LoadIntelligence.anomaly(base.take(25)+recent,now))
        assertNull(LoadIntelligence.anomaly(base+recent.takeLast(2),now))
        assertNull(LoadIntelligence.anomaly(base+recent.map { it.copy(refreshed=false) },now))
        assertNull(LoadIntelligence.anomaly(base+recent.dropLast(1)+grid(now,500.0),now))
    }
}
