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
 * LAI-03 acceptance on real Room with a fake AI: an unfamiliar situation starts a consultation by itself; an incorrect reply is
 * rejected with its evidence kept; AI being unavailable changes nothing; a known mistake is not adopted again; simulation decides
 * promotion; contradicting outcomes retire a hypothesis and the previous one is used again.
 */
class AiConsultantTest {
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var db: HistoryDatabase
    private val pc = PlanningContext(1L, null, null, null, 11.0, 8.0, 10.0, 0.0, 85.0, 8.0, 9600.0, listOf(9_000L, 5_000L), 0, null, PumpEvidence.CLEAR, 600.0, Intent.AUTO, null)
    private val plan get() = IntelligenceEngine.plan(pc)
    private val days = (0 until 40).map { ReplayDay(LocalDate.of(2026, 9, 1).plusDays(it.toLong()), 2.6 + (it % 4) * 0.2, 12.0, 80.0) }
    private var calls = 0
    private fun respond(r: JSONObject?, status: String = "ok", provider: String = "fake", model: String = "fake-1") { AiConsultant.transport = { calls++; status to r?.let { JSONObject().put("status", status).put("consultation", JSONObject()
        .put("response", it).put("provider", provider).put("model", model).put("costMicroUsd", 1200)) } } }
    private fun reply(f: Double, x: Double, schema: String = "consult-2") = JSONObject().put("schema", schema).put("interpretation", "Unfamiliar winter night.")
        .put("missingInformation", JSONArray()).put("proposals", JSONArray().put(JSONObject().put("principle", "NIGHT_DEMAND")
            .put("values", JSONObject().put("demandMarginFactor", f).put("extraReservePct", x)).put("appliesWhen", "Winter nights")))
        .put("conditions", JSONArray()).put("benefits", JSONArray()).put("drawbacks", JSONArray()).put("assumptions", JSONArray())
        .put("principles", JSONArray()).put("measurements", JSONArray()).put("confidence", "low")
    private fun consider(now: Long) = AiConsultant.consider(db, pc, plan, "standalone", "b".repeat(32), now, { days }, 9600.0, Policy())

    @Before fun setUp() {
        Store.init(ctx); DeviceLinkRepository.stopLoop(); Store.set("install_member", ""); Store.set("server_url", "")
        AiRepository.optedIn = true
        db = Room.inMemoryDatabaseBuilder(ctx, HistoryDatabase::class.java).allowMainThreadQueries().build()
        ExperienceRepository.database = { db }; ExperienceRecall.set(CaseBasedReasoning.assess(CaseFeatures(null, null, null, null, "winter", null, null, null, null), emptyList()), null)
    }
    @After fun tearDown() { AiRepository.optedIn = false; DeviceLinkRepository.unlink(); Store.set("server_url",""); Store.set("install_member",""); db.close(); ExperienceRepository.database = { History.meterDatabase() }; ExperienceRecall.set(null, null) }

    @Test fun anUnfamiliarSituationConsultsOnceAndTheReplyIsOnlyASuggestionUntilSimulated() {
        respond(reply(1.2, 3.0))
        val v = consider(1_000L)
        assertEquals(1, calls); assertTrue(v, v in setOf("ACCEPTED_AS_HYPOTHESIS", "REJECTED"))
        val c = db.experience().consultations(5).single()
        assertEquals("UNFAMILIAR", c.trigger); assertEquals("fake-1", c.model); assertTrue(c.validationReason.startsWith("Simulation"))
        assertEquals("already-today", consider(2_000L)); assertEquals(1, calls)
        val k = db.experience().knowledgeHistory(KnowledgeRepository.NIGHT_HYPOTHESIS).single()
        assertEquals("AI", k.origin); assertTrue(k.status in setOf("SIMULATION_TESTED", "REJECTED", "HYPOTHESIS"))
    }

    @Test fun anIncorrectReplyIsRejectedAndItsEvidenceKept() {
        respond(reply(1.2, 3.0, schema = "consult-0"))
        assertEquals("ok", consider(1_000L))
        val c = db.experience().consultations(5).single()
        assertEquals("REJECTED", c.validation); assertTrue(JSONObject(c.evidence).has("evidence"))
        assertTrue(db.experience().knowledgeHistory(KnowledgeRepository.NIGHT_HYPOTHESIS).isEmpty())
    }

    @Test fun whenAiIsUnavailableNothingChangesAndThatIsRecorded() {
        respond(null, "unreachable")
        consider(1_000L)
        assertEquals("UNAVAILABLE", db.experience().consultations(5).single().validation)
        assertNull(KnowledgeRepository.activeHypothesis(db, "b".repeat(32)))
        assertEquals(1.0, ExperienceRecall.correction(), 0.0)
    }

    @Test fun aKnownMistakeIsNotAdoptedAgainAndContradictionFallsBackToThePreviousRevision() {
        val bat = "b".repeat(32)
        val good = KnowledgeRepository.addRevision(db, PlanningHypothesis(1.1, 0.0), KnowledgeStatus.SIMULATION_TESTED, "LOCAL", JSONObject(), "standalone", bat, "good", 1L)
        val bad = KnowledgeRepository.addRevision(db, PlanningHypothesis(1.4, 10.0), KnowledgeStatus.SIMULATION_TESTED, "AI", JSONObject(), "standalone", bat, "bad", 2L)
        assertEquals(bad.revision, KnowledgeRepository.activeHypothesis(db, bat)!!.first.revision)
        repeat(3) { KnowledgeRepository.recordOutcome(db, bad.revision, false, 3L) }
        assertEquals("CONTRADICTED", db.experience().knowledgeHistory(KnowledgeRepository.NIGHT_HYPOTHESIS).first { it.revision == bad.revision }.status)
        assertEquals("the previous validated revision is used again", good.revision, KnowledgeRepository.activeHypothesis(db, bat)!!.first.revision)
        respond(reply(1.4, 10.0))
        assertEquals("REJECTED", consider(5_000L))
        assertTrue(db.experience().consultations(5).first().validationReason.contains("tried before and contradicted"))
        assertNull("another battery bank never uses it", KnowledgeRepository.activeHypothesis(db, "c".repeat(32)))
    }

    /** LAI acceptance: changing the AI provider keeps portable knowledge and the provenance of every earlier revision. */
    @Test fun aChangedProviderKeepsEarlierKnowledgeAndItsProvenance() {
        respond(reply(1.2, 3.0))
        consider(1_000L)
        val first = db.experience().knowledgeHistory(KnowledgeRepository.NIGHT_HYPOTHESIS).single()
        respond(reply(1.3, 2.0), provider = "other", model = "other-2")
        consider(1_000L + 2 * 86_400_000L)
        assertEquals(2, calls)
        assertEquals(setOf("fake-1", "other-2"), db.experience().consultations(5).map { it.model }.toSet())
        val history = db.experience().knowledgeHistory(KnowledgeRepository.NIGHT_HYPOTHESIS)
        assertEquals(2, history.size)
        val kept = history.first { it.revision == first.revision }
        assertEquals("fake-1", JSONObject(kept.provenance).getString("model"))
        assertEquals(first.parameters, kept.parameters)
        assertEquals("other-2", JSONObject(history.first { it.revision != first.revision }.provenance).getString("model"))
    }

    @Test fun campaignReceiptsArePortableAndCachedRepliesCannotCreateAnotherRevision() {
        val start=1_800_000_000_000L
        val campaignId="12345678-1234-1234-1234-123456789abc"
        Store.set("server_url","https://solar.example.com");Store.set("device_token_origin","https://solar.example.com");Store.deviceToken="tok"
        AiRepository.optedIn=true
        val campaign=IntensiveStatus("active","anthropic",campaignId,start,start+25*86_400_000L,start+25*86_400_000L,
            1,"household_discovery",1,1,100_000_000,0,0,99_000_000,0,0,false,"claude-sonnet-5-5",null)
        DeviceLinkRepository.state.value=LinkState(ai=AiStatus(true,99_000_000,0,99_000_000,null,campaign),aiStatusAtMono=DeviceLinkRepository.monoClock())
        val inst=DeviceLinkRepository.installationScope()
        val receipt="il:"+"a".repeat(56)
        var responseStatus="ok"
        AiConsultant.transport={ body ->
            calls++
            assertEquals(campaignId,body.getString("campaignId"));assertEquals("intensive",body.getString("providerMode"))
            responseStatus to JSONObject().put("key",receipt).put("consultation",JSONObject()
                .put("provider","anthropic").put("model","claude-sonnet-5-5").put("campaignId",campaignId)
                .put("phase","household_discovery").put("costMicroUsd",1200).put("evidence",JSONObject().put("observedMinutes",12))
                .put("response",reply(1.2,3.0)))
        }
        fun run(at:Long)=AiConsultant.consult(db,"UNFAMILIAR",JSONObject(),inst,at,ValidationEvidence(days,9600.0,Policy()),
            epochs=mapOf("battery" to "b".repeat(32)),expectedCampaign=campaignId)
        run(start)
        assertEquals(1,calls)
        val key=inst+"|il-receipt|"+campaignId+"|"+receipt
        val kept=db.experience().consultation(key)!!
        assertEquals(12,JSONObject(kept.evidence).getJSONObject("serverEvidence").getInt("observedMinutes"))
        assertEquals(1200L,kept.costMicroUsd)
        assertEquals("already-slot",run(start+1000));assertEquals(1,calls)
        responseStatus="cached"
        assertEquals("cached",run(start+1_800_000));assertEquals(2,calls)
        assertEquals(1,db.experience().knowledgeHistory(KnowledgeRepository.NIGHT_HYPOTHESIS).size)
        assertEquals(1,db.experience().consultations(20).count{it.costMicroUsd!=null})
    }

    @Test fun journalRecoveryIsArchivalIdempotentAndDoesNotOverwriteCanonicalValidation(){
        val id="12345678-1234-1234-1234-123456789abc"
        val key="il:"+"b".repeat(56)
        val stamp=1_800_000_000_000L
        val c=JSONObject().put("kind","consultation").put("trigger","UNFAMILIAR").put("provider","anthropic")
            .put("campaignId",id).put("phase","household_discovery").put("model","claude-sonnet-5-5")
            .put("generatedAt",java.time.Instant.ofEpochMilli(stamp).toString())
            .put("response",reply(1.2,3.0)).put("evidence",JSONObject().put("observedMinutes",12))
            .put("costMicroUsd",1200).put("costEstimated",false)
        val json=JSONObject().put("status","ok").put("schema",1).put("campaignId",id)
            .put("after",0).put("upTo",1).put("total",1).put("more",false)
            .put("receipts",JSONArray().put(JSONObject().put("ordinal",1).put("key",key).put("consultation",c)))
        val page=IntensiveReceiptPage.parse(json,id,0L)
        assertFalse(IntensiveReceiptRepository.applyPage(db,"house",page,{false},stamp+180_000))
        assertTrue(db.experience().consultations(10).isEmpty())
        assertTrue(IntensiveReceiptRepository.applyPage(db,"house",page,{true},stamp+180_000))
        val r=db.experience().consultation("house|il-recovered|"+id+"|"+key)!!
        assertEquals("RECOVERED_REVIEW",r.validation);assertNull(r.costMicroUsd)
        assertEquals(1200L,JSONObject(r.evidence).getLong("ledgerCostMicroUsd"))
        assertTrue(IntensiveReceiptRepository.applyPage(db,"house",page,{true},stamp+190_000))
        assertEquals(1,db.experience().consultations(10).size)
        assertTrue(db.experience().knowledgeHistory(KnowledgeRepository.NIGHT_HYPOTHESIS).isEmpty())
        db.experience().insertConsultation(r.copy(id=0,requestKey="other|il-receipt|"+id+"|"+key,
            installation="other",validation="ACCEPTED_AS_HYPOTHESIS",costMicroUsd=1200))
        assertTrue(IntensiveReceiptRepository.applyPage(db,"other",page,{true},stamp+200_000))
        assertNull(db.experience().consultation("other|il-recovered|"+id+"|"+key))
        assertEquals("ACCEPTED_AS_HYPOTHESIS",db.experience().consultation("other|il-receipt|"+id+"|"+key)!!.validation)
        assertTrue(runCatching{IntensiveReceiptPage.parse(json,id,1L)}.isFailure)
    }

    @Test fun completedClaudeCampaignSuppliesOnlyCurrentValidatedKnowledgeToOpenAi(){
        val now=1_800_000_000_000L
        val id="12345678-1234-1234-1234-123456789abc"
        Store.set("server_url","https://solar.example.com");Store.set("device_token_origin","https://solar.example.com");Store.deviceToken="tok"
        AiRepository.optedIn=true // opt-in is scoped to the installation selected just above
        val inst=DeviceLinkRepository.installationScope();val bat="b".repeat(32)
        val epochs=mapOf("battery" to bat,"array" to "a".repeat(32))
        val p=Principle(PrincipleKind.NIGHT_DEMAND,mapOf("demandMarginFactor" to 1.2,"extraReservePct" to 3.0))
        fun seed(principle:Principle,status:KnowledgeStatus,installation:String,epoch:String?,stamp:Long)=
            KnowledgeRepository.addPrinciple(db,principle,status,"AI",
                JSONObject().put("provider","anthropic").put("campaignId",id),installation,epoch,"fixture",stamp)
        val first=seed(p,KnowledgeStatus.SIMULATION_TESTED,inst,bat,now-5000)
        seed(Principle(PrincipleKind.NIGHT_DEMAND,mapOf("demandMarginFactor" to 1.4,"extraReservePct" to 9.0)),KnowledgeStatus.ESTABLISHED,"different-installation",bat,now-4000)
        seed(Principle(PrincipleKind.SOLAR_RELIANCE,mapOf("harvestFactor" to 0.7)),KnowledgeStatus.OBSERVED,inst,"c".repeat(32),now-3000)
        seed(Principle(PrincipleKind.USABLE_CAPACITY,mapOf("capacityFactor" to 0.7)),KnowledgeStatus.REJECTED,inst,bat,now-2000)
        seed(Principle(PrincipleKind.CHARGE_RECOVERY,mapOf("recoveryReservePct" to 10.0)),KnowledgeStatus.HYPOTHESIS,inst,bat,now-1000)
        // The cached recall deliberately has no learned principle; only Room is authoritative here.
        ExperienceRecall.set(null,null)
        val completed=IntensiveStatus("complete","openai",id,now-25*86_400_000L,now,now+86_400_000L,
            25,"knowledge_consolidation",100,1200,100_000_000,400_000,0,98_600_000,10,0,true,null,"duration_complete")
        fun status(){DeviceLinkRepository.state.value=LinkState(ai=AiStatus(true,1_000_000,0,1_000_000,null,completed),aiStatusAtMono=DeviceLinkRepository.monoClock())}
        status()
        var provider="openai"
        AiConsultant.transport={body->
            calls++
            assertEquals("normal",body.getString("providerMode"))
            assertFalse(body.has("campaignId"))
            val a=body.getJSONObject("evidence").getJSONArray("currentPrinciples")
            assertEquals(1,a.length());val kept=a.getJSONObject(0)
            assertEquals("NIGHT_DEMAND",kept.getString("principle"))
            assertEquals(1.2,kept.getJSONObject("values").getDouble("demandMarginFactor"),0.0)
            assertFalse(a.toString().contains(id));assertFalse(a.toString().contains(bat))
            "ok" to JSONObject().put("consultation",JSONObject().put("provider",provider).put("model","fixture")
                .put("response",reply(1.2,3.0)).put("costMicroUsd",1200))
        }
        val ev=ValidationEvidence(days,9600.0,Policy())
        assertEquals("ACCEPTED_AS_HYPOTHESIS",AiConsultant.consult(db,"UNFAMILIAR",JSONObject(),inst,now,ev,epochs=epochs))
        assertEquals(1,calls)
        assertEquals(2,db.experience().knowledgeHistory(PrincipleKind.NIGHT_DEMAND.key).size)
        assertEquals(first.revision,KnowledgeRepository.active(db,PrincipleKind.NIGHT_DEMAND,epochs,inst)!!.first.revision)
        val kept=db.experience().knowledgeHistory(PrincipleKind.NIGHT_DEMAND.key).first{it.revision==first.revision}
        assertEquals("anthropic",JSONObject(kept.provenance).getString("provider"))
        assertEquals("openai",db.experience().consultations(5).single().provider)
        provider="anthropic";status()
        AiConsultant.consult(db,"UNFAMILIAR",JSONObject(),inst,now+86_400_000L,ev,epochs=epochs)
        assertEquals("REJECTED",db.experience().consultations(5).first().validation)
        assertEquals(2,db.experience().knowledgeHistory(PrincipleKind.NIGHT_DEMAND.key).size)
    }

    @Test fun campaignCooldownRetryPreservesAttemptsAndNeverRepeatsUnknownDispatch(){
        val start=System.currentTimeMillis()-86_400_000L-3_600_000L
        val now=start+86_400_000L
        val id="12345678-1234-1234-1234-123456789abc"
        Store.set("server_url","https://solar.example.com");Store.set("device_token_origin","https://solar.example.com");Store.deviceToken="tok"
        AiRepository.optedIn=true // opt-in is scoped to the installation selected just above
        val inst=DeviceLinkRepository.installationScope()
        val campaign=IntensiveStatus("active","anthropic",id,start,start+25*86_400_000L,start+25*86_400_000L,
            2,"household_discovery",1,49,100_000_000,0,0,99_000_000,0,0,false,"claude-sonnet-5-5",null)
        fun status(){DeviceLinkRepository.state.value=LinkState(ai=AiStatus(true,99_000_000,0,99_000_000,null,campaign),aiStatusAtMono=DeviceLinkRepository.monoClock())}
        status()
        val base=AiConsultant.reviewOpportunity(campaign,inst,now)!!
        val ev=ValidationEvidence(days,9600.0,Policy())
        fun run(at:Long):String{status();return AiConsultant.consult(db,"CAMPAIGN_DAILY_REVIEW",JSONObject(),inst,at,ev,expectedCampaign=id)}
        AiConsultant.transport={body->
            calls++;assertEquals(1,body.getInt("reviewDay"))
            "rate_limited" to JSONObject().put("status","rate_limited").put("retrySafe",true)
        }
        assertEquals("rate_limited",run(now))
        val first=db.experience().consultation(base)!!
        assertEquals("DEFERRED",first.validation);assertNull(first.costMicroUsd)
        val retryAt=first.answeredAt!!+IntensiveRetry.DELAY_MS
        assertEquals("already-slot",run(retryAt-1));assertEquals(1,calls)
        AiConsultant.transport={calls++;null}
        assertEquals("unreachable",run(retryAt));assertEquals(2,calls)
        val second=db.experience().consultation(base+"|retry|1")!!
        assertEquals("UNAVAILABLE",second.validation)
        assertEquals(first,db.experience().consultation(base))
        assertEquals("already-slot",run(second.answeredAt!!+IntensiveRetry.DELAY_MS))
        assertEquals(2,calls)
    }
}
