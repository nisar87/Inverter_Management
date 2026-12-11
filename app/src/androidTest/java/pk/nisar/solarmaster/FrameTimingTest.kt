package pk.nisar.solarmaster

import android.os.Handler
import android.os.HandlerThread
import android.view.FrameMetrics
import android.view.Window
import androidx.activity.ComponentActivity
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import pk.nisar.solarmaster.ui.*
import java.io.File
import java.util.Collections

/**
 * Item 2: frame timing of real production screens while they scroll, measured in-process with FrameMetrics (every frame the window
 * draws). Demo data only. Results go to product-review/profile-frames.txt and the job log.
 */
class FrameTimingTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val totals = Collections.synchronizedList(ArrayList<Long>())
    /** LAI-FINAL-07: the app's own work on the UI thread (input, animation and composition, layout, recording the drawing) ... */
    private val uiThread = Collections.synchronizedList(ArrayList<Long>())
    /** ... separated from the render thread's work (sync, issuing draw commands, swapping buffers), which on an emulator without a
     *  GPU is software rendering, not app code. */
    private val renderThread = Collections.synchronizedList(ArrayList<Long>())
    private lateinit var thread: HandlerThread
    private val listener = Window.OnFrameMetricsAvailableListener { _, m, _ ->
        totals += m.getMetric(FrameMetrics.TOTAL_DURATION)
        uiThread += m.getMetric(FrameMetrics.INPUT_HANDLING_DURATION) + m.getMetric(FrameMetrics.ANIMATION_DURATION) +
            m.getMetric(FrameMetrics.LAYOUT_MEASURE_DURATION) + m.getMetric(FrameMetrics.DRAW_DURATION)
        renderThread += m.getMetric(FrameMetrics.SYNC_DURATION) + m.getMetric(FrameMetrics.COMMAND_ISSUE_DURATION) + m.getMetric(FrameMetrics.SWAP_BUFFERS_DURATION)
    }
    private var priorDemo = false

    @Before fun start() { priorDemo = Demo.on; Demo.on = true; thread = HandlerThread("frames").apply { start() } }
    @After fun stop() { Demo.on = priorDemo; thread.quitSafely() }

    private fun measure(name: String, content: @androidx.compose.runtime.Composable () -> Unit): String {
        compose.setContent { SolarTheme(false) { Surface(Modifier.fillMaxSize(), color = C.bg) { content() } } }
        compose.waitForIdle()
        compose.runOnUiThread { compose.activity.window.addOnFrameMetricsAvailableListener(listener, Handler(thread.looper)) }
        repeat(8) {
            compose.onRoot().performTouchInput { swipeUp(durationMillis = 300) }; compose.waitForIdle()
            compose.onRoot().performTouchInput { swipeDown(durationMillis = 300) }; compose.waitForIdle()
        }
        Thread.sleep(500)
        compose.runOnUiThread { compose.activity.window.removeOnFrameMetricsAvailableListener(listener) }
        val ms = synchronized(totals) { totals.map { it / 1_000_000.0 }.sorted() }
        val ui = synchronized(uiThread) { uiThread.map { it / 1_000_000.0 }.sorted() }
        val rt = synchronized(renderThread) { renderThread.map { it / 1_000_000.0 }.sorted() }
        fun p(v: List<Double>, q: Double) = if (v.isEmpty()) Double.NaN else v[((v.size - 1) * q).toInt()]
        fun p(q: Double) = p(ms, q)
        val line = "PROFILE_FRAMES_INPROC screen=$name frames=${ms.size} p50=${"%.1f".format(p(0.5))}ms p90=${"%.1f".format(p(0.9))}ms " +
            "p99=${"%.1f".format(p(0.99))}ms over16ms=${ms.count { it > 16.7 }} over32ms=${ms.count { it > 33.4 }} " +
            "uiThreadP50=${"%.1f".format(p(ui, 0.5))}ms uiThreadP90=${"%.1f".format(p(ui, 0.9))}ms renderThreadP50=${"%.1f".format(p(rt, 0.5))}ms renderThreadP90=${"%.1f".format(p(rt, 0.9))}ms"
        val dir = File(InstrumentationRegistry.getInstrumentation().targetContext.getExternalFilesDir(null), "product-review").apply { mkdirs() }
        File(dir, "profile-frames.txt").appendText(line + "\n")
        return line
    }

    // Recorded for every screen; asserted only where the demo content is long enough to scroll (a screen that fits draws nothing new).
    @Test fun home() { measure("home") { DashboardScreen(0, onSettings = {}, onMeters = {}) } }
    @Test fun energyMeters() { val line = measure("energy-meters") { EnergyArea(0, onGear = {}, startTab = 0) }; assertTrue(line, totals.size > 5) }
    @Test fun data() { val line = measure("data") { DataScreen(onBack = {}) }; assertTrue(line, totals.size > 5) }
    @Test fun settings() { measure("settings") { SettingsScreen(0, onBack = {}) } }  // the settings list now fits one screen, so no scrolling frames are expected
    @Test fun maintenance() { measure("maintenance") { MaintenanceScreen() } }
    @Test fun learning() { measure("learning") { LearningScreen() } }
}
