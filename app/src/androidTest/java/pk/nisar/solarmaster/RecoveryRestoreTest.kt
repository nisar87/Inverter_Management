package pk.nisar.solarmaster

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import pk.nisar.solarmaster.data.RecoveryRepository
import pk.nisar.solarmaster.data.Store
import pk.nisar.solarmaster.data.db.*
import java.io.File

/** FINAL-03 on real Room databases: full round trip, repeat, conflicts, wrong passphrase, mismatch and interruption. */
class RecoveryRestoreTest {
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var source: HistoryDatabase
    private lateinit var target: HistoryDatabase
    private val pass = "owner recovery phrase".toCharArray()
    private val file get() = File(ctx.cacheDir, "recovery-test.txt")
    private fun row(m: Long, pv: Double) = TelemetryRow("live-inverter", m, "live", null, null, null, null, 500.0, null, null, null, null, null, null, pv, "", "L", "0")

    @Before fun setUp() {
        Store.init(ctx); pk.nisar.solarmaster.data.DeviceLinkRepository.stopLoop()
        Store.set("install_member", ""); Store.set("server_url", "")
        Store.quiet("equipment_local_inverter", "e".repeat(32)); Store.quiet("recovery_restore_journal", "")
        source = Room.inMemoryDatabaseBuilder(ctx, HistoryDatabase::class.java).allowMainThreadQueries().build()
        target = Room.inMemoryDatabaseBuilder(ctx, HistoryDatabase::class.java).allowMainThreadQueries().build()
        source.sources().add(HistorySourceRow("live-inverter", "inverter", "live", 1, "local-digest", 1, "VERIFIED", "live"))
        source.telemetry().insert((0 until 2000L).map { row(29_000_000 + it, it.toDouble()) })
        repeat(3) { source.decisions().add(DecisionRow(0, 1_765_000_000_000 + it, "AUTO", "HOLD", "SIMULATION", false, "SIMULATION", "inputs $it")) }
        Store.quiet("plan_outcomes_i-0ldphone01", "[{\"from\":1}]"); Store.quiet("plan_outcomes_standalone", "")
        source.experience().insertEpisode(episode(200L, "OBSERVED"))
        RecoveryRepository.database = { source }
        file.bufferedWriter().use { RecoveryRepository.create(it, pass) }
        RecoveryRepository.database = { target }
    }
    @After fun tearDown() { source.close(); target.close(); file.delete(); RecoveryRepository.database = { History.meterDatabase() }; Store.quiet("equipment_local_inverter", "") }

    @Test fun roundTripRestoresEverythingOnceAndARepeatAddsNothing() {
        val review = RecoveryRepository.review(file, pass)
        assertTrue(review.summary(), review.ok)
        assertEquals(2000L, review.tableRows["telemetry"]); assertEquals(3L, review.tableRows["decision"])
        val first = RecoveryRepository.apply(file, pass, review)
        assertEquals(2000L, first.added["telemetry"]); assertEquals(3L, first.added["decision"])
        assertEquals(2000, target.telemetry().rangeFor(listOf("live-inverter"), 0, Long.MAX_VALUE).size)
        assertNull("a local credential digest never leaves the phone", target.sources().all().single().credentialRef)
        val again = RecoveryRepository.apply(file, pass, RecoveryRepository.review(file, pass))
        assertNull(again.added["telemetry"]); assertEquals(2000L, again.present["telemetry"]); assertEquals(3L, again.present["decision"])
        assertTrue(again.summary().contains("already here"))
        assertFalse(RecoveryRepository.interrupted())
    }

    @Test fun portableKnowledgeFromAnOldPhoneScopeBelongsToThisInstallationAfterRestore() {
        Store.quiet("plan_outcomes_i-0ldphone01", ""); Store.quiet("plan_outcomes_standalone", "")
        RecoveryRepository.apply(file, pass, RecoveryRepository.review(file, pass))
        assertEquals("[{\"from\":1}]", Store.s(pk.nisar.solarmaster.data.PortableKnowledge.key("plan_outcomes_"), ""))
        assertTrue("no authority-bound pending record is restored", Store.s("plan_pending_standalone", "").isEmpty())
    }

    private fun episode(updated: Long, status: String) = ExperienceEpisode(episodeKey = "standalone|NIGHT_PLAN|7", installation = "standalone", kind = "NIGHT_PLAN",
        startedAt = 1L, endedAt = 2L, equipment = "{}", engineVersion = "e", policyVersion = "p", situation = "{}", features = "{}", strategies = "[]", chosen = "GRID_ON",
        confidence = "LOW", consultationKey = null, knowledgeUsed = "{}", decisionStatus = "SIMULATED", authority = "standalone", outcome = if (status == "PENDING") null else "{}",
        outcomeStatus = status, objectiveMet = null, permanent = true, createdAt = 1L, updatedAt = updated)

    @Test fun anEpisodeThatGainedItsOutcomeReplacesTheOlderCopyByKeyAndIsNeverDuplicated() {
        target.experience().insertEpisode(episode(100L, "PENDING"))
        RecoveryRepository.apply(file, pass, RecoveryRepository.review(file, pass))
        assertEquals(1L, target.experience().count())
        assertEquals("OBSERVED", target.experience().episode("standalone|NIGHT_PLAN|7")!!.outcomeStatus)
        val again = RecoveryRepository.apply(file, pass, RecoveryRepository.review(file, pass))
        assertNull(again.added["experience_episode"]); assertEquals(1L, target.experience().count())
    }

    @Test fun existingRowsAreKeptNotReplaced() {
        target.sources().add(HistorySourceRow("live-inverter", "inverter", "live", 1, null, 1, "VERIFIED", "live"))
        target.telemetry().insert(listOf(row(29_000_000, 777.0)))
        val r = RecoveryRepository.apply(file, pass, RecoveryRepository.review(file, pass))
        assertEquals(1999L, r.added["telemetry"]); assertEquals(1L, r.present["telemetry"])
        assertEquals(777.0, target.telemetry().rangeFor(listOf("live-inverter"), 29_000_000, 29_000_001).single().pvW!!, 0.0)
    }

    @Test fun aWrongPassphraseOrDamageChangesNothing() {
        val bad = RecoveryRepository.review(file, "not the passphrase".toCharArray())
        assertFalse(bad.ok); assertTrue(bad.summary().contains("Nothing was changed"))
        val lines = file.readLines().toMutableList(); lines[2] = lines[2].reversed(); file.writeText(lines.joinToString("\n"))
        assertFalse(RecoveryRepository.review(file, pass).ok)
        assertTrue(target.telemetry().rangeFor(listOf("live-inverter"), 0, Long.MAX_VALUE).isEmpty())
    }

    @Test fun anotherInverterKeepsReadingsButNotTrust() {
        Store.quiet("equipment_local_inverter", "f".repeat(32))
        val review = RecoveryRepository.review(file, pass)
        assertTrue(review.ok && review.inverterMismatch)
        RecoveryRepository.apply(file, pass, review)
        assertEquals("UNVERIFIED", target.sources().all().single().continuity)
    }

    @Test fun anInterruptedRestoreChangesNoHistoryAndCanBeRepeated() {
        val review = RecoveryRepository.review(file, pass)
        val cut = File(ctx.cacheDir, "cut.txt"); cut.writeText(file.readLines().dropLast(1).joinToString("\n"))
        assertTrue(runCatching { RecoveryRepository.apply(cut, pass, review) }.isFailure)
        assertTrue(RecoveryRepository.interrupted())
        assertTrue(target.telemetry().rangeFor(listOf("live-inverter"), 0, Long.MAX_VALUE).isEmpty())
        val done = RecoveryRepository.apply(file, pass, review)
        assertEquals(2000L, done.added["telemetry"]); assertFalse(RecoveryRepository.interrupted()); cut.delete()
    }

    private fun knowledge(status: String, updated: Long) = KnowledgeItem(knowledgeKey = "night-plan-hypothesis", revision = 1, scope = "INSTALLATION",
        installation = "standalone", equipmentEpoch = "b".repeat(32), topic = "night-plan", statement = "Plan 20 % more night demand.",
        parameters = "{\"demandMarginFactor\":1.2,\"extraReservePct\":0}", applicability = "{}", status = status, origin = "AI",
        provenance = "{}", support = 3, contradict = if (status == "CONTRADICTED") 2 else 0, current = status != "CONTRADICTED", createdAt = 100, updatedAt = updated)

    /** LAI acceptance: an old backup never brings back a command, an approval or lease, or knowledge this phone has since contradicted. */
    @Test fun anOldBackupDoesNotResurrectCommandsAuthorityOrContradictedKnowledge() {
        source.operations().reserve(InverterOperation(generation = "g1", time = 1, source = "AUTO", setting = "grid", oldValue = "on", requested = "off",
            dataAge = 0, state = "PREPARED", note = "pending in the old phone"))
        source.experience().insertKnowledge(knowledge("ESTABLISHED", 500))
        Store.quiet("control_lease_old", "lease"); Store.quiet("sp_actuation_approval", "yes"); Store.quiet("sp_profile", "kept")
        RecoveryRepository.database = { source }
        file.bufferedWriter().use { RecoveryRepository.create(it, pass) }
        Store.quiet("control_lease_old", ""); Store.quiet("sp_actuation_approval", ""); Store.quiet("sp_profile", "")
        target.experience().insertKnowledge(knowledge("CONTRADICTED", 900))      // this phone learned since the backup that it was wrong
        RecoveryRepository.database = { target }
        val review = RecoveryRepository.review(file, pass)
        assertTrue(review.summary(), review.ok)
        RecoveryRepository.apply(file, pass, review)
        assertTrue("no command comes back", target.operations().prepared().isEmpty() && target.operations().byId(1) == null)
        assertEquals("no lease comes back", "", Store.s("control_lease_old", ""))
        assertEquals("no approval comes back", "", Store.s("sp_actuation_approval", ""))
        assertEquals("ordinary evidence does", "kept", Store.s("sp_profile", ""))
        val k = target.experience().knowledgeHistory("night-plan-hypothesis").single()
        assertEquals("the newer contradiction stands; the older established copy is not resurrected", "CONTRADICTED", k.status)
        assertNull(target.experience().currentKnowledge("night-plan-hypothesis"))
    }

    @Test fun recoveryPreviewReportsConflictingKnowledgeAndChangesNothing(){
        source.experience().insertKnowledge(knowledge("ESTABLISHED",500))
        RecoveryRepository.database={source}
        file.bufferedWriter().use{RecoveryRepository.create(it,pass)}
        RecoveryRepository.database={target}
        val different=knowledge("OBSERVED",100).copy(parameters="{\"demandMarginFactor\":1.4,\"extraReservePct\":0}")
        target.experience().insertKnowledge(different)
        val review=RecoveryRepository.review(file,pass)
        assertFalse(review.ok)
        assertEquals(mapOf("knowledge_item" to 1L),review.knowledgeConflicts)
        assertTrue(review.summary().contains("knowledge revisions"))
        assertTrue(review.summary().contains("Nothing was changed"))
        assertTrue(runCatching{RecoveryRepository.apply(file,pass,review)}.isFailure)
        assertFalse(RecoveryRepository.interrupted())
        assertEquals(different.parameters,target.experience().knowledgeHistory(different.knowledgeKey).single().parameters)
        assertTrue(target.telemetry().rangeFor(listOf("live-inverter"),0,Long.MAX_VALUE).isEmpty())
    }

    @Test fun aKnowledgeConflictIntroducedAfterPreviewRollsBackTheEntireRestore(){
        source.experience().insertKnowledge(knowledge("ESTABLISHED",500))
        RecoveryRepository.database={source}
        file.bufferedWriter().use{RecoveryRepository.create(it,pass)}
        RecoveryRepository.database={target}
        val review=RecoveryRepository.review(file,pass)
        assertTrue(review.summary(),review.ok)
        val different=knowledge("OBSERVED",100).copy(installation="another-installation")
        target.experience().insertKnowledge(different)
        assertTrue(runCatching{RecoveryRepository.apply(file,pass,review)}.exceptionOrNull() is RecoveryRepository.KnowledgeIdentityConflict)
        assertTrue(RecoveryRepository.interrupted())
        assertEquals("another-installation",target.experience().knowledgeHistory(different.knowledgeKey).single().installation)
        assertTrue(target.telemetry().rangeFor(listOf("live-inverter"),0,Long.MAX_VALUE).isEmpty())
        assertEquals(0L,target.experience().count())
        assertFalse(RecoveryRepository.review(file,pass).ok)
    }
}
