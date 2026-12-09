package pk.nisar.solarmaster.quality

import android.os.Debug
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Rule
import org.junit.Test
import pk.nisar.solarmaster.core.HomePower
import pk.nisar.solarmaster.core.HomeReadingQuality
import pk.nisar.solarmaster.ui.*
import java.io.File
import java.time.LocalDate

/**
 * Comparative debug/Compose-instrumented presentation workload. Copied unchanged
 * into disposable baseline and candidate worktrees; not part of normal regression
 * sources. No repositories, credentials, actual household records or provider calls.
 */
class QualityProfileFixtureTest {
    @get:Rule val compose = createComposeRule()
    private val app = "pk.nisar.solarmaster"
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val dir: File get() = File(instrumentation.targetContext.getExternalFilesDir(null), "quality-profile").apply { mkdirs() }
    private val sampleDay = LocalDate.of(2026, 12, 8)
    private val home = HomePower(HomeReadingQuality.DEMO, solarW = 1850.0, inverterGridW = 0.0,
        inverterLoadW = 1240.0, batteryDcW = 288.0, batteryV = 24.0, reportedPct = 78.0, inverterTemperatureC = 42.0)

    @Composable
    private fun Fixture() {
        var tab by remember { mutableIntStateOf(0) }
        val density = LocalDensity.current
        CompositionLocalProvider(LocalDensity provides Density(density.density, 1.3f), LocalReduceMotion provides true) {
            SolarTheme(true) {
                Surface(Modifier.fillMaxSize(), color = C.bg) {
                    Column(Modifier.fillMaxSize()) {
                        SegmentedTabs(listOf("Overview", "30 days", "60 days"), tab) { tab = it }
                        key(tab) {
                            Box(Modifier.weight(1f).fillMaxWidth()) {
                                Screen("Synthetic performance fixture") {
                                    when (tab) {
                                        0 -> {
                                            HomeEnergyCard(home)
                                            HomeMeterPanel(listOf("Meter 1", "Meter 2"), 0, listOf(5840L, null)) {}
                                            HomePlanningPanel(listOf(
                                                HomePlanningRow("Tomorrow solar", "8.4 kWh", "Expected harvest", C.solar),
                                                HomePlanningRow("Tomorrow grid", "5.2 kWh", "Historical scenario", C.grid)
                                            ), {}, {})
                                        }
                                        else -> {
                                            val days = if (tab == 1) 30 else 60
                                            // Same bounded, deliberately dense evidence workload at both SHAs.
                                            GCard(Modifier.fillMaxWidth()) {
                                                Text("Measured history fixture")
                                                for (i in 0 until days) {
                                                    RowItem("Day " + (i + 1), (10 + i % 9).toString() + ".2 kWh",
                                                        sampleDay.minusDays(i.toLong()).toString() + " · 98% observed coverage")
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
            .bufferedReader().use { it.readText() }

    private fun cycle() {
        compose.onNodeWithText("Reading details").performScrollTo().performClick()
        compose.onNodeWithText("Hide reading details").performScrollTo().performClick()
        for ((tab, count) in listOf("30 days" to 30, "60 days" to 60)) {
            compose.onNodeWithText(tab).performScrollTo().performClick()
            compose.onNodeWithText("Measured history fixture").assertIsDisplayed()
            repeat(3) {
                compose.onRoot().performTouchInput { swipeUp(durationMillis = 500) }
                compose.waitForIdle()
            }
            compose.onNodeWithText("Day " + count).performScrollTo().assertIsDisplayed()
            compose.onRoot().performTouchInput { swipeDown(durationMillis = 500) }
            compose.waitForIdle()
        }
        compose.onNodeWithText("Overview").performScrollTo().performClick()
        compose.onNodeWithText("Demo · example readings").assertIsDisplayed()
        compose.waitForIdle()
    }

    private fun metric(repetition: Int, state: String, work: () -> Unit): String {
        val beforeWall = SystemClock.elapsedRealtime()
        val beforeCpu = Process.getElapsedCpuTime()
        work()
        val wall = SystemClock.elapsedRealtime() - beforeWall
        val cpu = Process.getElapsedCpuTime() - beforeCpu
        val mem = Debug.MemoryInfo()
        Debug.getMemoryInfo(mem)
        check(wall > 0 && cpu >= 0 && mem.totalPss > 0)
        return listOf(repetition, state, wall, cpu, mem.totalPss, mem.totalPrivateDirty).joinToString("\t")
    }

    @Test fun profileSyntheticScreens() {
        compose.setContent { Fixture() }
        compose.waitForIdle()
        cycle() // warm-up, not a recorded sample
        val metrics = mutableListOf("repetition\tstate\twall_ms\tprocess_cpu_ms\tpss_kib\tprivate_dirty_kib")
        repeat(3) { i ->
            val n = i + 1
            compose.waitForIdle()
            metrics.add(metric(n, "idle") { Thread.sleep(3000) })
            File(dir, "idle-" + n + "-meminfo.txt").writeText(shell("dumpsys meminfo " + app))
            shell("dumpsys gfxinfo " + app + " reset")
            metrics.add(metric(n, "active") { cycle() })
            File(dir, "active-" + n + "-framestats.txt").writeText(shell("dumpsys gfxinfo " + app + " framestats"))
            File(dir, "active-" + n + "-meminfo.txt").writeText(shell("dumpsys meminfo " + app))
        }
        File(dir, "metrics.tsv").writeText(metrics.joinToString("\n") + "\n")
    }
}
