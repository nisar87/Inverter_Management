package pk.nisar.solarmaster

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.ApiException
import pk.nisar.solarmaster.data.Setting
import pk.nisar.solarmaster.data.Status
import pk.nisar.solarmaster.data.db.InverterOperation
import pk.nisar.solarmaster.data.db.OperationDao

/**
 * CP1-02 / AUD-03 through the production command door ([CommandRunner]) with fake ports: the record, lease, send, read-back and
 * result belong to one captured session; any change makes the operation NOT_SENT before sending, or uncertain after.
 */
class CommandRunnerTest {
    private val now = 1_800_000_000_000L

    /** Same semantics as the Room DAO's SQL (expected-phase transitions; restart recovery). */
    private class FakeDao : OperationDao {
        val rows = ArrayList<InverterOperation>()
        override fun reserve(operation: InverterOperation): Long { val id = rows.size + 1L; rows += operation.copy(id = id); return id }
        override fun transition(id: Long, expected: String, next: String, note: String): Int {
            val i = rows.indexOfFirst { it.id == id && it.state == expected }; if (i < 0) return 0
            rows[i] = rows[i].copy(state = next, note = note); return 1
        }
        override fun recover() {
            for (i in rows.indices) when (rows[i].state) {
                "PREPARED" -> rows[i] = rows[i].copy(state = "NOT_SENT", note = "Stopped before sending. Nothing was sent.")
                "REQUESTED", "ACCEPTED" -> rows[i] = rows[i].copy(state = "UNCONFIRMED", note = "Process stopped before confirmation")
            }
        }
        override fun prepared() = rows.filter { it.state == "PREPARED" && it.opId != null }
        override fun unconfirmed(setting: String) = rows.count { it.setting == setting && it.state == "UNCONFIRMED" }
        override fun byId(id: Long) = rows.firstOrNull { it.id == id }
        override fun recent() = rows.reversed()
        fun last() = rows.last()
    }

    private class FakeInverter(var value: String = "10", val options: List<String> = listOf("10", "20", "30")) : InverterPort {
        var writes = 0
        var onWrite: (String) -> Unit = { value = it }
        var afterWrite: () -> Unit = {}
        override fun settings(generation: String) = listOf(Setting("ac_charging_current", "AC charging", value, options, generation))
        override fun status(generation: String) = Status(0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0,
            0.0, 0.0, 0.0, 0.0, "", "", "", "", 1, 1_800_000_000_000L)
        override fun write(key: String, value: String, generation: String) { writes++; onWrite(value); afterWrite() }
    }

    private class Session(override val standalone: Boolean, override val generation: Long?, override val scope: String,
                          override val equipment: String?) : OperationSession {
        var live = true
        override fun current() = live
    }

    private class FakeLink(override val member: Boolean, var equipment: String? = "e".repeat(32)) : CommandLinkPort {
        var session: Session? = if (member) Session(false, 7, "linked:abc", null) else Session(true, null, "standalone", null)
        var refuse: String? = null
        val begun = ArrayList<String>(); val finished = ArrayList<Pair<String, String>>(); val reviewed = ArrayList<Pair<String, String>>()
        var onBegin: () -> Unit = {}
        override fun equipmentEnsure() = equipment
        override fun equipmentCurrent() = equipment
        override fun session(equipment: String?) = session?.let { Session(it.standalone, it.generation, it.scope, equipment).also { s -> session = s } }
        override fun begin(s: OperationSession, id: String, key: String, from: String, to: String): String? { if (s.standalone) return null; begun += id; onBegin(); return refuse }
        // Like production: nothing is published for a standalone session or one that is no longer current.
        override fun finish(s: OperationSession, id: String, outcome: String) { if (!s.standalone && s.current()) finished += id to outcome }
        override fun review(s: OperationSession, id: String, observed: String, alreadyReviewedIsOk: Boolean): String? { reviewed += id to observed; return null }
    }

    private fun runner(dao: FakeDao, inv: FakeInverter, link: FakeLink, gen: () -> String = { "g1" }) =
        CommandRunner(dao, inv, link, { now }, gen, { true }, { null }, readbackDelayMs = 0, newId = { "c-op-1" })

    private fun run(r: CommandRunner) = runCatching { runBlocking { r.execute(Source.MANUAL, "ac_charging_current", "10", "20", "g1") } }

    @Test fun standaloneWriteIsRecordedFirstAndConfirmedOnlyByItsOwnReadBack() {
        val dao = FakeDao(); val inv = FakeInverter(); val link = FakeLink(member = false)
        assertTrue(run(runner(dao, inv, link)).getOrThrow().confirmed)
        val op = dao.last()
        assertEquals("CONFIRMED", op.state); assertEquals("standalone", op.scope); assertEquals("e".repeat(32), op.equipmentId); assertEquals(1, inv.writes)
        assertTrue("nothing is published for a standalone phone", link.finished.isEmpty())
    }

    @Test fun linkedWriteBindsLeaseResultAndEquipmentToTheCapturedSession() {
        val dao = FakeDao(); val inv = FakeInverter(); val link = FakeLink(member = true)
        assertTrue(run(runner(dao, inv, link)).getOrThrow().confirmed)
        assertEquals(listOf("c-op-1"), link.begun); assertEquals(listOf("c-op-1" to "CONFIRMED"), link.finished)
        val op = dao.last(); assertEquals("linked:abc", op.scope); assertEquals(7L, op.authorityGen); assertEquals("e".repeat(32), op.equipmentId)
    }

    @Test fun authorityChangingAfterTheLeaseMeansNotSentAndNothingIsPublishedUnderTheNewAuthority() {
        val dao = FakeDao(); val inv = FakeInverter(); val link = FakeLink(member = true)
        link.onBegin = { link.session!!.live = false }
        val e = run(runner(dao, inv, link)).exceptionOrNull()!!
        assertTrue(e.message!!.contains("Nothing was sent"))
        assertEquals("NOT_SENT", dao.last().state); assertEquals(0, inv.writes); assertTrue(link.finished.isEmpty())
    }

    @Test fun configurationChangingAfterTheLeaseMeansNotSent() {
        val dao = FakeDao(); val inv = FakeInverter(); val link = FakeLink(member = true)
        var gen = "g1"; link.onBegin = { gen = "g2" }
        run(runner(dao, inv, link) { gen })
        assertEquals("NOT_SENT", dao.last().state); assertEquals(0, inv.writes)
        assertEquals("the lease is released under the session it was taken with", listOf("c-op-1" to "REJECTED"), link.finished)
    }

    @Test fun aRefusedLeaseIsNotSent() {
        val dao = FakeDao(); val inv = FakeInverter(); val link = FakeLink(member = true); link.refuse = "Another change is in progress."
        run(runner(dao, inv, link))
        assertEquals("NOT_SENT", dao.last().state); assertEquals(0, inv.writes)
    }

    @Test fun aMemberThatDoesNotKnowItsEquipmentIdentitySendsNothing() {
        val dao = FakeDao(); val inv = FakeInverter(); val link = FakeLink(member = true, equipment = null)
        run(runner(dao, inv, link))
        assertEquals("NOT_SENT", dao.last().state); assertTrue(link.begun.isEmpty()); assertEquals(0, inv.writes)
    }

    @Test fun aPhoneThatMayNotDecideRecordsNothing() {
        val dao = FakeDao(); val inv = FakeInverter(); val link = FakeLink(member = true); link.session = null
        assertTrue(run(runner(dao, inv, link)).isFailure); assertTrue(dao.rows.isEmpty()); assertEquals(0, inv.writes)
    }

    @Test fun aRefusalBeforeTheRequestLeavesThePhoneIsNotSentButATimeoutIsUncertain() {
        val dao = FakeDao(); val inv = FakeInverter(); val link = FakeLink(member = true)
        inv.onWrite = { throw ApiException(-1, "Safety limit: too many requests") }
        run(runner(dao, inv, link))
        assertEquals("NOT_SENT", dao.last().state); assertEquals(listOf("c-op-1" to "REJECTED"), link.finished)
        val dao2 = FakeDao(); val inv2 = FakeInverter(); val link2 = FakeLink(member = true)
        inv2.onWrite = { throw java.net.SocketTimeoutException("lost acknowledgement") }
        run(runner(dao2, inv2, link2))
        assertEquals("UNCONFIRMED", dao2.last().state); assertEquals(listOf("c-op-1" to "UNCONFIRMED"), link2.finished)
        assertTrue("no automatic retry", inv2.writes == 1)
        val again = run(runner(dao2, inv2, link2)).exceptionOrNull()!!
        assertTrue("an uncertain write blocks the next write of that setting", again.message!!.contains("never confirmed"))
        assertEquals(1, inv2.writes)
    }

    @Test fun authorityLostAfterSendingLeavesTheResultUncertainAndUnpublished() {
        val dao = FakeDao(); val inv = FakeInverter(); val link = FakeLink(member = true)
        inv.afterWrite = { link.session!!.live = false }
        assertFalse(run(runner(dao, inv, link)).getOrThrow().confirmed)
        assertEquals("UNCONFIRMED", dao.last().state)
        assertTrue("an old operation's result is never published under a different authority", link.finished.isEmpty())
    }

    @Test fun equipmentMatchingTheRequestedValueIsNotEnoughWithoutThisRunsReadBack() {
        // The inverter already shows 20 (someone else changed it) but this run's write failed uncertainly: still uncertain.
        val dao = FakeDao(); val inv = FakeInverter(); val link = FakeLink(member = false)
        inv.onWrite = { inv.value = "20"; throw java.io.IOException("reset") }
        run(runner(dao, inv, link))
        assertEquals("UNCONFIRMED", dao.last().state)
    }

    @Test fun reviewReadsFreshNeverConfirmsAndRefusesReplacementEquipment() {
        val dao = FakeDao(); val inv = FakeInverter(); val link = FakeLink(member = true)
        inv.onWrite = { throw java.net.SocketTimeoutException() }
        run(runner(dao, inv, link)); val id = dao.last().id
        link.equipment = "f".repeat(32)
        val replaced = runCatching { runBlocking { runner(dao, inv, link).review(id, "c-op-1", "ac_charging_current", "20", "g1", null) } }
        assertTrue(replaced.exceptionOrNull()!!.message!!.contains("replaced")); assertEquals("UNCONFIRMED", dao.last().state)
        link.equipment = "e".repeat(32)
        val note = runBlocking { runner(dao, inv, link).review(id, "c-op-1", "ac_charging_current", "20", "g1", null) }
        assertEquals("REVIEWED", dao.last().state); assertTrue(note.contains("Not counted as confirmed"))
        assertEquals(listOf("c-op-1" to "10"), link.reviewed); assertEquals("a review never writes to the inverter", 1, inv.writes)
    }

    @Test fun aSharedChangeAimedAtEarlierEquipmentIsNotReviewedOnThisPhone() {
        val dao = FakeDao(); val inv = FakeInverter(); val link = FakeLink(member = true)
        val r = runCatching { runBlocking { runner(dao, inv, link).review(null, "c-old", "ac_charging_current", "20", "g1", "a".repeat(32)) } }
        assertTrue(r.isFailure); assertTrue(link.reviewed.isEmpty())
    }

    @Test fun restartReleasesOnlyLeasesRecordedUnderTheSameScopeAndAuthority() {
        val dao = FakeDao(); val link = FakeLink(member = true)
        fun op(state: String, scope: String, gen: Long, opId: String) = InverterOperation(generation = "g1", time = now, source = "MANUAL", setting = "k",
            oldValue = "1", requested = "2", dataAge = 0, state = state, note = "", opId = opId, scope = scope, authorityGen = gen)
        dao.reserve(op("PREPARED", "linked:abc", 7, "same")); dao.reserve(op("PREPARED", "linked:other", 7, "other-install"))
        dao.reserve(op("PREPARED", "linked:abc", 6, "old-authority")); dao.reserve(op("REQUESTED", "linked:abc", 7, "maybe-sent"))
        CommandRunner(dao, FakeInverter(), link, { now }, { "g1" }, { true }, { null }, background = { it() }).recover()
        assertEquals(listOf("same" to "REJECTED"), link.finished)
        assertEquals(listOf("NOT_SENT", "NOT_SENT", "NOT_SENT", "UNCONFIRMED"), dao.rows.map { it.state })
    }
}
