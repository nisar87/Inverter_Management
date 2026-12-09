package pk.nisar.solarmaster.quality

import android.graphics.Bitmap
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import pk.nisar.solarmaster.core.HomePower
import pk.nisar.solarmaster.core.HomeReadingQuality
import pk.nisar.solarmaster.ui.*
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/** Synthetic presentation fixtures. No repositories, providers or equipment commands. */
class AdaptiveQualityUiTest {
    @get:Rule val compose = createComposeRule()

    private fun render(width: Dp, scale: Float, dark: Boolean, content: @Composable ColumnScope.() -> Unit) {
        compose.setContent {
            SolarTheme(dark) {
                val density = LocalDensity.current
                CompositionLocalProvider(
                    LocalDensity provides Density(density.density, scale),
                    LocalReduceMotion provides true
                ) {
                    Surface(Modifier.fillMaxSize(), color = C.bg) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                            Box(Modifier.width(width).fillMaxHeight()) {
                                Screen("Quality review", "Synthetic fixture", content = content)
                            }
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
    }

    private fun capture(name: String, target: SemanticsNodeInteraction = compose.onRoot()) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(context.getExternalFilesDir(null), "product-review").apply { mkdirs() }
        val bitmap = target.captureToImage().asAndroidBitmap()
        File(dir, "$name.png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    }

    @Test fun compactTwoTimesTextStacksEvidenceAndKeepsRowAction() {
        val clicks = AtomicInteger()
        render(320.dp, 2f, true) {
            GCard(Modifier.fillMaxWidth()) {
                RowItem("Charge / discharge MAE", "12.3 / 14.8 Ah", "Verified measured current paths")
                Box(Modifier.fillMaxWidth().testTag("adaptive-bill-evidence")) {
                    RowItem("Review confirmed bill", "PKR 12,345.67", "Actual billed amount") { clicks.incrementAndGet() }
                }
            }
        }
        val label = compose.onNodeWithText("Charge / discharge MAE", useUnmergedTree = true).assertIsDisplayed()
        val value = compose.onNodeWithText("12.3 / 14.8 Ah", useUnmergedTree = true).assertIsDisplayed()
        val help = compose.onNodeWithText("Verified measured current paths", useUnmergedTree = true).assertIsDisplayed()
        assertTrue(value.fetchSemanticsNode().boundsInRoot.top >= label.fetchSemanticsNode().boundsInRoot.bottom - 1f)
        assertTrue(help.fetchSemanticsNode().boundsInRoot.top >= value.fetchSemanticsNode().boundsInRoot.bottom - 1f)
        // Preserve a real capture even if the strict text-layout check fails.
        capture("adaptive-evidence-dark-320-2x")
        for ((name, node) in listOf("label" to label, "value" to value, "qualifier" to help)) {
            val layouts = mutableListOf<TextLayoutResult>()
            node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { action -> action(layouts) }
            assertTrue("Missing actual evidence text layout: " + name, layouts.isNotEmpty())
            assertTrue("Evidence text overflow at 2x: " + name + " " + layouts.joinToString {
                "size=" + it.size + " constraints=" + it.layoutInput.constraints +
                    " lines=" + it.lineCount + " widthOverflow=" + it.didOverflowWidth +
                    " heightOverflow=" + it.didOverflowHeight
            }, layouts.all { !it.hasVisualOverflow })
        }
        compose.onNodeWithText("Review confirmed bill").performScrollTo().assertHasClickAction().performClick()
        compose.runOnIdle { assertEquals(1, clicks.get()) }
        compose.onNodeWithText("PKR 12,345.67", useUnmergedTree = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Actual billed amount", useUnmergedTree = true).performScrollTo().assertIsDisplayed()
        capture("adaptive-bill-row-dark-320-2x", compose.onNodeWithTag("adaptive-bill-evidence").performScrollTo().assertIsDisplayed())
    }

    @Test fun wideNormalTextRetainsSideBySideValues() {
        render(480.dp, 1f, false) {
            GCard(Modifier.fillMaxWidth()) {
                RowItem("Solar harvested", "18.5 kWh", "Complete measured date")
                RowItem("Actual bill", "PKR 0.00", "Confirmed amount")
            }
        }
        val label = compose.onNodeWithText("Solar harvested").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val value = compose.onNodeWithText("18.5 kWh").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue(value.left >= label.right - 1f)
        assertTrue(value.top < label.bottom && label.top < value.bottom)
        compose.onNodeWithText("PKR 0.00").assertIsDisplayed()
        capture("adaptive-evidence-light-wide")
    }

    @Test fun nightPartialHomeAtTwoTimesTextDistinguishesZeroAndUnknown() {
        val clicks = AtomicInteger()
        val power = HomePower(HomeReadingQuality.PARTIAL, solarW = 0.0, inverterGridW = null,
            inverterLoadW = 1240.0, batteryDcW = -288.0, batteryV = 24.0, reportedPct = 78.0)
        render(320.dp, 2f, true) {
            HomeEnergyCard(power) { clicks.incrementAndGet() }
        }
        compose.onNodeWithText("Some readings unavailable").assertIsDisplayed()
        compose.onNodeWithText("0 W").performScrollTo().assertIsDisplayed()
        compose.onAllNodesWithText("No reading").assertCountEquals(1)
        capture("adaptive-night-home-dark-320-2x")
        compose.onNodeWithText("Battery discharging").performScrollTo().assertHasClickAction().performClick()
        compose.runOnIdle { assertEquals(1, clicks.get()) }
        compose.onNodeWithText("1240 W").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Reading details").performScrollTo().performClick()
        compose.onNodeWithText("Reported battery level").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("78%").performScrollTo().assertIsDisplayed()
        capture("adaptive-night-home-details-dark-320-2x")
    }

    @Test fun enlargedScrollableTabsExposeTheirSelectedState() {
        render(360.dp, 1.5f, false) {
            var current by remember { mutableIntStateOf(0) }
            SegmentedTabs(listOf("Overview", "Forecast", "History"), current, edge = 0.dp) { current = it }
        }
        compose.onNodeWithText("Overview").assertIsSelected()
        compose.onNodeWithText("Forecast").performScrollTo().assertIsNotSelected().performClick()
        compose.onNodeWithText("Forecast").assertIsSelected()
        compose.onNodeWithText("Overview").assertIsNotSelected()
        // Capture before assertions so failure artifacts show the actual layout.
        capture("adaptive-selected-tabs-light-360-1_5x")
        // Semantics alone can pass for a visibly clipped label. Assert the actual
        // laid-out text fits every tab, even if horizontal scrolling is needed.
        for (label in listOf("Overview", "Forecast", "History")) {
            val textNode = compose.onNodeWithText(label, useUnmergedTree = true)
            textNode.performScrollTo().assertIsDisplayed()
            val layouts = mutableListOf<TextLayoutResult>()
            textNode.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { action -> action(layouts) }
            assertTrue("No text layout for " + label, layouts.isNotEmpty())
            assertTrue("Clipped text: " + label + " layouts=" + layouts.joinToString {
                "size=" + it.size + " constraints=" + it.layoutInput.constraints +
                    " widthOverflow=" + it.didOverflowWidth + " heightOverflow=" + it.didOverflowHeight
            }, layouts.all { !it.hasVisualOverflow })
        }
        compose.onNodeWithText("Forecast").performScrollTo()
        capture("adaptive-selected-tabs-light-360-1_5x")
    }
}
