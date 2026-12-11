package pk.nisar.solarmaster

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume
import org.junit.Before
import org.junit.Test
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.Status
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

/** Plain HTTP to the local test server. Test only: phones use https and OkHttp; the protocol above the transport is identical. */
private class LocalHttp(val baseOf: () -> String) : Transport {
    override fun call(method: String, path: String, deviceToken: String?, jsonBody: String?): HttpReply {
        val c = URL(baseOf() + path).openConnection() as HttpURLConnection
        c.requestMethod = method; c.connectTimeout = 5000; c.readTimeout = 10000
        deviceToken?.let { c.setRequestProperty("X-Device-Token", it) }
        if (method != "GET") { c.doOutput = true; c.setRequestProperty("Content-Type", "application/json"); c.outputStream.use { it.write((jsonBody ?: "{}").toByteArray()) } }
        val code = c.responseCode
        val text = (if (code < 400) c.inputStream else c.errorStream)?.bufferedReader()?.readText() ?: ""
        return HttpReply(code, text)
    }
}

/** A phone's local storage, in memory: append-only rows with local ids, the way the Room tables behave. */
class MemStore(override val installNonce: String = java.util.UUID.randomUUID().toString().replace("-", "")) : SyncStore {
    override var cursor = 0L
    val meter = ArrayList<PortableMeterRow>(); val bills = ArrayList<PortableBill>(); val maint = ArrayList<PortableMaint>()
    private val pushed = HashMap<String, MutableSet<Int>>()
    private val applied = HashMap<String, MutableSet<Int>>()
    val prefMap = HashMap<String, String>(); val seen = HashMap<String, String>()
    private val conflictLog = ArrayList<SyncConflict>()
    val failures = HashMap<Long, Int>()
    /** Test hooks: make applying a bill throw, make the page commit "crash" before it writes anything. */
    var failBill: (PortableBill) -> Boolean = { false }
    var crashOnCommit = false
    var applyCalls = 0
    private fun pend(t: String, n: Int) = (0 until n).filter { it !in (pushed[t] ?: emptySet<Int>()) && it !in (applied[t] ?: emptySet<Int>()) }
    override fun pendingMeter(limit: Int) = pend("meter", meter.size).take(limit).map { it.toLong() to meter[it] }
    override fun pendingBills(limit: Int) = pend("bill", bills.size).take(limit).map { it.toLong() to bills[it] }
    override fun pendingMaint(limit: Int) = pend("maint", maint.size).take(limit).map { it.toLong() to maint[it] }
    override fun markPushed(table: String, localId: Long) { pushed.getOrPut(table) { HashSet() }.add(localId.toInt()) }
    override fun markRefused(table: String, localId: Long, reason: String) { conflictLog += SyncConflict(table, "local#$localId", reason, 0); markPushed(table, localId) }
    override fun conflicts(): List<SyncConflict> = conflictLog.toList()
    override fun recordConflict(c: SyncConflict) { conflictLog += c }
    override fun noteFailure(rev: Long): Int { val n = (failures[rev] ?: 0) + 1; failures[rev] = n; return n }
    override fun applyMeter(row: PortableMeterRow): Applied {
        applyCalls++
        val same = meter.firstOrNull { it.kind == row.kind && it.meter == row.meter && it.atMs == row.atMs && it.generation == row.generation }
        if (same != null) return if (same.value == row.value) Applied.EXISTS else Applied.CONFLICT.also { conflictLog += SyncConflict("meter", "${row.kind}|${row.atMs}", "different value", 0) }
        if (row.kind == "observation" && row.generation != 0L && meter.none { it.kind == "selection" && it.atMs == row.generation }) return Applied.DEFERRED
        meter += row; applied.getOrPut("meter") { HashSet() }.add(meter.size - 1); return Applied.INSERTED
    }
    override fun applyBill(bill: PortableBill): Applied {
        applyCalls++
        if (failBill(bill)) throw IllegalStateException("cannot apply")
        val same = bills.firstOrNull { it.meter == bill.meter && it.readingDate == bill.readingDate && it.revision == bill.revision }
        if (same != null) return if (same.details == bill.details) Applied.EXISTS else Applied.CONFLICT.also { conflictLog += SyncConflict("bill", bill.readingDate, "different values", 0) }
        bills += bill; applied.getOrPut("bill") { HashSet() }.add(bills.size - 1); return Applied.INSERTED
    }
    override fun applyMaint(row: PortableMaint): Applied {
        applyCalls++
        if (maint.any { it.task == row.task && it.atMs == row.atMs && it.kind == row.kind }) return Applied.EXISTS
        maint += row; applied.getOrPut("maint") { HashSet() }.add(maint.size - 1); return Applied.INSERTED
    }
    val days = ArrayList<PortableDay>(); private val sentDays = HashSet<PortableDay>(); var keyed = false
    override fun pendingDays(limit: Int) = days.filter { it !in sentDays }.take(limit)
    override fun markDayPushed(d: PortableDay) { sentDays += d }
    override fun applyDay(d: PortableDay): Applied { if (keyed) return Applied.EXISTS; if (days.any { it.date == d.date }) return Applied.EXISTS; days += d; sentDays += d; return Applied.INSERTED }
    override fun prefs(): Map<String, String> = prefMap.toMap()
    override fun lastSeenPrefs(): Map<String, String> = seen.toMap()
    override fun markPrefsSent(sent: Map<String, String>) { seen.putAll(sent) }
    override fun commitPage(prefs: Map<String, String>, cursor: Long) {
        if (crashOnCommit) throw IllegalStateException("process died before the commit")
        prefMap.putAll(prefs); seen.putAll(prefs); this.cursor = maxOf(this.cursor, cursor)       // one step: both or neither
    }
}

class RealServerTest {
    private var proc: Process? = null
    @Volatile private lateinit var base: String
    private lateinit var passcode: String
    private var dir = ""; private var port = 0

    @Before fun start() {
        val node = listOf("node", "nodejs").firstOrNull { runCatching { ProcessBuilder(it, "--version").start().waitFor() == 0 }.getOrDefault(false) }
        if (node == null) { if (System.getenv("CI") != null) fail("Node is required in CI to test against the real server"); Assume.assumeTrue("node not installed", false) }
        val harness = listOf("../server/test/harness.js", "server/test/harness.js").map { File(it) }.firstOrNull { it.exists() }
        if (harness == null) { if (System.getenv("CI") != null) fail("server harness missing"); Assume.assumeTrue("harness missing", false) }
        nodeBin = node!!; harnessPath = harness!!.path
        launch(null, 0)
    }
    private lateinit var nodeBin: String; private lateinit var harnessPath: String
    private fun launch(d: String?, p: Int) {
        val cmd = mutableListOf(nodeBin, harnessPath); if (d != null) { cmd += d; cmd += p.toString() }
        proc = ProcessBuilder(cmd).redirectErrorStream(false).start()
        val line = BufferedReader(InputStreamReader(proc!!.inputStream)).readLine() ?: fail("server did not start").let { "" }
        val j = JSONObject(line); port = j.getInt("port"); dir = j.getString("dir"); base = "http://127.0.0.1:$port"; passcode = j.getString("passcode")
    }
    /** Stops the server the way a crash or a reboot would, then starts the same one again on the same address and journals. */
    private fun restartServer(downFor: () -> Unit = {}) {
        proc?.let { it.destroyForcibly(); it.waitFor() }
        downFor()
        launch(dir, port)
    }
    @After fun stop() { proc?.let { runCatching { it.outputStream.close() }; it.destroy() } }

    private fun t() = LocalHttp { base }
    private fun owner(path: String, body: JSONObject): JSONObject {
        val login = JSONObject(t().call("POST", "/api/login", null, JSONObject().put("passcode", passcode).toString()).body)
        val c = URL(base + path).openConnection() as HttpURLConnection
        c.requestMethod = "POST"; c.doOutput = true; c.setRequestProperty("Authorization", "Bearer " + login.getString("token")); c.setRequestProperty("Content-Type", "application/json")
        c.outputStream.use { it.write(body.toString().toByteArray()) }
        return JSONObject(c.inputStream.bufferedReader().readText())
    }
    private class Phone(val id: String, val token: String, val link: DeviceLink, val store: MemStore)
    private fun pairPhone(id: String, name: String, code: String, gen: () -> Long?): Phone {
        val r = DeviceLink.redeem(t(), code, id, name); assertTrue("pairing failed: ${r.reason}", r.ok)
        val token = r.value!!.token
        val link = DeviceLink(t(), { token })
        return Phone(r.value!!.deviceId, token, link, MemStore())
    }
    private fun engine(p: Phone, gen: () -> Long?) = SharedSyncEngine(p.link, p.store, p.id, gen, { gen() != null })
    private fun code() = owner("/api/authority/pair", JSONObject()).getString("code")

    /** CP1-07, through the real client and server: a new master recognises the bound account and can never put another on its slot. */
    @Test fun aNewMasterMatchesTheBoundAccountByDigestAndReplacesItOnlyExplicitly(){
        val (master,second,gen)=twoPhones()
        val stream=master.link.minuteHistory(null).value!!.streamId
        fun key(consumer:String)=BillIdentity.key(mapOf(BillIdentity.CONSUMER to consumer,BillIdentity.REFERENCE to "12345678901234",BillIdentity.SERIAL to "AB 123456"))!!
        val mine=BillAccountDigest.of(stream,key("1234567890"))!!; val other=BillAccountDigest.of(stream,key("1234567899"))!!
        val account=BillingEvidenceCodec.newEpoch();val source=BillingEvidenceCodec.newEpoch()
        assertTrue(master.link.confirmBillingEvidence(stream,gen,0,"billing-bind-d1",BillingChange.Bind(0,account,source,mine)).ok)
        // The master is lost for good; the second phone becomes master with no private identity table of its own.
        val g2=second.link.acceptTransfer(master.link.beginTransfer(second.id).value!!).value!!; assertTrue(second.link.heartbeat(g2).ok)
        val reg=second.link.billingEvidence(stream).value!!
        assertEquals("the bound account is recognised from the bill alone",mine,reg.meters[0].binding!!.accountDigest)
        assertNotEquals(other,reg.meters[0].binding!!.accountDigest)
        val again=second.link.confirmBillingEvidence(stream,g2,reg.rev,"billing-bind-d2",BillingChange.Bind(0,BillingEvidenceCodec.newEpoch(),source,other))
        assertFalse("another account is never allocated to a bound slot",again.ok); assertEquals("slot_bound",again.reason)
        assertFalse("the old master is now a viewer",master.link.confirmBillingEvidence(stream,gen,reg.rev,"billing-repl-old",
            BillingChange.Replace(0,BillingEvidenceCodec.newEpoch(),account,source,other)).ok)
        val next=BillingEvidenceCodec.newEpoch()
        assertTrue("an explicit replacement of the exact binding",second.link.confirmBillingEvidence(stream,g2,reg.rev,"billing-repl-1",
            BillingChange.Replace(0,next,account,source,other)).ok)
        val after=second.link.billingEvidence(stream).value!!.meters[0].binding!!
        assertEquals(next,after.accountEpoch); assertEquals(other,after.accountDigest)
    }

    @Test fun billingEvidenceSurvivesRestartAndBillRevisionInvalidatesConfirmedPeriod(){
        val (master,second,gen)=twoPhones()
        val stream=master.link.minuteHistory(null).value!!.streamId
        val account=BillingEvidenceCodec.newEpoch();val source=BillingEvidenceCodec.newEpoch()
        val bind=BillingChange.Bind(0,account,source)
        val initial=second.link.billingEvidence(stream).value!!
        assertEquals(0L,initial.rev)
        assertFalse(second.link.confirmBillingEvidence(stream,gen,0,"billing-bind-1",bind).ok)
        assertTrue(master.link.confirmBillingEvidence(stream,gen,0,"billing-bind-1",bind).ok)
        val now=System.currentTimeMillis()
        val today=MeterAccounting.date(now);val previous=today.minusDays(10);val end=previous.plusDays(30)
        fun bill(revision:Int,units:Long)=JSONObject().put("meter",0).put("revision",revision).put("accountEpoch",account)
            .put("readingDate",previous.toString()).put("savedAt",now).put("provenance","confirmed_entry")
            .put("details",JSONObject().put("readingDate",previous.toString()).put("units",units).put("amount",10000))
        val period=BillingChange.Period(0,account,source,java.time.YearMonth.from(end),previous,end,1,
            null,null,BillingScenarioClass.PROTECTED,"synthetic-catalog")
        assertFalse(master.link.confirmBillingEvidence(stream,gen,1,"billing-period-1",period).ok)
        assertEquals("FINAL-05: once an account is bound, a bill must name it",
            "account_changed",master.link.sharedEvent("bill.record",bill(1,100).apply{remove("accountEpoch")},"bill-fact-0",gen).reason)
        assertTrue(master.link.sharedEvent("bill.record",bill(1,100),"bill-fact-1",gen).ok)
        assertTrue(master.link.confirmBillingEvidence(stream,gen,1,"billing-period-2",period).ok)
        val read=second.link.billingEvidence(stream).value!!
        assertEquals(period,read.meters[0].period!!.change);assertTrue(read.meters[0].period!!.usable)
        restartServer()
        assertEquals(read,second.link.billingEvidence(stream).value)
        // AUD-05: only a healthy controller records bills, so after a host restart the master first re-establishes its heartbeat.
        val g2=master.link.status().value!!.generation
        assertFalse("a bill is not accepted from a phone whose authority is not re-confirmed", second.link.sharedEvent("bill.record",bill(2,0),"bill-fact-2v",g2).ok)
        assertTrue(master.link.heartbeat(g2).ok)
        assertTrue(master.link.sharedEvent("bill.record",bill(2,0),"bill-fact-2",g2).ok)
        assertFalse(second.link.billingEvidence(stream).value!!.meters[0].period!!.usable)
        assertFalse(second.link.billingEvidence("f".repeat(32)).ok)
    }

    @Test fun viewerReadsMasterSolarReferenceAndTransferWithdrawsIt(){
        val (master,second,gen)=twoPhones()
        val now=System.currentTimeMillis()-1000
        val outlook=SharedSolarOutlook(now,now-1000,WeatherPolicy.dates(MeterAccounting.date(now)).map{
            SharedSolarDay(it,4.2,8.0,22.0,null,7.0,6.0,0)
        })
        assertFalse(second.link.publishSolarOutlook(gen,now,outlook).ok)
        assertTrue(master.link.publishSolarOutlook(gen,now,outlook).ok)
        assertEquals(outlook,second.link.solarOutlook().value!!.snapshot!!.outlook)
        val nonce=master.link.beginTransfer(second.id).value!!
        assertTrue(second.link.acceptTransfer(nonce).ok)
        assertNull(second.link.solarOutlook().value!!.snapshot)
        assertFalse(master.link.publishSolarOutlook(gen,now,outlook).ok)
    }

    @Test fun aSecondaryPhoneReadsTheControllersLearnedIntelligenceAndTransferWithdrawsIt(){
        val (master,second,gen)=twoPhones()
        val now=System.currentTimeMillis()-1000
        val snap=SharedIntelligence(now,null,listOf(SharedForecastDay("2026-12-11",6.0,8.0,11.0)),SharedForecastQuality(21,14.0),
            SharedNight(29_000_000,29_000_660,2.0,2.6,3.2,14),SharedReserve(54.0,listOf("NIGHT_DEMAND_HIGH"),71.0,9.0,"ANCHORED"),null,
            SharedPlan("GRID_ON","Battery protection keeps the grid on.",emptyList()),null,emptyList(),SharedPump("CLEAR",emptyList()),
            listOf(SharedReport("daily","2026-12-10","A sunny day.","local",now-5000)))
        assertFalse(second.link.publishIntelligence(gen,snap).ok)
        assertTrue(master.link.publishIntelligence(gen,snap).ok)
        assertTrue(master.link.publishIntelligence(gen,snap).ok)          // repeated delivery is idempotent
        assertEquals(snap,second.link.intelligence().value!!.snapshot!!.data)
        val nonce=master.link.beginTransfer(second.id).value!!
        assertTrue(second.link.acceptTransfer(nonce).ok)
        assertNull(second.link.intelligence().value!!.snapshot)
        assertFalse(master.link.publishIntelligence(gen,snap).ok)
    }

    @Test fun minuteHistorySurvivesServerRestartAndIsReadableWithoutVendorKeys(){
        val (master,second,gen)=twoPhones()
        val initial=second.link.minuteHistory(null).value!!
        val minute=System.currentTimeMillis()/60_000L-3
        val samples=listOf(SharedMinuteSample(minute,loadW=700.0,pvW=0.0),
            SharedMinuteSample(minute+1,battV=24.0,chargeA=0.0))
        assertFalse(second.link.appendMinutes(initial.streamId,gen,samples).ok)
        assertEquals(2,master.link.appendMinutes(initial.streamId,gen,samples).value!!.accepted)
        assertEquals(2,master.link.appendMinutes(initial.streamId,gen,samples).value!!.duplicates)
        val first=second.link.minuteHistory(initial.streamId,0,1).value!!
        assertTrue(first.more);assertEquals(samples[0],first.rows.single().sample)
        restartServer()
        val next=second.link.minuteHistory(initial.streamId,first.upTo,1).value!!
        assertFalse(next.more);assertEquals(samples[1],next.rows.single().sample)
        assertEquals(master.id,next.rows.single().by);assertEquals(gen,next.rows.single().generation)
        assertFalse(second.link.minuteHistory("a".repeat(32),first.upTo).ok)
    }

    @Test fun twoPhonesShareOneInstallationAndASecondaryNeedsNoKeys() {
        val master = pairPhone("phone-master-0001", "Master", code()) { null }
        val gen = master.link.status().value!!.generation
        assertTrue(master.link.heartbeat(gen).ok)
        // The master collects: a selection, a breaker counter, and its live status.
        master.store.meter += PortableMeterRow(0, "selection", 1_790_000_000_000L, 0, 0, "", 0, master.id)
        master.store.meter += PortableMeterRow(0, "observation", 1_790_000_100_000L, 123_456, 1_790_000_000_000L, "", 0, master.id)
        val st = Status(230.0, 50.0, 0.0, 0.0, 230.0, 50.0, 300.0, 1850.0, 6.1, 0.0, 41.0, 39.0, 20.0, 640.0, 700.0, 21.0, 2.8, 51.2, 82.0, 5.0, 250.0, 0.0, 0.0, "Line", "", "Solar", "now", 0, 1_790_000_100_000L)
        assertTrue(master.link.putTelemetry(gen, StatusJson.snapshot(st, System.currentTimeMillis())).ok)
        val rep = engine(master) { gen }.cycle(); assertTrue(rep.error, rep.ok); assertEquals(2, rep.pushed)

        // A new phone pairs with one code and has no inverter, Tuya or OpenAI key anywhere.
        val second = pairPhone("phone-second-0002", "Second", master.link.createPairingCode().value!!.code) { null }
        val got = engine(second) { null }.cycle(); assertTrue(got.error, got.ok); assertEquals(2, got.applied)
        assertEquals(listOf("selection", "observation"), second.store.meter.map { it.kind })
        assertEquals(1_790_000_000_000L, second.store.meter[1].generation)                              // the selection a reading belongs to is preserved
        val live = second.link.sharedState(9_000_000_000_000_000L).value!!.telemetry!!
        assertEquals(82.0, StatusJson.fromJson(live.status!!, live.atMs, live.atMs).battPct, 0.0)
        // A second sync changes nothing and repeats nothing.
        val again = engine(second) { null }.cycle(); assertEquals(0, again.applied); assertEquals(0, again.pushed)
        val back = engine(master) { gen }.cycle(); assertEquals(0, back.applied); assertEquals(0, back.pushed)
    }

    @Test fun simultaneousBillsMaintenanceAndPreferencesConvergeWithoutDoubleCounting() {
        val master = pairPhone("phone-master-0001", "Master", code()) { null }
        val gen = master.link.status().value!!.generation; master.link.heartbeat(gen)
        val second = pairPhone("phone-second-0002", "Second", master.link.createPairingCode().value!!.code) { null }
        val details = mapOf<String, Any?>("readingDate" to "2026-12-01", "units" to 412, "amount" to 1825050, "previous" to null, "current" to 9000, "classification" to "Protected", "fpa" to null, "taxes" to 1200, "fees" to null, "subsidy" to null)
        val bill = PortableBill(0, 1, "2026-12-01", 1_790_000_000_000L, "confirmed_entry", details)
        master.store.bills += bill; second.store.bills += bill                                           // both phones saved the same bill
        val m = PortableMaint("WATER", 1_790_000_000_500L, "inspection", "2027-01-01", 30, "2026-12-09", "ok", "", "topped up", "flooded")
        second.store.maint += m
        master.store.prefMap["rate"] = "31.5"; second.store.prefMap["pump_month"] = "20"
        engine(master) { gen }.cycle(); engine(second) { null }.cycle(); engine(master) { gen }.cycle(); engine(second) { null }.cycle()
        assertEquals(1, master.store.bills.size); assertEquals(1, second.store.bills.size)
        assertEquals(m, master.store.maint.single()); assertEquals(m, second.store.maint.single())
        assertEquals("31.5", second.store.prefMap["rate"]); assertEquals("20", master.store.prefMap["pump_month"])
        // A different bill for the same reading date and revision is a conflict, reported, never silently merged.
        val other = bill.copy(details = details + ("units" to 413))
        master.store.bills += other
        val r = engine(master) { gen }.cycle()
        assertEquals(1, r.skipped); assertTrue(r.conflicts.any { it.startsWith("bill") })
        assertEquals(1, engine(second) { null }.cycle().let { second.store.bills.size })
    }

    @Test fun readingsOnlyComeFromTheMasterAndAReinstalledPhoneRecoversEverythingWithoutRepeatingOperationIds() {
        val master = pairPhone("phone-master-0001", "Master", code()) { null }
        val gen = master.link.status().value!!.generation; master.link.heartbeat(gen)
        val second = pairPhone("phone-second-0002", "Second", master.link.createPairingCode().value!!.code) { null }
        second.store.meter += PortableMeterRow(0, "observation", 1_790_000_100_000L, 5, 0, "", 0, second.id)   // a phone that is not the master cannot record a reading
        val rep = engine(second) { null }.cycle(); assertEquals("kept for later, not marked as sent", 1, rep.deferred); assertEquals(0, rep.skipped); assertEquals(1, second.store.pendingMeter(10).size)
        master.store.bills += PortableBill(1, 1, "2026-11-28", 1_790_000_000_000L, "confirmed_entry", mapOf("readingDate" to "2026-11-28", "units" to 300, "amount" to 9000))
        engine(master) { gen }.cycle()
        // The second phone is reinstalled: owner issues a recovery code for the same phone, the old credential dies.
        val rec = owner("/api/authority/pair", JSONObject().put("replace", second.id)).getString("code")
        val fresh = pairPhone("anything-0000-0000", "Second", rec) { null }
        assertEquals(second.id, fresh.id)
        assertEquals(401, second.link.status().code)
        fresh.store.bills += PortableBill(1, 2, "2026-11-28", 1_790_000_001_000L, "confirmed_entry", mapOf("readingDate" to "2026-11-28", "units" to 301, "amount" to 9100))
        val r = engine(fresh) { null }.cycle(); assertTrue(r.error, r.ok)
        // AUD-05: a phone that is not the controller cannot record a bill; its correction is kept for later, never dropped or forced.
        assertEquals(0, r.pushed); assertEquals(0, r.skipped); assertEquals(1, fresh.store.pendingBills(10).size)
        assertEquals(1, r.applied)                                                                       // got the first bill back
        assertEquals(2, fresh.store.bills.size)
        // The controller records the correction as the exact next revision.
        master.store.bills += PortableBill(1, 2, "2026-11-28", 1_790_000_001_000L, "confirmed_entry", mapOf("readingDate" to "2026-11-28", "units" to 301, "amount" to 9100))
        val m = engine(master) { gen }.cycle(); assertTrue(m.error, m.ok); assertEquals(1, m.pushed)
    }

    private class FakeBreaker(var closed: Boolean, override val enabled: Boolean = true, val onSwitch: () -> Unit = {}, val obeys: Boolean = true, val onRead: () -> Unit = {}) : GridActuator {
        var sends = 0
        override fun readState(): Boolean? { onRead(); return closed }
        var fenceRefused = 0
        override fun switchTo(on: Boolean, fence: DispatchFence): Boolean {
            if (!fence.valid()) { fenceRefused++; return false }       // what a real actuator must do immediately before the write
            sends++; onSwitch(); if (obeys) closed = on; return true
        }
    }

    private fun twoPhones(): Triple<Phone, Phone, Long> {
        val master = pairPhone("phone-master-0001", "Master", code()) { null }
        val gen = master.link.status().value!!.generation; master.link.heartbeat(gen)
        val second = pairPhone("phone-second-0002", "Second", master.link.createPairingCode().value!!.code) { null }
        return Triple(master, second, gen)
    }

    @Test fun aSecondaryPhoneRequestsAndOnlyTheMasterActsAndWhileSwitchingIsNotCommissionedEveryRequestIsRefusedHonestly() {
        val (master, second, gen) = twoPhones()
        val rq = GridRequests.submit(second.link, true).value!!
        assertEquals("request_in_progress", GridRequests.submit(second.link, false).reason)
        // The secondary cannot authorize or confirm on its own.
        assertEquals("not_controller", second.link.sharedEvent("request.authorize", JSONObject().put("requestId", rq), "x-1", gen).reason)
        val closed = RequestExecutor(master.link, NoActuator, { gen }, { 1850.0 })
        assertEquals(listOf("REJECTED"), closed.process().map { it.result })
        assertTrue(second.link.sharedState(0).value!!.requests.isEmpty())
        assertTrue("a refused request is never shown as a switching event", second.link.sharedState(0).value!!.events.none { it.type == "grid.switch" })
        assertTrue("the next request is allowed once the first was refused", GridRequests.submit(second.link, true).ok)
    }

    @Test fun anEnabledBreakerGetsTheFullAuthorizeExecuteReadBackConfirmFlowAndTheTimelineShowsTheRealChange() {
        val (master, second, gen) = twoPhones()
        val breaker = FakeBreaker(closed = false)
        val rq = GridRequests.submit(second.link, true).value!!
        val done = RequestExecutor(master.link, breaker, { gen }, { 1850.0 }, interlocks = { _, _ -> emptyList() }).process()
        assertEquals(listOf("CONFIRMED"), done.map { it.result }); assertEquals(1, breaker.sends)
        // Running it again changes nothing: the request is finished and the command is not repeated.
        assertTrue(RequestExecutor(master.link, breaker, { gen }, { 1850.0 }, interlocks = { _, _ -> emptyList() }).process().isEmpty()); assertEquals(1, breaker.sends)
        val tl = SharedProjection.timeline(second.link.sharedState(0).value!!.events)
        assertEquals(1, tl.size); assertEquals("MANUAL", tl[0].source); assertEquals("ON", tl[0].action); assertEquals("CONFIRMED", tl[0].result); assertEquals(rq, tl[0].requestId); assertEquals(1850.0, tl[0].solarW!!, 0.0)
        // A breaker that does not obey is recorded as unconfirmed, never as done.
        val stubborn = FakeBreaker(closed = true, obeys = false)
        GridRequests.submit(second.link, false)
        assertEquals(listOf("UNCONFIRMED"), RequestExecutor(master.link, stubborn, { gen }, { null }, interlocks = { _, _ -> emptyList() }).process().map { it.result })
        assertEquals("UNCONFIRMED", SharedProjection.timeline(second.link.sharedState(0).value!!.events).first().result)
    }

    @Test fun aManualRequestThatAnInterlockRefusesIsRejectedWithItsReasonsAndNothingIsSent() {
        val (master, second, gen) = twoPhones()
        val breaker = FakeBreaker(closed = false)
        val rq = GridRequests.submit(second.link, true).value!!
        var asked: Pair<Boolean, Boolean?>? = null
        val out = RequestExecutor(master.link, breaker, { gen }, { 1.0 },
            interlocks = { on, other -> asked = on to other; listOf("OPEN_CAUSE_EXTERNAL_UNEXPLAINED", "MOTOR_RESTART_UNVERIFIED") }).process()
        assertEquals(listOf("REJECTED"), out.map { it.result })
        assertEquals("the owner's ON request is checked as an ON command with nothing else unresolved", true to false, asked)
        assertEquals(0, breaker.sends); assertEquals(0, breaker.fenceRefused)
        val page = second.link.sharedState(0).value!!
        assertTrue("a refused request is closed, not left open", page.requests.none { it.requestId == rq })
        assertTrue(page.events.none { it.type == "grid.switch" })
        val reason = page.events.last { it.type == "request.confirm" }.payload.getString("reason")
        assertEquals("interlock:OPEN_CAUSE_EXTERNAL_UNEXPLAINED,MOTOR_RESTART_UNVERIFIED", reason)
        assertTrue(GridRequests.explain(reason).contains("electrician"))
    }

    @Test fun anInterlockThatAppearsBetweenAuthorizationAndDispatchStopsTheCommandBeforeTheGrantIsSpent() {
        val (master, second, gen) = twoPhones()
        val breaker = FakeBreaker(closed = false)
        GridRequests.submit(second.link, true)
        var calls = 0
        val ledger = MemoryLedger()
        // First check (before authorization) passes; the second check, under the dispatch lock, finds a fault.
        val out = RequestExecutor(master.link, breaker, { gen }, { 1.0 }, ledger = ledger,
            interlocks = { _, _ -> if (++calls == 1) emptyList() else listOf("BREAKER_FAULT") }).process()
        assertEquals(2, calls)
        assertEquals(listOf("ABANDONED"), out.map { it.result })
        assertEquals(0, breaker.sends)
        assertEquals("the actuator was never entered", 0, breaker.fenceRefused)
        val confirm = second.link.sharedState(0).value!!.events.last { it.type == "request.confirm" }
        assertEquals("REJECTED", confirm.payload.getString("outcome"))
        assertEquals("interlock:BREAKER_FAULT", confirm.payload.getString("reason"))
    }

    @Test fun withoutInterlockEvidenceTheExecutorRefusesByDefault() {
        val (master, second, gen) = twoPhones()
        val breaker = FakeBreaker(closed = false)
        GridRequests.submit(second.link, true)
        assertEquals(listOf("REJECTED"), RequestExecutor(master.link, breaker, { gen }, { 1.0 }).process().map { it.result })
        assertEquals(0, breaker.sends)
    }

    @Test fun aNewControllerReviewsAnUncertainChangeLeftByALostControllerThroughTheRealClientAndServer() {
        val (master, second, gen) = twoPhones()
        val eq = "e".repeat(32)
        assertTrue(master.link.sharedEvent("equipment.epoch", JSONObject().put("kind", "inverter").put("epochId", eq).put("reason", "initial").put("atMs", System.currentTimeMillis()), "eq-1", gen).ok)
        assertTrue(master.link.sharedEvent("command.begin", JSONObject().put("commandId", "cLost").put("key", "ac_charging_current").put("from", "10").put("to", "20").put("equipment", eq), "begin-cLost", gen).ok)
        // The master is lost for good mid-write: the owner moves authority to the second phone.
        val nonce = master.link.beginTransfer(second.id).value!!
        val g2 = second.link.acceptTransfer(nonce).value!!; assertTrue(second.link.heartbeat(g2).ok)
        val page = second.link.sharedState(0).value!!
        assertEquals(eq, page.equipment["inverter"])
        assertEquals("UNCONFIRMED", SharedProjection.changes(page.events).single { it.commandId == "cLost" }.state)
        assertEquals(eq, SharedProjection.changes(page.events).single { it.commandId == "cLost" }.equipment)
        // The viewer (old master) and a stale generation are refused; the current controller's review is recorded once.
        assertEquals("not_controller", master.link.sharedEvent("command.review", JSONObject().put("commandId", "cLost").put("observed", "20").put("equipment", eq), "rv-old", gen).reason)
        assertEquals("equipment_changed", second.link.sharedEvent("command.review", JSONObject().put("commandId", "cLost").put("observed", "20").put("equipment", "f".repeat(32)), "rv-wrong", g2).reason)
        val review = JSONObject().put("commandId", "cLost").put("observed", "20").put("equipment", eq)
        assertTrue(second.link.sharedEvent("command.review", review, "review-cLost", g2).ok)
        assertTrue("a lost acknowledgement retried with the same id is a duplicate", second.link.sharedEvent("command.review", JSONObject(review.toString()), "review-cLost", g2).ok)
        assertEquals("not_reviewable", second.link.sharedEvent("command.review", JSONObject(review.toString()), "review-cLost-2", g2).reason)
        val after = SharedProjection.changes(second.link.sharedState(0).value!!.events).single { it.commandId == "cLost" }
        assertEquals("REVIEWED", after.state); assertEquals("the original requester stays on record", master.id, after.by)
    }

    @Test fun ifMasterAuthorityMovesWhileACommandIsInFlightTheResultIsNeverRecordedAsDone() {
        val (master, second, gen) = twoPhones()
        GridRequests.submit(second.link, true)
        val breaker = FakeBreaker(closed = false, onSwitch = {
            val nonce = master.link.beginTransfer(second.id).value!!; assertTrue(second.link.acceptTransfer(nonce).ok)   // master changes mid-command
        })
        val out = RequestExecutor(master.link, breaker, { gen }, { 1000.0 }, interlocks = { _, _ -> emptyList() }).process()
        assertEquals("UNCONFIRMED", out.single().result)
        val page = second.link.sharedState(0).value!!
        assertTrue(page.requests.none { it.state == "CONFIRMED" })
        assertTrue(page.events.none { it.type == "grid.switch" && it.payload.getString("result") == "CONFIRMED" })
        // The old master can no longer write anything for that request, and the server shows it needs a human review.
        assertTrue("the server marks it as needing review", page.requests.any { it.state == "UNCONFIRMED" })
        assertEquals("not_controller", master.link.sharedEvent("request.confirm", JSONObject().put("requestId", out.single().requestId).put("outcome", "CONFIRMED"), "late-1", gen).reason)
    }

    @Test fun dailyTotalsFromTheMasterReachAPhoneWithNoInverterKeyAndAPhoneThatHasItsOwnKeepsItsOwn() {
        val (master, second, gen) = twoPhones()
        master.store.days += PortableDay("2026-12-08", 9.5, 1.0, 2.0, 3.0, 4.0, 7.0, 2800.0, 1900.0)
        assertTrue(engine(master) { gen }.cycle().ok)
        val r = engine(second) { null }.cycle(); assertEquals(1, r.applied)
        assertEquals(9.5, second.store.days.single().pv, 0.0)
        // The master's partial "today" total keeps growing: the newer value replaces the old one on the server and reaches the other phone.
        master.store.days += PortableDay("2026-12-09", 1.0, 0.0, 0.0, 0.0, 0.0, 0.5, 600.0, 300.0)
        master.store.days += PortableDay("2026-12-09", 4.0, 0.0, 0.0, 0.0, 0.0, 1.5, 900.0, 400.0)
        engine(master) { gen }.cycle(); engine(second) { null }.cycle()
        assertTrue(second.store.days.any { it.date == "2026-12-09" })
        // A phone that is not the master never uploads daily totals.
        second.store.days += PortableDay("2026-12-07", 99.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0)
        assertEquals(0, engine(second) { null }.cycle().pushed)
        // A phone holding its own inverter data keeps it.
        val third = pairPhone("phone-third-00003", "Third", master.link.createPairingCode().value!!.code) { null }
        third.store.keyed = true
        assertEquals(0, engine(third) { null }.cycle().applied.let { third.store.days.size })
    }

    @Test fun aServerOutageAndRestartLosesNothingAndRepeatsNothing() {
        val (master, second, gen) = twoPhones()
        master.store.meter += PortableMeterRow(0, "selection", 1_790_000_000_000L, 0, 0, "", 0, master.id)
        assertTrue(engine(master) { gen }.cycle().ok)
        val bill = PortableBill(0, 1, "2026-12-01", 1_790_000_000_000L, "confirmed_entry", mapOf("readingDate" to "2026-12-01", "units" to 412, "amount" to 1825050))
        master.store.bills += bill
        var during: SyncReport? = null
        restartServer(downFor = { during = engine(master) { gen }.cycle() })                     // the server is down for this whole cycle
        assertFalse("an unreachable server is reported, not hidden", during!!.ok); assertEquals(0, during!!.pushed)
        assertEquals(1, master.store.pendingBills(10).size)                                       // still waiting on the phone
        // The reboot kept every credential and the journal; the master must announce itself again before it counts as healthy.
        assertEquals(200, master.link.status().code)
        assertTrue(master.link.heartbeat(master.link.status().value!!.generation).ok)
        val back = engine(master) { gen }.cycle(); assertTrue(back.error, back.ok); assertEquals(1, back.pushed)
        val again = engine(master) { gen }.cycle(); assertEquals(0, again.pushed)
        val got = engine(second) { null }.cycle(); assertEquals(2, got.applied)                  // the selection from before the restart and the bill from after it
        assertEquals(1, second.store.bills.size)
        // Retrying the very same write after an uncertain outcome is answered with the original result, not a second record.
        val dup = master.link.sharedEvent("bill.record", SharedSyncEngine.billPayload(bill), "b-" + master.store.installNonce.take(12) + "-0", gen)
        assertTrue(dup.ok)
        assertEquals(1, engine(second) { null }.cycle().let { second.store.bills.size })
    }

    // ---- audit ARCH-03: the grant is single-use, short-lived, fenced and never replayed ----
    private fun reqState(p: Phone, id: String) = p.link.sharedState(0).value!!.requests.firstOrNull { it.requestId == id }?.state

    @Test fun aGrantThatWasAlreadyHandedOutIsNeverDispatchedAgainAfterACrashOrARepeatedAcknowledgement() {
        val (master, second, gen) = twoPhones()
        val breaker = FakeBreaker(closed = false)
        val rq = GridRequests.submit(second.link, true).value!!
        assertTrue(master.link.sharedEvent("request.authorize", JSONObject().put("requestId", rq), "auth-$rq", gen).ok)
        // The phone received its grant and died before using it (or the reply was lost): the server will not issue it a second time.
        assertNotNull(master.link.sharedEventRaw("request.execute", JSONObject().put("requestId", rq), "exec-$rq", gen).value!!.optJSONObject("grant"))
        val out = RequestExecutor(master.link, breaker, { gen }, { 1.0 }, interlocks = { _, _ -> emptyList() }).process()
        assertEquals("nothing is sent after a restart; the breaker is only read", 0, breaker.sends)
        assertEquals("UNCONFIRMED", out.single().result)
        // A repeat of the very same execute call is acknowledged but carries no grant.
        val again = master.link.sharedEventRaw("request.execute", JSONObject().put("requestId", rq), "exec-$rq", gen).value
        assertNull("a request already closed as unconfirmed gets no second grant", again)
    }

    @Test fun twoExecutorsRacingForTheSameRequestSendTheCommandOnce() {
        val (master, second, gen) = twoPhones()
        val breaker = FakeBreaker(closed = false)
        GridRequests.submit(second.link, true)
        val ledger = MemoryLedger()
        val results = java.util.Collections.synchronizedList(ArrayList<String>())
        val ts = (1..2).map { Thread { results += RequestExecutor(master.link, breaker, { gen }, { 1.0 }, ledger = ledger, interlocks = { _, _ -> emptyList() }).process().map { it.result }.joinToString() } }
        ts.forEach { it.start() }; ts.forEach { it.join() }
        assertEquals(1, breaker.sends)
    }

    @Test fun anAuthorizationDoesNotSurviveTheOwnerChangingTheInstruction() {
        val (master, second, gen) = twoPhones()
        val breaker = FakeBreaker(closed = false)
        val rq = GridRequests.submit(second.link, true).value!!
        assertTrue(master.link.sharedEvent("request.authorize", JSONObject().put("requestId", rq), "auth-$rq", gen).ok)
        val st = second.link.status().value!!
        assertTrue(second.link.submitIntent("KEEP_OFF", st.intentGen, "intent-1").ok)           // another phone chooses Keep OFF after the authorization
        assertTrue(RequestExecutor(master.link, breaker, { gen }, { 1.0 }, interlocks = { _, _ -> emptyList() }).process().isEmpty())
        assertEquals(0, breaker.sends)
        assertNull("the voided request is gone from the open list", reqState(second, rq))
    }

    @Test fun anAuthorizationDoesNotSurviveAChangeOfMasterBetweenAuthorizationAndDispatch() {
        val (master, second, gen) = twoPhones()
        val breaker = FakeBreaker(closed = false)
        val rq = GridRequests.submit(second.link, true).value!!
        assertTrue(master.link.sharedEvent("request.authorize", JSONObject().put("requestId", rq), "auth-$rq", gen).ok)
        val nonce = master.link.beginTransfer(second.id).value!!; assertTrue(second.link.acceptTransfer(nonce).ok)
        assertTrue(RequestExecutor(master.link, breaker, { gen }, { 1.0 }, interlocks = { _, _ -> emptyList() }).process().isEmpty() || breaker.sends == 0)
        assertEquals(0, breaker.sends)
        val late = master.link.sharedEventRaw("request.execute", JSONObject().put("requestId", rq), "exec-$rq", gen)
        assertNull(late.value); assertEquals("not_controller", late.reason)
    }

    @Test fun anOldGrantIsNotUsedAndTheActuatorItselfRefusesWhenTheFenceHasMoved() {
        val (master, second, gen) = twoPhones()
        // 1. The grant is older than its validity window by the time the phone is ready to write.
        var clock = 0L
        val slow = FakeBreaker(closed = false)
        val rq = GridRequests.submit(second.link, true).value!!
        val out = RequestExecutor(master.link, slow, { gen }, { 1.0 }, mono = { clock.also { clock += 11_000 } }, interlocks = { _, _ -> emptyList() }).process()
        assertEquals("ABANDONED", out.single().result); assertEquals(0, slow.sends)
        assertEquals("a request that was never sent is closed as refused, not left hanging", "REJECTED", reqState(second, rq).let { it ?: "REJECTED" })
        // 2. The authority changes after the final check but before the physical write: the actuator's own fence call says no.
        val rq2 = GridRequests.submit(second.link, false).value!!
        var authorityMoved = false
        val moved = FakeBreaker(closed = true, onRead = { authorityMoved = true })      // the authority changes right after the executor's last check
        val out2 = RequestExecutor(master.link, moved, { if (authorityMoved) gen + 1 else gen }, { 1.0 }, interlocks = { _, _ -> emptyList() }).process()
        assertEquals(0, moved.sends); assertEquals("the actuator's own fence refused the write", 1, moved.fenceRefused)
        assertTrue("never reported as done: ${out2.single().result}", out2.single().result in setOf("ABANDONED", "REJECTED", "UNCONFIRMED"))
        assertNotEquals(rq, rq2)
    }

    @Test fun remoteInstructionChangeAfterReadBeforeDispatchRefusesTheFakeWrite(){
        val (master,second,gen)=twoPhones()
        val rq=GridRequests.submit(second.link,true).value!!
        var changed=false
        val breaker=FakeBreaker(closed=false,onRead={
            if(!changed){
                changed=true
                val current=second.link.status().value!!
                assertTrue(second.link.submitIntent("KEEP_OFF",current.intentGen,"late-intent-01").ok)
            }
        })
        val out=RequestExecutor(master.link,breaker,{gen},{null}, interlocks = { _, _ -> emptyList() }).process()
        assertTrue(changed);assertEquals(0,breaker.sends);assertEquals(1,breaker.fenceRefused)
        assertNotEquals("CONFIRMED",out.single().result)
        assertTrue(second.link.sharedState(0).value!!.events.none{
            it.type=="grid.switch" && it.payload.optString("requestId")==rq && it.payload.optString("result")=="CONFIRMED"
        })
    }

    @Test fun realRemoteTransferAfterReadBeforeDispatchRefusesTheFakeWrite(){
        val (master,second,gen)=twoPhones()
        GridRequests.submit(second.link,true)
        var moved=false
        val breaker=FakeBreaker(closed=false,onRead={
            if(!moved){
                moved=true
                val nonce=master.link.beginTransfer(second.id).value!!
                assertTrue(second.link.acceptTransfer(nonce).ok)
            }
        })
        // Deliberately keep the old local generation cached throughout.
        val out=RequestExecutor(master.link,breaker,{gen},{null}, interlocks = { _, _ -> emptyList() }).process()
        assertTrue(moved);assertEquals(0,breaker.sends);assertEquals(1,breaker.fenceRefused)
        assertNotEquals("CONFIRMED",out.single().result)
        assertTrue(second.link.sharedState(0).value!!.requests.any{it.state=="UNCONFIRMED"})
    }

    @Test fun lastServerFenceIsSingleUseAndAViewerCannotConsumeIt(){
        val (master,second,gen)=twoPhones()
        val rq=GridRequests.submit(second.link,true).value!!
        assertTrue(master.link.sharedEvent("request.authorize",JSONObject().put("requestId",rq),"auth-$rq",gen).ok)
        val j=master.link.sharedEventRaw("request.execute",JSONObject().put("requestId",rq),"exec-$rq",gen).value!!.getJSONObject("grant")
        val g=ExecutionGrant(j.getString("id"),rq,gen,j.getLong("intentGen"),j.getLong("validMs"))
        assertFalse(second.link.consumeDispatch(g,"ON").ok)
        assertFalse(master.link.consumeDispatch(g,"OFF").ok)
        assertTrue(master.link.consumeDispatch(g,"ON").ok)
        assertFalse(master.link.consumeDispatch(g,"ON").ok)
    }

    @Test fun theActuatorWritesNothingWhenItsOwnFenceCheckFails() {
        val b = FakeBreaker(closed = false)
        assertFalse(b.switchTo(true, DispatchFence { false }))
        assertEquals(0, b.sends); assertEquals(1, b.fenceRefused)
    }

    @Test fun aBreakerThatReportsTheOppositeStateIsNeverConfirmed() {
        val (master, second, gen) = twoPhones()
        val breaker = FakeBreaker(closed = true, obeys = false)         // asked to open, still reports closed
        val rq = GridRequests.submit(second.link, false).value!!
        assertEquals("UNCONFIRMED", RequestExecutor(master.link, breaker, { gen }, { 1.0 }, interlocks = { _, _ -> emptyList() }).process().single().result)
        assertEquals(1, breaker.sends)
        val force = master.link.sharedEventRaw("request.confirm", JSONObject().put("requestId", rq).put("outcome", "CONFIRMED"), "force-$rq", gen)
        assertNull("the server refuses CONFIRMED for a request whose read-back differed", force.value)
        assertNotEquals("CONFIRMED", reqState(second, rq))
    }
}
