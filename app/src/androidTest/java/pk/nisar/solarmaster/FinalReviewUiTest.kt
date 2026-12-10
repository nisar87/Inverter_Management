package pk.nisar.solarmaster

import android.graphics.Bitmap
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.ui.*
import java.io.File

/**
 * FINAL-09: the new final-audit screens on a real device, in light and dark, at a small width with large fonts, with reduced motion,
 * and with the semantics TalkBack reads. Synthetic data only. Also checks that a large history import does not starve a periodic task.
 */
class FinalReviewUiTest {
    @get:Rule val compose = createComposeRule()
    private val t = System.currentTimeMillis()
    private val shared = SharedIntelligence(t, null, listOf(SharedForecastDay("2026-12-11", 6.1, 8.4, 11.0)), SharedForecastQuality(21, 14.0),
        SharedNight(29_000_000, 29_000_660, 2.0, 2.6, 3.2, 14), SharedReserve(54.0, listOf("NIGHT_DEMAND_HIGH"), 71.0, 9.0, "ANCHORED"), null,
        SharedPlan("SOLAR_BATTERY_THEN_GRID", "The battery can safely cover more of the night; it uses the least grid energy (cost not verified, not used).", emptyList()),
        SharedDecision("HOLD", "Simulation only: the grid stays as it is.", "Nothing.", listOf("SIMULATION"), t - 1000),
        listOf(SharedMaintenance("panels", "Solar panel cleanliness", "DUE", t)), SharedPump("CLEAR", listOf("Night demand above the learned high on night 29000000: 4.1 kWh")), emptyList())
    private fun steps(fresh: Boolean) = Readiness.evaluate(ReadinessInputs(false, false, false, inverterConfigured = fresh, inverterFresh = fresh, breakerConfigured = true,
        breakerFresh = false, locationConfirmed = fresh, inverterIdentity = fresh, unverifiedHistorySources = if (fresh) 2 else 0, equipmentBookHasInverter = false,
        meterBaselines = listOf(fresh, false), billsPerMeter = listOf(1, 0), reconciliationNeeded = listOf(false, false), batteryAnchored = fresh, qualifiedNights = 3,
        nightsNeeded = 7, maintenanceUnrecorded = 2, solarLearnedDays = 4, solarDaysNeeded = 15))

    private class Frame(val dark: Boolean, val compact: Boolean, val content: @Composable () -> Unit)
    private val frame = androidx.compose.runtime.mutableStateOf<Frame?>(null)
    private var started = false
    /** One composition per test (the rule allows one setContent); later frames swap the state. */
    private fun render(dark: Boolean, compact: Boolean, content: @Composable () -> Unit) {
        frame.value = Frame(dark, compact, content)
        if (!started) { started = true; compose.setContent {
            val f = frame.value ?: return@setContent
            SolarTheme(f.dark) {
                val density = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(density.density, if (f.compact) 1.3f else 1f), LocalReduceMotion provides true) {
                    Surface(Modifier.fillMaxSize(), color = C.bg) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                            Column(Modifier.width(if (f.compact) 320.dp else 480.dp).fillMaxHeight().verticalScroll(rememberScrollState()).padding(12.dp)) { f.content() }
                        }
                    }
                }
            }
        } }
        compose.waitForIdle()
    }
    private fun shot(name: String) {
        val dir = File(InstrumentationRegistry.getInstrumentation().targetContext.getExternalFilesDir(null), "product-review").apply { mkdirs() }
        val image = compose.onRoot().captureToImage().asAndroidBitmap()
        File(dir, "final-$name.png").outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    }

    @Test fun readinessShowsOneNextActionAndTheFullListInLightAndDark() {
        for ((dark, compact) in listOf(false to false, true to true)) {
            render(dark, compact) { ReadinessView(steps(false), {}, {}, {}, {}, startOpen = true) }
            compose.onNodeWithText("Next: Inverter readings").assertIsDisplayed()
            compose.onAllNodesWithText("Operating mode — Ready").assertCountEquals(1)
            assertTrue(compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.StateDescription)).fetchSemanticsNodes().isNotEmpty())
            shot("readiness-" + (if (dark) "dark" else "light") + if (compact) "-large-font" else "")
        }
        render(false, false) { ReadinessView(steps(true), {}, {}, {}, {}) }
        compose.onNodeWithText("Next: Equipment and history review").assertIsDisplayed()
        shot("readiness-partly-set-up")
    }

    @Test fun aViewerSeesTheControllersSharedIntelligence() {
        for (dark in listOf(false, true)) {
            render(dark, dark) { SharedIntelligencePanel(shared) }
            compose.onNodeWithText("From the controller phone", substring = true).assertExists()
            compose.onNodeWithText("Safe reserve tonight: 54 %", substring = true).assertExists()
            shot("shared-intelligence-" + if (dark) "dark-large-font" else "light")
        }
    }

    @Test fun aLargeHistoryImportDoesNotStarveAPeriodicTask() = runBlocking {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        pk.nisar.solarmaster.data.Store.init(ctx); pk.nisar.solarmaster.data.db.History.init(ctx)
        val start = java.time.LocalDateTime.of(2024, 1, 1, 0, 0)
        val samples = (0 until 60_000).map { TelemetrySample(start.plusMinutes(it.toLong()), 230.0, 50.0, 230.0, 50.0, 500.0, 450.0, 15.0, 25.0, 0.0, 2.0,
            null, 0.0, 0.0, 0.0, "", "L", "0") }
        var maxGap = 0L
        val ticker = launch(Dispatchers.Default) { var last = System.nanoTime(); while (isActive) { delay(100); val n = System.nanoTime(); maxGap = maxOf(maxGap, (n - last) / 1_000_000); last = n } }
        val began = System.nanoTime()
        val stored = withContext(Dispatchers.IO) { pk.nisar.solarmaster.data.db.History.storeSamples(samples, "import") }
        val tookMs = (System.nanoTime() - began) / 1_000_000
        ticker.cancelAndJoin()
        File(File(ctx.getExternalFilesDir(null), "product-review").apply { mkdirs() }, "profile-import.txt")
            .writeText("PROFILE_IMPORT rows=${samples.size} ms=$tookMs maxTickGapMs=$maxGap added=${stored.added} refused=${stored.refused}\n")
        assertTrue("a periodic task kept running during the import (max gap $maxGap ms)", maxGap < 1500)
    }
}
