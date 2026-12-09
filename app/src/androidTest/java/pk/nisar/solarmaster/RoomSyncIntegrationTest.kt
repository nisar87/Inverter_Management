package pk.nisar.solarmaster

import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.RoomSyncStore
import pk.nisar.solarmaster.data.Store
import pk.nisar.solarmaster.data.db.*
import java.net.HttpURLConnection
import java.net.URL

/**
 * ARCH-13: the real Room tables and the real SharedPreferences-backed Store, driven by the real sync engine against the REAL Node
 * server (started by the workflow, reached from the emulator at 10.0.2.2). A second phone is the in-memory store. Nothing is faked
 * on the path that matters: SQL ordering, transactions, the committed cursor and the server's own refusals are all real.
 */
class RoomSyncIntegrationTest {
    private val args = InstrumentationRegistry.getArguments()
    private val port = args.getString("serverPort")
    private val base get() = "http://10.0.2.2:$port"
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext

    private class Http(val base: String) : Transport {
        override fun call(method: String, path: String, deviceToken: String?, jsonBody: String?): HttpReply {
            val c = URL(base + path).openConnection() as HttpURLConnection
            c.requestMethod = method; c.connectTimeout = 5000; c.readTimeout = 10000
            deviceToken?.let { c.setRequestProperty("X-Device-Token", it) }
            if (method != "GET") { c.doOutput = true; c.setRequestProperty("Content-Type", "application/json"); c.outputStream.use { it.write((jsonBody ?: "{}").toByteArray()) } }
            val code = c.responseCode
            return HttpReply(code, (if (code < 400) c.inputStream else c.errorStream)?.bufferedReader()?.readText() ?: "")
        }
    }
    private fun t() = Http(base)
    private fun ownerCode(): String {
        val login = JSONObject(t().call("POST", "/api/login", null, JSONObject().put("passcode", "abcdef").toString()).body)
        val c = URL("$base/api/authority/pair").openConnection() as HttpURLConnection
        c.requestMethod = "POST"; c.doOutput = true; c.setRequestProperty("Authorization", "Bearer " + login.getString("token")); c.setRequestProperty("Content-Type", "application/json")
        c.outputStream.use { it.write("{}".toByteArray()) }
        return JSONObject(c.inputStream.bufferedReader().readText()).getString("code")
    }
    private class Phone(val id: String, val link: DeviceLink)
    private fun pair(id: String, code: String): Phone {
        val r = DeviceLink.redeem(t(), code, id, id); assertTrue("pairing failed: ${r.reason}", r.ok)
        val token = r.value!!.token
        return Phone(r.value!!.deviceId, DeviceLink(t(), { token }))
    }

    private lateinit var db: HistoryDatabase
    @Before fun setUp() {
        assumeTrue("needs the test server (serverPort argument)", port != null)
        Store.init(ctx); History.init(ctx)
        db = History.meterDatabase()!!; db.clearAllTables()
        Store.quiet("sync_legacy_done", "test")
    }
    @After fun tearDown() { if (port != null) db.clearAllTables() }

    private fun masterAndSecond(): Triple<Phone, Phone, Long> {
        val master = pair("emu-master-0001", ownerCode())
        val gen = master.link.status().value!!.generation; assertTrue(master.link.heartbeat(gen).ok)
        return Triple(master, pair("emu-second-0002", master.link.createPairingCode().value!!.code), gen)
    }
    private fun seedMaster() {
        val m = db.meterJournal()
        m.insert(MeterJournalRow(atMs = 1_790_000_000_000L, kind = "selection", meter = 0, value = 0, generation = 0, periodStart = "", uncertainty = 0))
        val sel = m.selectionAt(1_790_000_000_000L)!!.id
        m.insert(MeterJournalRow(atMs = 1_790_000_100_000L, kind = "observation", meter = 0, value = 123_456, generation = sel, periodStart = "", uncertainty = 0))
        db.bills().add(BillRecord(meter = 0, revision = 1, previousId = null, savedAt = 1_790_000_000_000L, provenance = "confirmed_entry",
            details = BillDetails("2026-12-01", 412, 1825050, null, 9000, "Protected", null, 1200, null, null)))
    }

    @Test fun realRoomTablesRoundTripThroughTheRealServerToASecondPhoneAndBackWithoutDuplicates() {
        val (master, second, gen) = masterAndSecond()
        seedMaster()
        val roomA = RoomSyncStore("emu-master-0001", "scopeA")
        val rep = SharedSyncEngine(master.link, roomA, master.id, { gen }, { true }).cycle()
        assertTrue(rep.error, rep.ok); assertEquals(3, rep.pushed)
        val mem = MemStore()
        val got = SharedSyncEngine(second.link, mem, second.id, { null }, { false }).cycle()
        assertTrue(got.error, got.ok); assertEquals(3, got.applied)
        assertEquals(1, mem.bills.size); assertEquals(2, mem.meter.size)
        // The second phone adds an inspection; the real Room store receives it exactly once, however often we sync.
        mem.maint += PortableMaint("WATER", 1_790_000_000_500L, "inspection", "2027-01-01", 30, "2026-12-09", "ok", "", "topped up", "flooded")
        SharedSyncEngine(second.link, mem, second.id, { null }, { false }).cycle()
        repeat(3) { SharedSyncEngine(master.link, roomA, master.id, { gen }, { true }).cycle() }
        assertEquals(1, db.maintenance().pendingAfter(0, 50).size)
        assertEquals(2, db.meterJournal().pendingAfter(0, 50).size); assertEquals(1, db.bills().pendingAfter(0, 50).size)
        // A fresh scope (another installation, or a reinstall) starts from nothing and still converges without repeating anything on the server.
        db.clearAllTables()
        val again = SharedSyncEngine(master.link, RoomSyncStore("emu-master-0001", "scopeB"), master.id, { gen }, { true }).cycle()
        assertTrue(again.error, again.ok); assertEquals(0, again.pushed); assertEquals(4, again.applied)
        assertEquals(2, db.meterJournal().pendingAfter(0, 50).size)
    }

    @Test fun anInterruptedPullKeepsTheCursorBehindWhatWasCommittedAndTheNextRunFinishes() {
        val (master, second, gen) = masterAndSecond()
        seedMaster()
        SharedSyncEngine(master.link, RoomSyncStore("emu-master-0001", "src"), master.id, { gen }, { true }).cycle()
        val room = RoomSyncStore("emu-second-0002", "dst")
        var calls = 0
        val cut = SharedSyncEngine(second.link, room, second.id, { null }, { false }, valid = { ++calls < 3 }).cycle()
        assertTrue("the run reports itself as incomplete", cut.partial || cut.applied < 3)
        val full = SharedSyncEngine(second.link, room, second.id, { null }, { false }).cycle()
        assertTrue(full.error, full.ok)
        assertEquals("every record exactly once after the interruption", 2, db.meterJournal().pendingAfter(0, 50).size)
        assertEquals(1, db.bills().pendingAfter(0, 50).size)
        val third = SharedSyncEngine(second.link, room, second.id, { null }, { false }).cycle()
        assertEquals(0, third.applied)
    }

    @Test fun readsAreOrderedByTimeNotArrivalSoALateRecordFromAnotherPhoneNeverBecomesTheLatest() {
        val m = db.meterJournal()
        m.insert(MeterJournalRow(atMs = 2_000, kind = "selection", meter = 1, value = 0, generation = 0, periodStart = "", uncertainty = 0))
        m.insert(MeterJournalRow(atMs = 1_000, kind = "selection", meter = 0, value = 0, generation = 0, periodStart = "", uncertainty = 0))   // arrives later, happened earlier
        assertEquals(1, m.latest("selection")!!.meter)
        assertEquals(0, m.latestFor("selection", 0)!!.meter)
    }

    @Test fun portableSelectionsResolveWithoutGuessingAndConflictsBlockBudget(){
        val m=db.meterJournal()
        Store.quiet("meter_selection_review",false);Store.quiet("meter_allocation_review_at",0L)
        val room=RoomSyncStore("emu-master-0001","selectionIdentity")
        val at=1_790_000_000_000L
        val a=SelectionIdentity.newId();val b=SelectionIdentity.newId()
        try{
            assertEquals(Applied.INSERTED,room.applyMeter(PortableMeterRow(0,"selection",at,0,0,a,0,"phone-other",a)))
            assertEquals(Applied.INSERTED,room.applyMeter(PortableMeterRow(0,"observation",at+1000,1000,at,"",0,"phone-other",a)))
            assertEquals(m.selectionsByPortable(a).single().id,m.latest("observation")!!.generation)
            assertEquals(Applied.CONFLICT,room.applyMeter(PortableMeterRow(1,"selection",at,0,0,b,0,"phone-other",b)))
            assertTrue(Store.b("meter_selection_review",false))
            assertEquals(Applied.CONFLICT,room.applyMeter(PortableMeterRow(0,"observation",at+2000,1010,at,"",0,"phone-other")))
            assertEquals(2,m.selectionsAt(at).size)
            val blocked=MeterSnapshot(active=0,allowances=listOf(MeterAllowance(WindowUsage(0,0,true),WindowUsage(0,0,true),null)),
                lastCounterAt=at+1000,selectedAt=at,error="review")
            assertNull(blocked.current(0,at+1000))
        }finally{Store.quiet("meter_selection_review",false);Store.quiet("meter_allocation_review_at",0L)}
    }

    @Test fun twoPhonesRecordingDifferentValuesForTheSameFactAreFlaggedNotMerged() {
        val (master, second, gen) = masterAndSecond()
        db.maintenance().insert(MaintenanceRow(task = "WATER", atMs = 1_790_000_000_500L, kind = "inspection", dueDate = "2027-01-01", intervalDays = 30, lastChecked = "2026-12-09", outcome = "ok", reason = "", note = "mine", profile = "flooded"))
        val room = RoomSyncStore("emu-master-0001", "scopeC")
        val mem = MemStore(); mem.maint += PortableMaint("WATER", 1_790_000_000_500L, "inspection", "2027-01-01", 30, "2026-12-09", "ok", "", "theirs", "flooded")
        SharedSyncEngine(second.link, mem, second.id, { null }, { false }).cycle()
        SharedSyncEngine(master.link, room, master.id, { gen }, { true }).cycle()
        assertEquals("the local row is untouched", 1, db.maintenance().pendingAfter(0, 50).size)
        assertTrue("the disagreement is on record for a person to settle", room.conflicts().isNotEmpty())
    }
}
