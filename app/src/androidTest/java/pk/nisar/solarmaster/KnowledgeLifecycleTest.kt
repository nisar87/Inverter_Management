package pk.nisar.solarmaster

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.*
import pk.nisar.solarmaster.data.db.*
import java.time.LocalDate

/**
 * LAI-FINAL-01/02/03/06 on real Room through the production repositories: knowledge carried over a battery replacement by physics,
 * a new solar array learned again, drift taking knowledge out of use for reassessment, the recall cache never crossing equipment,
 * and a consultation begun under a previous controller neither spending the allowance nor writing knowledge.
 */
class KnowledgeLifecycleTest {
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var db: HistoryDatabase
    private val oldBank = "a".repeat(32); private val newBank = "c".repeat(32)
    private val days = (0 until 40).map { ReplayDay(LocalDate.of(2026, 9, 1).plusDays(it.toLong()), 2.6 + (it % 4) * 0.2, 12.0, if (it % 6 == 0) 50.0 else 85.0) }
    private val ev = ValidationEvidence(days, 9600.0, Policy())

    @Before fun setUp() {
        Store.init(ctx); DeviceLinkRepository.stopLoop(); Store.set("install_member", ""); Store.set("server_url", "")
        db = Room.inMemoryDatabaseBuilder(ctx, HistoryDatabase::class.java).allowMainThreadQueries().build()
        ExperienceRepository.database = { db }
    }
    @After fun tearDown() {
        db.close(); ExperienceRepository.database = { History.meterDatabase() }; AiRepository.optedIn = false
        ExperienceRecall.currentScope = { EquipmentProfiles.epochs().let { ExperienceRecall.Scope(DeviceLinkRepository.installationScope(), it["battery"], it["array"]) } }
        ExperienceRecall.set(null, null)
    }

    private fun add(p: Principle, epoch: String?, status: KnowledgeStatus = KnowledgeStatus.OBSERVED) =
        KnowledgeRepository.addPrinciple(db, p, status, "LOCAL", JSONObject(), "standalone", epoch, "statement", 1L)

    @Test fun aLargerBankKeepsHouseholdKnowledgeReExpressedAndRelearnsWhatBelongedToTheOldBank() {
        add(Principle(PrincipleKind.NIGHT_DEMAND, mapOf("demandMarginFactor" to 1.2, "extraReservePct" to 10.0)), oldBank)
        add(Principle(PrincipleKind.CHARGE_RECOVERY, mapOf("recoveryReservePct" to 8.0)), oldBank)
        add(Principle(PrincipleKind.USABLE_CAPACITY, mapOf("capacityFactor" to 0.8)), oldBank)
        add(Principle(PrincipleKind.GRID_BUDGET, mapOf("budgetHeadroomPct" to 10.0)), null)
        val change = EquipmentChange("battery", "flooded-lead-acid", "flooded-lead-acid", 5520.0, 10000.0)
        val missing = KnowledgeRepository.transfer(db, change, oldBank, newBank, "standalone", ev, 5L)
        val now = KnowledgeRepository.activeAll(db, mapOf("battery" to newBank))
        assertEquals(1.2, now.getValue(PrincipleKind.NIGHT_DEMAND).second["demandMarginFactor"], 1e-9)
        assertEquals("the same energy of margin on the larger bank", 5.52, now.getValue(PrincipleKind.NIGHT_DEMAND).second["extraReservePct"], 1e-9)
        assertEquals("TRANSFER", now.getValue(PrincipleKind.NIGHT_DEMAND).first.origin)
        assertFalse("the old bank's capacity is not the new bank's", PrincipleKind.USABLE_CAPACITY in now)
        assertTrue(PrincipleKind.USABLE_CAPACITY in missing)
        assertTrue("household knowledge without equipment stays in force", PrincipleKind.GRID_BUDGET in now)
        // Recovery knowledge was carried within the chemistry family only after its own test on current evidence.
        val rec = db.experience().knowledgeHistory(PrincipleKind.CHARGE_RECOVERY.key).first { it.equipmentEpoch == newBank }
        assertTrue(rec.status in setOf("SIMULATION_TESTED", "HYPOTHESIS", "REJECTED"))
        assertTrue(JSONObject(rec.provenance).getString("statusNote").isNotEmpty())
        // The old bank's knowledge is history, still there.
        assertNotNull(KnowledgeRepository.active(db, PrincipleKind.USABLE_CAPACITY, mapOf("battery" to oldBank)))
        val nightRevisions = db.experience().knowledgeHistory(PrincipleKind.NIGHT_DEMAND.key).size
        KnowledgeRepository.transfer(db, change, oldBank, newBank, "standalone", ev, 6L)
        assertEquals("carrying over again adds nothing already carried", nightRevisions, db.experience().knowledgeHistory(PrincipleKind.NIGHT_DEMAND.key).size)
    }

    private fun night(i: Int, rev: Int, within: Boolean) = ExperienceEpisode(episodeKey = "standalone|NIGHT_PLAN|$i", installation = "standalone", kind = "NIGHT_PLAN",
        startedAt = 1_000_000L + i * 86_400_000L, endedAt = 1_000_000L + i * 86_400_000L + 3_600_000, equipment = "{}", engineVersion = "e", policyVersion = "p",
        situation = "{}", features = "{}", strategies = "[]", chosen = "GRID_ON", confidence = "LOW", consultationKey = null,
        knowledgeUsed = JSONObject().put("hypothesisRevision", rev).toString(), decisionStatus = "SIMULATED", authority = "standalone",
        outcome = JSONObject().put("demandWithinBand", within).toString(), outcomeStatus = "OBSERVED", objectiveMet = null, permanent = true, createdAt = 1, updatedAt = 1)

    @Test fun knowledgeWhoseRecentNightsContradictItIsTakenOutOfUseAndReassessed() {
        val k = add(Principle(PrincipleKind.NIGHT_DEMAND, mapOf("demandMarginFactor" to 1.1, "extraReservePct" to 0.0)), oldBank, KnowledgeStatus.ESTABLISHED)
        (0 until 20).forEach { db.experience().insertEpisode(night(it, k.revision, true)) }
        (20 until 28).forEach { db.experience().insertEpisode(night(it, k.revision, it % 3 == 0)) }
        val drifted = KnowledgeRepository.reassessDrift(db, mapOf("battery" to oldBank), "standalone", ev, 9L)
        assertEquals(listOf(PrincipleKind.NIGHT_DEMAND), drifted)
        val history = db.experience().knowledgeHistory(PrincipleKind.NIGHT_DEMAND.key)
        assertEquals("HYPOTHESIS", history.first { it.revision == k.revision }.status)
        assertTrue(JSONObject(history.first { it.revision == k.revision }.provenance).getString("statusNote").startsWith("Reassessing"))
        val again = history.first { it.revision != k.revision }
        assertEquals("REASSESSMENT", again.origin)
        assertTrue("re-tested on current evidence", again.status in setOf("SIMULATION_TESTED", "REJECTED", "HYPOTHESIS"))
        assertTrue(KnowledgeRepository.reassessDrift(db, mapOf("battery" to oldBank), "standalone", ev, 10L).isEmpty() ||
            KnowledgeRepository.active(db, PrincipleKind.NIGHT_DEMAND, mapOf("battery" to oldBank))?.first?.revision != k.revision)
    }

    @Test fun theRecallCacheNeverCrossesInstallationOrEquipment() {
        var scope = ExperienceRecall.Scope("standalone", oldBank, "arr1")
        ExperienceRecall.currentScope = { scope }
        ExperienceRecall.set(null, 3 to PlanningHypothesis(1.3, 10.0), mapOf(PrincipleKind.SOLAR_RELIANCE to (2 to Principle(PrincipleKind.SOLAR_RELIANCE, mapOf("harvestFactor" to 0.8)))))
        assertEquals(1.3, ExperienceRecall.correction(), 1e-9); assertEquals(0.8, ExperienceRecall.adjustments().harvestFactor, 1e-9)
        scope = scope.copy(battery = newBank)
        assertNull("another bank: nothing learned applies until recalled for it", ExperienceRecall.hypothesis)
        assertEquals(1.0, ExperienceRecall.correction(), 1e-9); assertEquals(0.0, ExperienceRecall.extraReservePct(), 1e-9)
        assertEquals(PlanAdjustments(), ExperienceRecall.adjustments())
        scope = ExperienceRecall.Scope("inst-other", oldBank, "arr1")
        assertTrue(ExperienceRecall.principles.isEmpty())
    }

    @Test fun aConsultationBegunUnderAPreviousControllerNeitherSpendsNorLearns() {
        AiRepository.optedIn = true
        var calls = 0; var valid = true
        val reply = JSONObject().put("schema", "consult-2").put("interpretation", "x").put("missingInformation", JSONArray())
            .put("proposals", JSONArray().put(JSONObject().put("principle", "NIGHT_DEMAND").put("values", JSONObject().put("demandMarginFactor", 1.2).put("extraReservePct", 3.0))
                .put("appliesWhen", "winter"))).put("conditions", JSONArray()).put("benefits", JSONArray()).put("drawbacks", JSONArray()).put("assumptions", JSONArray())
            .put("principles", JSONArray()).put("measurements", JSONArray()).put("confidence", "low")
        AiConsultant.transport = { calls++; valid = false; "ok" to JSONObject().put("status", "ok").put("consultation", JSONObject().put("response", reply).put("provider", "fake").put("model", "f1")) }
        val evidence = JSONObject().put("nightHighKwh", 3.0).put("reserveLowPct", 70.0).put("uncertaintyPct", 8.0)
        // Authority lost while the request was out: the reply is recorded, never learned from.
        assertEquals("not-controller", AiConsultant.consult(db, "UNFAMILIAR", JSONObject(evidence.toString()), "standalone", 1_000L, ev, { valid }, mapOf("battery" to oldBank)))
        assertEquals(1, calls)
        assertEquals("REJECTED", db.experience().consultations(5).single().validation)
        assertTrue(db.experience().knowledgeHistory(PrincipleKind.NIGHT_DEMAND.key).isEmpty())
        // Authority already gone: not sent at all, so nothing is spent.
        assertEquals("not-controller", AiConsultant.consult(db, "RECOVERY", JSONObject(evidence.toString()), "standalone", 2_000L, ev, { false }, mapOf("battery" to oldBank)))
        assertEquals(1, calls)
        // AsyncAuthority: a token from one controller generation never validates under another.
        val a = AsyncAuthority.Token("inst-x", "controller@1", "e", mapOf("battery" to oldBank))
        AsyncAuthority.current = { a }
        assertTrue(AsyncAuthority.still(a))
        AsyncAuthority.current = { a.copy(authority = "controller@2") }
        assertFalse(AsyncAuthority.still(a))
        AsyncAuthority.current = { a.copy(epochs = mapOf("battery" to newBank)) }
        assertFalse(AsyncAuthority.still(a))
        AsyncAuthority.current = { PlanOutcomeRepository.binding()?.let { b -> AsyncAuthority.Token(b.installation, b.authority, b.equipment, EquipmentProfiles.epochs()) } }
    }

    /** LAI-FINAL-03: one bank's ledger from its own epoch window only (one reading per minute across sources). */
    @Test fun aBanksLedgerCountsOnlyItsOwnWindowOnce() {
        val zone = MeterAccounting.zone
        val day = LocalDate.of(2026, 11, 2); val start = day.atStartOfDay(zone).toEpochSecond() / 60
        db.sources().add(HistorySourceRow("live-inverter", "inverter", "live", 1, null, 1, "VERIFIED", "live"))
        db.sources().add(HistorySourceRow("import-a", "inverter", "import", 1, null, 1, "VERIFIED", "import"))
        fun row(src: String, i: Long) = TelemetryRow(src, start + i, "x", null, null, null, null, 400.0, null,
            battV = when { i < 30 -> 28.5; i in 1000L until 1020L -> 23.5; else -> 25.6 }, chargeA = if (i < 600) 10.0 else 0.0, dischargeA = if (i < 600) 0.0 else 5.0,
            reportedSoc = null, pvV = null, pvW = null, temps = "", mode = "L", faultCode = "0")
        db.telemetry().insert((0 until 1440L).map { row("live-inverter", it) })
        db.telemetry().insert((0 until 600L).map { row("import-a", it) })                 // overlapping minutes from a second source
        db.telemetry().insert((0 until 1440L).map { row("live-inverter", it + 2 * 1440) }) // a later day: after this bank was retired
        val p = EquipmentProfile("bank-1", "battery", "standalone", start * 60_000, (start + 1440) * 60_000, null,
            JSONObject().put("chemistry", "Tubular flooded").put("cellVolts", 12.0).put("series", 2).put("capacityAh", 200.0).toString(), "OWNER_ENTERED", "{}", 1L)
        db.experience().insertProfile(p)
        val l = BatteryLifetimeRepository.ledger(db, p, (start + 4 * 1440) * 60_000)
        assertEquals("charged once, not twice where sources overlap", 100.0, l.chargeAh, 1e-6)
        assertEquals(70.0, l.dischargeAh, 1e-6)
        assertEquals(1, l.measuredDays); assertEquals(1, l.fullChargeDays)
        assertEquals(20L, l.lowVoltMinutes); assertEquals(0L, l.highVoltMinutes)
        assertEquals("no maker voltages confirmed: provisional", "PROVISIONAL", l.thresholds)
        BatteryLifetimeRepository.refreshLedgers(db, 5L)
        assertEquals(100.0, JSONObject(db.experience().profiles("battery").single().learned).getJSONObject("ledger").getDouble("chargeAh"), 1e-6)
    }

    @Test fun revisionsAndMeasuredOutcomesNeverRetireAnotherInstallationsKnowledge(){
        val p=Principle(PrincipleKind.GRID_BUDGET,mapOf("budgetHeadroomPct" to 10.0))
        fun addFor(installation:String,stamp:Long)=KnowledgeRepository.addPrinciple(db,p,KnowledgeStatus.OBSERVED,
            "LOCAL",JSONObject(),installation,null,"fixture",stamp)
        val old=addFor("installation-A",100)
        val other=addFor("installation-B",200)
        val new=addFor("installation-A",300)
        val history=db.experience().knowledgeHistory(p.kind.key)
        assertEquals(3,history.size)
        assertFalse(history.first{it.id==old.id}.current)
        val preserved=history.first{it.id==other.id}
        assertTrue(preserved.current);assertEquals(200L,preserved.updatedAt)
        assertTrue(history.first{it.id==new.id}.current)
        KnowledgeRepository.recordOutcome(db,p.kind,other.revision,false,400,"installation-A")
        assertEquals(preserved,db.experience().knowledgeHistory(p.kind.key).first{it.id==other.id})
        assertEquals(new.id,KnowledgeRepository.active(db,p.kind,emptyMap(),"installation-A")!!.first.id)
        assertEquals(other.id,KnowledgeRepository.active(db,p.kind,emptyMap(),"installation-B")!!.first.id)
    }

    @Test fun equipmentAndLearningRecordsAreReadOnlyWithinTheSelectedInstallation(){
        val inst=DeviceLinkRepository.installationScope()
        val other="different-installation"
        fun profile(id:String,site:String,retired:Long?=null)=EquipmentProfile(id,"battery",site,100,retired,null,"{}","OWNER_ENTERED","{}",100)
        val p=profile("own-bank",inst)
        val q=profile("foreign-bank",other)
        db.experience().insertProfile(p);db.experience().insertProfile(q)
        assertEquals(p,EquipmentProfiles.active(db,"battery",inst,p.epochId))
        assertNull(EquipmentProfiles.active(db,"battery",inst,q.epochId))
        assertTrue(EquipmentProfiles.profileConflict(db,inst,"battery",q.epochId))
        assertFalse(EquipmentProfiles.profileConflict(db,inst,"battery",p.epochId))
        val retired=profile("old-bank",inst,200)
        db.experience().insertProfile(retired)
        assertTrue(EquipmentProfiles.profileConflict(db,inst,"battery",retired.epochId))
        val principle=Principle(PrincipleKind.GRID_BUDGET,mapOf("budgetHeadroomPct" to 10.0))
        KnowledgeRepository.addPrinciple(db,principle,KnowledgeStatus.OBSERVED,"LOCAL",JSONObject(),inst,null,"own",100)
        KnowledgeRepository.addPrinciple(db,principle,KnowledgeStatus.OBSERVED,"LOCAL",JSONObject(),other,null,"foreign",200)
        fun receipt(site:String,stamp:Long)=AiConsultation(requestKey=site,installation=site,trigger="UNFAMILIAR",schemaVersion=2,
            evidence="{}",provider="anthropic",model=site,response="{}",validation="REJECTED",validationReason="",costMicroUsd=1200,createdAt=stamp,answeredAt=stamp+1)
        db.experience().insertConsultation(receipt(inst,100));db.experience().insertConsultation(receipt(other,200))
        val v=IntelligenceOverview.load(inst)
        assertEquals(inst,v.installation)
        assertEquals(listOf(inst),v.consultations.map{it.model})
        assertEquals(1,v.knowledge.size)
        assertEquals(2,v.banks.size)
        assertEquals(q,db.experience().profileByEpoch(q.epochId))
        assertTrue(runCatching{IntelligenceOverview.load(other)}.isFailure)
    }
}
