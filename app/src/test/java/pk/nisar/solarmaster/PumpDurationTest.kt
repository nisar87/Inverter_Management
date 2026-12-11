package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*

class PumpDurationTest {
    private val min = 60_000L
    private val now = 1_800_000_000_000L
    /** Runs of the given lengths, one every two hours, ending with the last one just finished. */
    private fun runs(vararg minutes: Int): List<EpisodeSpan> {
        var end = now - 10 * min
        return minutes.reversed().map { m -> val e = EpisodeSpan(end - m * min, end); end -= m * min + 120 * min; e }.reversed()
    }

    @Test fun ordinaryRunsRaiseNothing() = assertTrue(PumpDuration.assess(runs(20, 22, 19, 21, 20, 23, 21), now).isEmpty())

    @Test fun aMuchLongerRunIsFlaggedAgainstItsOwnHistory() {
        val out = PumpDuration.assess(runs(20, 22, 19, 21, 20, 23, 90), now)
        assertEquals(1, out.size)
        val a = out.single()
        assertEquals(90, a.observedMin); assertEquals(20, a.typicalMin); assertEquals(6, a.referenceEpisodes)
        assertEquals(40, a.thresholdMin)
    }
    @Test fun needsEnoughEarlierRunsBeforeJudging() = assertTrue(PumpDuration.assess(runs(20, 22, 19, 21, 120), now).isEmpty())
    @Test fun smallOvershootOfAShortRunIsNotAnAlert() = assertTrue(PumpDuration.assess(runs(4, 5, 4, 5, 4, 5, 12), now).isEmpty())   // 12 min < median + 10
    @Test fun aLongRunDoesNotHideALaterLongRun() {
        val out = PumpDuration.assess(runs(20, 20, 20, 20, 20, 90, 95), now)
        assertEquals(listOf(90, 95), out.map { it.observedMin })        // the second is judged against the runs before it, including the first long one
    }
    @Test fun olderThanThreeDaysIsNotReraised() {
        val old = runs(20, 22, 19, 21, 20, 23, 90).map { EpisodeSpan(it.fromMs - 4 * 86_400_000L, it.throughMs - 4 * 86_400_000L) }
        assertTrue(PumpDuration.assess(old, now).isEmpty())
    }
    @Test fun brokenSpansAreIgnored() {
        val bad = listOf(EpisodeSpan(0, 5), EpisodeSpan(now + 10 * min, now + 90 * min), EpisodeSpan(now - 5 * min, now - 5 * min))
        assertTrue(PumpDuration.assess(bad + runs(20, 22, 19, 21, 20, 23), now).isEmpty())
    }
    @Test fun overlappingEarlierRunIsNotReference() {
        val spans = runs(20, 20, 20, 20, 20, 20) + EpisodeSpan(now - 200 * min, now - 5 * min)        // starts inside earlier runs' timeline
        val out = PumpDuration.assess(spans, now)
        assertTrue(out.all { it.referenceEpisodes >= PumpDuration.MIN_REFERENCE })
    }

    // ---- persistence ----
    private fun alert(from: Long, ack: Boolean = false) = DurationAlert(from, from + 90 * min, 90, 21, 44, 6, ack)

    @Test fun encodingRoundTripsAndRejectsDamage() {
        val a = alert(1_000_000L)
        assertEquals(a, PumpDurationAlerts.decode(PumpDurationAlerts.encode(a)))
        for (bad in listOf("", "junk", "1|2|3", "5|3|1|1|1|1|0", "0|10|1|1|1|1|0", "1|2|x|1|1|1|0", "1|2|3|1|1|1|2"))
            assertNull(bad, PumpDurationAlerts.decode(bad))
        assertEquals(2, PumpDurationAlerts.parse(PumpDurationAlerts.serialize(listOf(alert(1_000_000L), alert(2_000_000L))) + "\nnonsense").size)
    }
    @Test fun alertsPersistUntilAcknowledgedAndAcknowledgementSticks() {
        var stored = PumpDurationAlerts.merge(emptyList(), listOf(alert(1_000_000L)))
        assertEquals(1, PumpDurationAlerts.unacknowledged(stored).size)
        stored = PumpDurationAlerts.merge(stored, emptyList())                      // the run falls out of the window: still shown
        assertEquals(1, PumpDurationAlerts.unacknowledged(stored).size)
        stored = PumpDurationAlerts.acknowledge(stored, 1_000_000L)
        assertTrue(PumpDurationAlerts.unacknowledged(stored).isEmpty())
        stored = PumpDurationAlerts.merge(stored, listOf(alert(1_000_000L, ack = false).copy(observedMin = 120)))   // the run is seen again, longer
        assertTrue(PumpDurationAlerts.unacknowledged(stored).isEmpty())
        assertEquals(120, stored.single().observedMin)
        stored = PumpDurationAlerts.merge(stored, listOf(alert(9_000_000L)))
        assertEquals(listOf(9_000_000L), PumpDurationAlerts.unacknowledged(stored).map { it.fromMs })
    }
    @Test fun storeIsBounded() {
        val many = (1..100).map { alert(it * 1_000_000L) }
        assertEquals(PumpDuration.KEEP, PumpDurationAlerts.merge(emptyList(), many).size)
        assertEquals(100_000_000L, PumpDurationAlerts.merge(emptyList(), many).last().fromMs)
    }
}
