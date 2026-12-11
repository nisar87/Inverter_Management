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
import pk.nisar.solarmaster.data.MinuteSyncEngine
import androidx.room.Room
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
        val roomA = RoomSyncStore("emu-master-0001", "scopeA") { _, _ -> true /* bills seeded as confirmed by this controller */ }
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

    /**
     * Item 4: first and recurring bills for BOTH meters, each bound to its account, through real Room and the real server; then an
     * account replacement on meter 1: a bill confirmed under the retired account is held on the controller and refused by the
     * server, the new account's bill is accepted, and the second phone receives exactly the accepted bills.
     */
    @Test fun firstAndRecurringBillsForBothMetersSurviveAnAccountReplacement() {
        val (master, second, gen) = masterAndSecond()
        val stream = master.link.minuteHistory(null).value!!.streamId
        fun key(consumer: String) = BillIdentity.key(mapOf(BillIdentity.CONSUMER to consumer, BillIdentity.REFERENCE to "12345678901234", BillIdentity.SERIAL to "AB 123456"))!!
        val source = BillingEvidenceCodec.newEpoch()
        val acct = arrayOf(BillingEvidenceCodec.newEpoch(), BillingEvidenceCodec.newEpoch())
        var rev = 0L
        for (m in 0..1) {
            val ack = master.link.confirmBillingEvidence(stream, gen, rev, "billing-bind-$m", BillingChange.Bind(m, acct[m], source, BillAccountDigest.of(stream, key("12345678$m$m"))!!))
            assertTrue(ack.reason, ack.ok); rev = ack.value!!.rev
        }
        val bound = acct.copyOf()                        // what the controller knows is bound now, per meter
        fun record(meter: Int, date: String, units: Long, epoch: String): Long {
            val id = db.bills().add(BillRecord(meter = meter, revision = 1, previousId = null, savedAt = System.currentTimeMillis(), provenance = "confirmed_entry",
                details = BillDetails(date, units, units * 4500, null, 9000, "Protected", null, 1200, null, null)))
            db.billAuthority().put(BillAuthorityRow(id, "controller", epoch)); return id
        }
        val room = RoomSyncStore("emu-master-0001", "billing") { id, meter -> db.billAuthority().get(id)?.accountEpoch == bound[meter] }
        fun sync() = SharedSyncEngine(master.link, room, master.id, { gen }, { true }).cycle().also { assertTrue(it.error, it.ok) }

        // First bills, then the next month's bills, for both meters.
        record(0, "2026-10-01", 300, acct[0]); record(1, "2026-10-02", 120, acct[1])
        assertEquals(2, sync().pushed)
        record(0, "2026-11-01", 310, acct[0]); record(1, "2026-11-02", 130, acct[1])
        assertEquals(2, sync().pushed)

        // Meter 1's account is replaced explicitly, naming the exact predecessor.
        val next = BillingEvidenceCodec.newEpoch()
        val repl = master.link.confirmBillingEvidence(stream, gen, rev, "billing-replace-1", BillingChange.Replace(1, next, acct[1], source, BillAccountDigest.of(stream, key("9999999911"))!!))
        assertTrue(repl.reason, repl.ok); bound[1] = next
        // A bill confirmed under the retired account is held here, never uploaded ...
        val stale = record(1, "2026-12-02", 140, acct[1])
        assertEquals(0, sync().pushed)
        assertNotNull(db.bills().pendingAfter(0, 50).firstOrNull { it.id == stale })
        // ... and the server refuses it even from an old client that would send it anyway.
        val raw = JSONObject().put("meter", 1).put("revision", 1).put("accountEpoch", acct[1]).put("readingDate", "2026-12-02").put("savedAt", System.currentTimeMillis())
            .put("provenance", "confirmed_entry").put("details", JSONObject(RoomSyncStore.detailsOf(BillDetails("2026-12-02", 140, 630000, null, 9000, "Protected", null, 1200, null, null)).mapValues { it.value ?: JSONObject.NULL }))
        assertEquals("account_changed", master.link.sharedEvent("bill.record", raw, "old-client-bill", gen).reason)
        // The new account's first bill is accepted.
        record(1, "2026-12-03", 145, next)
        assertEquals(1, sync().pushed)

        val mem = MemStore()
        assertTrue(SharedSyncEngine(second.link, mem, second.id, { null }, { false }).cycle().ok)
        assertEquals("exactly the five accepted bills reach the second phone", 5, mem.bills.size)
        assertEquals(listOf(2, 3), (0..1).map { m -> mem.bills.count { it.meter == m } })
        assertEquals(setOf(acct[0], acct[1], next), mem.bills.mapNotNull { it.accountEpoch }.toSet())
        assertTrue(mem.bills.none { it.readingDate == "2026-12-02" })
        repeat(2) { sync() }
        val fresh = MemStore(); assertTrue(SharedSyncEngine(second.link, fresh, second.id, { null }, { false }).cycle().ok)
        assertEquals("nothing is sent twice", 5, fresh.bills.size)
    }

    /** LAI-11: the controller's permanent knowledge reaches the other phone once, newest copy wins, and a viewer never writes it. */
    @Test fun permanentKnowledgeReplicatesFromTheControllerOnlyAndTheNewestCopyWins() {
        val (master, second, gen) = masterAndSecond()
        fun episode(updated: Long, status: String) = ExperienceEpisode(episodeKey = "inst|NIGHT_PLAN|9", installation = "inst", kind = "NIGHT_PLAN", startedAt = 1L, endedAt = 2L,
            equipment = "{}", engineVersion = "e", policyVersion = "p", situation = "{}", features = "{}", strategies = "[]", chosen = "GRID_ON", confidence = "LOW",
            consultationKey = null, knowledgeUsed = "{}", decisionStatus = "SIMULATED", authority = "controller@1", outcome = null, outcomeStatus = status, objectiveMet = null,
            permanent = true, createdAt = 1L, updatedAt = updated)
        db.experience().insertEpisode(episode(100L, "PENDING"))
        val room = RoomSyncStore("emu-master-0001", "knowledge")
        val first = SharedSyncEngine(master.link, room, master.id, { gen }, { true }).cycle()
        assertTrue(first.error, first.ok); assertTrue(first.pushed >= 1)
        assertEquals(0, SharedSyncEngine(master.link, room, master.id, { gen }, { true }).cycle().pushed)
        // The outcome arrives: the newer copy replaces the older one on every phone.
        db.experience().updateEpisode(db.experience().episode("inst|NIGHT_PLAN|9")!!.copy(outcomeStatus = "OBSERVED", outcome = "{}", updatedAt = 200L))
        assertEquals(1, SharedSyncEngine(master.link, room, master.id, { gen }, { true }).cycle().pushed)
        val mem = MemStore()
        assertTrue(SharedSyncEngine(second.link, mem, second.id, { null }, { false }).cycle().ok)
        assertEquals(1, mem.knowledgeRows.size)
        assertEquals("OBSERVED", mem.knowledgeRows.values.single().getJSONObject("row").getString("outcomeStatus"))
        // A consultation is recorded before it is sent and answered later: the answer reaches every phone too.
        db.experience().insertConsultation(AiConsultation(requestKey = "inst|UNFAMILIAR|2026-12-10", installation = "inst", trigger = "UNFAMILIAR", schemaVersion = 1,
            evidence = "{}", provider = null, model = null, response = null, validation = "PENDING", validationReason = "", costMicroUsd = null, createdAt = 300L, answeredAt = null))
        assertEquals(1, SharedSyncEngine(master.link, room, master.id, { gen }, { true }).cycle().pushed)
        val asked = db.experience().consultation("inst|UNFAMILIAR|2026-12-10")!!
        db.experience().updateConsultation(asked.copy(validation = "REJECTED", validationReason = "Reply did not pass validation on the phone.", model = "fake-1", answeredAt = 400L))
        assertEquals(1, SharedSyncEngine(master.link, room, master.id, { gen }, { true }).cycle().pushed)
        assertTrue(SharedSyncEngine(second.link, mem, second.id, { null }, { false }).cycle().ok)
        val c = mem.knowledgeRows.values.map { it.getJSONObject("row") }.single { it.optString("requestKey").isNotEmpty() }
        assertEquals("the viewer holds the answered copy", "REJECTED", c.getString("validation"))
        // A viewer cannot write knowledge.
        val raw = JSONObject().put("table", "experience_episode").put("key", "inst|NIGHT_PLAN|10").put("updatedAt", 1).put("row", JSONObject().put("episodeKey", "x"))
        assertFalse(second.link.sharedEvent("knowledge.row", raw, "kn-viewer-000001", gen).ok)
    }

    @Test fun equalTimestampKnowledgeSurvivesPartialBatchesAndLegacyWatermark() {
        val scope="knowledge-ties-"+java.util.UUID.randomUUID()
        val store=RoomSyncStore("emu-master-0001",scope)
        Store.quiet("sync_"+scope+"_kn_ai_consultation",10_000L) // old cursor skipped the batch
        repeat(125){i->
            db.experience().insertConsultation(AiConsultation(requestKey="receipt-"+i.toString().padStart(3,'0'),
                installation="inst",trigger="UNFAMILIAR",schemaVersion=2,evidence="{}",provider="anthropic",model="fake",
                response="{}",validation="ACCEPTED_AS_HYPOTHESIS",validationReason="",costMicroUsd=1200,createdAt=10L,answeredAt=20L))
        }
        val first=store.knowledge(100)
        assertEquals(100,first.size)
        first.take(17).forEach{(p,m)->store.markKnowledgeRow(p,m.first,m.second)}
        val resumed=RoomSyncStore("emu-master-0001",scope)
        val seen=first.take(17).map{it.first.getString("key")}.toMutableSet()
        repeat(3){
            resumed.knowledge(50).forEach{(p,m)->
                assertTrue("not sent twice within the forward pass",seen.add(p.getString("key")))
                resumed.markKnowledgeRow(p,m.first,m.second)
            }
        }
        assertEquals(125,seen.size);assertTrue(resumed.knowledge(50).isEmpty())
        // A late historical record is found during the periodic bounded repair sweep.
        db.experience().insertConsultation(AiConsultation(requestKey="late",installation="inst",trigger="UNFAMILIAR",
            schemaVersion=2,evidence="{}",provider=null,model=null,response=null,validation="PENDING",
            validationReason="",costMicroUsd=null,createdAt=5L,answeredAt=null))
        Store.quiet("sync_"+scope+"_kn_v2_sweep_ai_consultation",1L)
        val repair=resumed.knowledge(50)
        assertEquals("late",repair.first().first.getString("key"))
    }

    @Test fun scopedKnowledgeSyncNeverExportsOrOverwritesAnotherInstallationsRecords(){
        val scope="knowledge-scope-"+java.util.UUID.randomUUID()
        val own="installation-A"
        val store=RoomSyncStore("emu-master-0001",scope,own)
        fun receipt(key:String,installation:String,stamp:Long)=AiConsultation(requestKey=key,
            installation=installation,trigger="UNFAMILIAR",schemaVersion=2,evidence="{}",provider="anthropic",model="fixture",
            response="{}",validation="ACCEPTED_AS_HYPOTHESIS",validationReason="",costMicroUsd=1200,createdAt=stamp,answeredAt=stamp+1)
        db.experience().insertConsultation(receipt("own",own,10L))
        db.experience().insertConsultation(receipt("other","installation-B",20L))
        db.experience().insertConsultation(receipt("legacy","standalone",30L))
        val outgoing=store.knowledge(10).single()
        assertEquals("own",outgoing.first.getString("key"))
        store.markKnowledgeRow(outgoing.first,outgoing.second.first,outgoing.second.second)
        assertTrue(RoomSyncStore("emu-master-0001",scope,own).knowledge(10).isEmpty())
        // A different installation has its own cursor even with the same origin/device scope.
        assertEquals("other",RoomSyncStore("emu-master-0001",scope,"installation-B").knowledge(10).single().first.getString("key"))
        val legacyStore=RoomSyncStore("emu-master-0001","legacy-"+scope)
        val other=legacyStore.knowledge(10).first{it.first.getString("key")=="other"}.first
        assertTrue(runCatching{store.applyKnowledge(other)}.exceptionOrNull() is IllegalStateException)
        val collision=JSONObject(other.toString()).put("updatedAt",100L)
        collision.getJSONObject("row").put("installation",own).put("answeredAt",100L)
        assertTrue(runCatching{store.applyKnowledge(collision)}.exceptionOrNull() is IllegalStateException)
        assertEquals("installation-B",db.experience().consultation("other")!!.installation)
        assertEquals(21L,db.experience().consultation("other")!!.answeredAt)
        val incoming=JSONObject(outgoing.first.toString()).put("key","new-own").put("updatedAt",101L)
        incoming.getJSONObject("row").put("requestKey","new-own").put("answeredAt",101L)
        store.applyKnowledge(incoming)
        assertEquals(own,db.experience().consultation("new-own")!!.installation)
        assertEquals("new-own",store.knowledge(10).single().first.getString("key"))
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

    @Test fun minuteQueueSurvivesReopenAndLostAckThenViewerRecoversExactlyOnce(){
        val (master,second,gen)=masterAndSecond()
        val name="test-minute-"+java.util.UUID.randomUUID()+".db"
        fun open()=Room.databaseBuilder(ctx,SharedMinuteDatabase::class.java,name).build()
        var local=open()
        val aScope="a".repeat(64);val bScope="b".repeat(64)
        val w=MinuteWriter(gen,"c".repeat(64),"source-one")
        val minute=System.currentTimeMillis()/60000-4
        val s=SharedMinuteSample(minute,pvW=0.0,loadW=700.0)
        try{
            var a=RoomMinuteStore(local,aScope)
            assertNull(MinuteSyncEngine(master.link,a,{true},{w}).cycle().error)
            val stream=a.cursor()!!.streamId
            assertEquals(MinuteStage.STAGED,a.stage(s,w){true})
            assertEquals(MinuteStage.ALREADY_RECORDED,a.stage(s.copy(pvW=99.0),w){true})
            // Server committed, phone lost the response before deleting its queue.
            assertEquals(1,master.link.appendMinutes(stream,gen,listOf(s)).value!!.accepted)
            local.close();local=open();a=RoomMinuteStore(local,aScope)
            assertEquals(1,a.counts(w).pending)
            val retried=MinuteSyncEngine(master.link,a,{true},{w}).cycle()
            assertNull(retried.error);assertEquals(0,retried.sent);assertEquals(0,retried.pending)
            assertEquals("authenticated pull settles an exact lost ACK without resend",1,retried.downloaded)
            val b=RoomMinuteStore(local,bScope)
            val pulled=MinuteSyncEngine(second.link,b,{true},{null}).cycle()
            assertNull(pulled.error);assertEquals(1,pulled.downloaded)
            assertEquals(s,b.records(minute,minute+1).single().sample)
            assertEquals(master.id,b.records(minute,minute+1).single().by)
            assertEquals(0,MinuteSyncEngine(second.link,b,{true},{null}).cycle().downloaded)
            assertEquals(1L,a.cursor()!!.rev);assertEquals(1L,b.cursor()!!.rev)
        }finally{local.close();ctx.deleteDatabase(name)}
    }

    @Test fun minutePagesRollbackWithCursorAndNeverRebindToAnotherStream(){
        val (master,second,gen)=masterAndSecond()
        val local=Room.inMemoryDatabaseBuilder(ctx,SharedMinuteDatabase::class.java).build()
        try{
            val a=RoomMinuteStore(local,"d".repeat(64))
            val stream=master.link.minuteHistory(null).value!!.streamId
            val minute=System.currentTimeMillis()/60000-5
            assertTrue(master.link.appendMinutes(stream,gen,listOf(SharedMinuteSample(minute,pvW=0.0))).ok)
            val page=second.link.minuteHistory(null).value!!
            var checks=0
            assertTrue(runCatching{a.commit(page){++checks<3}}.isFailure)
            assertNull(a.cursor());assertEquals(0,local.minutes().inboxCount())
            assertEquals(0L,local.minutes().committedRows())
            assertTrue(a.commit(page){true});assertEquals(1L,a.cursor()!!.rev)
            assertEquals(1L,local.minutes().committedRows())
            assertFalse(a.commit(page){true})
            val other=SharedMinutePage("e".repeat(32),1,1,false,emptyList())
            assertFalse(a.commit(other){true})
            assertEquals(stream,a.cursor()!!.streamId);assertEquals(1,local.minutes().inboxCount())
        }finally{local.close()}
    }

    @Test fun minuteTransferHoldsOldSourceQueueAndConflictingEvidenceIsPreserved(){
        val (master,second,gen)=masterAndSecond()
        val local=Room.inMemoryDatabaseBuilder(ctx,SharedMinuteDatabase::class.java).build()
        try{
            val a=RoomMinuteStore(local,"f".repeat(64))
            val w=MinuteWriter(gen,"a".repeat(64),"old-source")
            assertNull(MinuteSyncEngine(master.link,a,{true},{w}).cycle().error)
            val stream=a.cursor()!!.streamId
            val minute=System.currentTimeMillis()/60000-5
            val row=SharedMinuteSample(minute,pvW=10.0)
            assertEquals(MinuteStage.STAGED,a.stage(row,w){true})
            val nonce=master.link.beginTransfer(second.id).value!!
            assertTrue(second.link.acceptTransfer(nonce).ok)
            val next=second.link.status().value!!.generation
            assertTrue(second.link.heartbeat(next).ok)
            val writer=MinuteWriter(next,"b".repeat(64),"new-source")
            assertEquals(1,a.counts(writer).held)
            assertEquals(0,a.pending(writer).size)
            assertFalse(master.link.appendMinutes(stream,gen,listOf(row)).ok)
            val newer=SharedMinuteSample(minute+1,pvW=12.0)
            assertEquals(MinuteStage.STAGED,a.stage(newer,writer){true})
            assertTrue(second.link.appendMinutes(stream,next,listOf(newer.copy(pvW=15.0))).ok)
            val report=MinuteSyncEngine(second.link,a,{true},{writer}).cycle()
            assertEquals("minute_conflict",report.error);assertEquals(2,report.pending)
            assertEquals(2,report.held);assertTrue(a.pending(writer).isEmpty())
            assertEquals(15.0,a.records(minute,minute+2).single().sample.pvW!!,0.0)
            assertEquals("minute_conflict",a.cursor()!!.writeIssue)
        }finally{local.close()}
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

    @Test fun originalKnowledgeRevisionCannotBeReplacedByANewerConflictingCopy(){
        val inst="installation-a"
        val scope="immutable-"+java.util.UUID.randomUUID()
        val store=RoomSyncStore("emu-master-0001",scope,inst)
        val original=KnowledgeItem(knowledgeKey="night-plan-hypothesis",revision=1,scope="EQUIPMENT",
            installation=inst,equipmentEpoch="bank-a",topic="night",statement="Original hypothesis",
            parameters="{\"demandMarginFactor\":1.2,\"extraReservePct\":3}",applicability="{}",
            status="SIMULATION_TESTED",origin="AI",provenance="{\"provider\":\"anthropic\",\"receipt\":\"fixture\",\"statusNote\":\"initial\"}",
            support=0,contradict=0,current=true,createdAt=10,updatedAt=20)
        db.experience().insertKnowledge(original)
        val payload=store.knowledge(10).single().first
        fun newer(at:Long,patch:(JSONObject)->Unit):JSONObject=JSONObject(payload.toString()).put("updatedAt",at).also{
            it.getJSONObject("row").apply{put("updatedAt",at);patch(this)}
        }
        assertTrue(runCatching{store.applyKnowledge(newer(30){it.put("parameters","{}")})}.isFailure)
        assertTrue(runCatching{store.applyKnowledge(newer(40){it.put("provenance","{\"provider\":\"openai\",\"receipt\":\"fixture\"}")})}.isFailure)
        assertTrue(runCatching{store.applyKnowledge(newer(15){it.put("equipmentEpoch","bank-b")})}.isFailure)
        assertEquals(original.parameters,db.experience().knowledgeHistory(original.knowledgeKey).single().parameters)
        store.applyKnowledge(newer(50){it.put("support",1).put("status","OBSERVED")
            .put("provenance","{\"receipt\":\"fixture\",\"provider\":\"anthropic\",\"statusNote\":\"observed\"}")})
        val actual=db.experience().knowledgeHistory(original.knowledgeKey).single()
        assertEquals(1,actual.support);assertEquals("OBSERVED",actual.status);assertEquals(original.parameters,actual.parameters)
        assertEquals("anthropic",JSONObject(actual.provenance).getString("provider"))
    }
}
