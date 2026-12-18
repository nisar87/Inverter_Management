package pk.nisar.solarmaster

import android.graphics.Bitmap
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import pk.nisar.solarmaster.data.DayUsage
import pk.nisar.solarmaster.data.PhoneAi
import pk.nisar.solarmaster.data.Store
import pk.nisar.solarmaster.ui.*
import java.io.File
import java.time.LocalDate

/** The app with no server: numbers come from the phone's own data, and the AI card works with the owner's key. Screenshots go to product-review. */
class StandaloneUiTest {
    @get:Rule val compose = createComposeRule()
    private var priorDemo = false

    @Before fun setUp() {
        priorDemo = Demo.on; Demo.on = false
        Store.init(InstrumentationRegistry.getInstrumentation().targetContext)
        pk.nisar.solarmaster.data.DeviceLinkRepository.serverOff = true
        PhoneAi.key = ""
        Store.set("ai_knowledge", "")
    }
    @After fun tearDown() { pk.nisar.solarmaster.data.DeviceLinkRepository.serverOff = false; PhoneAi.key = ""; Store.set("ai_knowledge", ""); Demo.on = priorDemo }

    private fun render(content: @androidx.compose.runtime.Composable ColumnScope.() -> Unit) {
        compose.setContent {
            SolarTheme(true) {
                CompositionLocalProvider(LocalReduceMotion provides true) {
                    Surface(Modifier.fillMaxSize(), color = C.bg) { Screen("Standalone", "Phone only", content = content) }
                }
            }
        }
        compose.waitForIdle()
    }
    private fun shot(name: String) {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(ctx.getExternalFilesDir(null), "product-review").apply { mkdirs() }
        val image = compose.onRoot().captureToImage().asAndroidBitmap()
        File(dir, "$name.png").outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    }

    @Test fun unitsAreWorkedOutOnThePhone() {
        val t = LocalDate.now()
        // Shown from a given list: the phone's own saved days are not touched, so other tests see nothing new.
        val days = listOf(
            DayUsage(t.toString(), 4.0, 1.0, 0.0, 3.0, 2.0, 5.5, 1800.0, 2500.0),
            DayUsage(t.minusDays(1).toString(), 6.0, 1.0, 0.0, 3.0, 2.0, 8.25, 2000.0, 2600.0))
        render { UsageCardBody(days) }
        compose.onNodeWithText("Units used").assertExists()
        compose.onNodeWithText("Today").assertExists()
        compose.onNodeWithText("Yesterday").assertExists()
        compose.onNodeWithText("This month").assertExists()
        compose.onAllNodesWithText("5.5")[0].assertExists()
        compose.onAllNodesWithText("8.3")[0].assertExists()   // 8.25 shown with one decimal
        shot("standalone-units")
    }

    @Test fun keyIsSavedOnThePhoneAndHiddenAfterwards() {
        render { PhoneAiPanel() }
        compose.onNodeWithTag("ai_key_field").assertExists()
        compose.onNodeWithTag("ai_key_save").assertIsNotEnabled()
        compose.onNodeWithTag("ai_key_field").performTextInput("fake-test-key-" + "x".repeat(30))
        compose.onNodeWithTag("ai_key_save").assertIsEnabled().performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("ai_key_saved").assertExists()
        assertTrue(PhoneAi.hasKey)
        compose.onNodeWithTag("ai_budget").assertExists()
        compose.onNodeWithTag("ai_ask").assertIsNotEnabled()
        shot("standalone-ai-key-saved")
    }

    @Test fun aPhoneThatOnceJoinedTheServerWorksAloneNow() {
        val prior = Store.s("install_member", "")
        try {
            Store.set("install_member", "https://old-server.example")
            val repo = pk.nisar.solarmaster.data.DeviceLinkRepository
            assertFalse("no membership while the server is off", repo.member)
            assertFalse(repo.configured)
            assertTrue(repo.linkOrNull() == null)
            assertTrue("bills can be saved on this phone", pk.nisar.solarmaster.data.db.BillIdentityRepository.mayRecord())
            assertTrue("the inverter service may be used", repo.vendorAllowed())
        } finally { Store.set("install_member", prior) }
    }

    @Test fun askNeedsAKeyAndAQuestion() {
        render { PhoneAiPanel() }
        compose.onNodeWithTag("ai_ask").assertIsNotEnabled()
        compose.onNodeWithTag("ai_suggest").assertIsNotEnabled()
        assertFalse(PhoneAi.hasKey)
        shot("standalone-ai-no-key")
    }

    @Test fun whatItLearntIsListed() {
        Store.set("ai_knowledge", "2026-12-18: Load peaks in the evening when the pump runs.")
        render { PhoneAiPanel() }
        compose.onNodeWithText("2026-12-18: Load peaks in the evening when the pump runs.").assertExists()
        shot("standalone-ai-learnt")
    }
}
