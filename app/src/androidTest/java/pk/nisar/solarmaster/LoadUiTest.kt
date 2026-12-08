package pk.nisar.solarmaster

import android.graphics.Bitmap
import androidx.compose.material3.Surface
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Rule
import org.junit.Test
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.*
import pk.nisar.solarmaster.data.db.PumpEpisode
import pk.nisar.solarmaster.ui.LoadsScreen
import pk.nisar.solarmaster.ui.SolarTheme
import java.io.File

class LoadUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun lightThemeShowsMissingReadings() = review(false,false)
    @Test fun darkThemeShowsSampledDemandAndEpisode() = review(true,true)

    private fun review(dark: Boolean, populated: Boolean) {
        val now = System.currentTimeMillis()
        val source = "fixture-installation"   // fixed, so neither Keystore state nor the emulator clock can change the outcome
        try {
            // Passed in directly: the running app's own refresh can overwrite the shared repository state mid-test.
            val snap = if (!populated) LoadSnapshot() else LoadSnapshot(
                grid=GridPowerPoint(now,1750.0,230.0,8.0,0.95,true,0,true),source=source,
                episodes=listOf(PumpEpisode(source,now-360_000,now-60_000,"fixture",900.0,75.0,6)))
            compose.setContent { SolarTheme(dark) { Surface { LoadsScreen({ now + 1_000 }, source, snap) } } }
            val label = if (populated) "Whole-house demand  1750 W" else "Whole-house demand unavailable"
            compose.waitForIdle()
            val ctx = InstrumentationRegistry.getInstrumentation().targetContext
            val dir = File(ctx.getExternalFilesDir(null),"review").apply { mkdirs() }
            try {
                compose.onNodeWithText(label).performScrollTo().assertIsDisplayed()
            } catch (e: Throwable) {
                // Preserve the semantics tree so CI evidence explains an absent or clipped node.
                File(dir,"loads-${if (dark) "dark" else "light"}-tree.txt").writeText(
                    compose.onRoot(useUnmergedTree=true).printToString(maxDepth=40))
                throw AssertionError("demo=${pk.nisar.solarmaster.ui.Demo.on}; " + compose.onRoot(useUnmergedTree=true).printToString(maxDepth=12).take(1500), e)
            }
            if (populated) compose.onNodeWithText("Recent pump-like demand").assertExists()
            val image = compose.onRoot().captureToImage().asAndroidBitmap()
            File(dir,if (dark) "loads-dark.png" else "loads-light.png").outputStream().use {
                check(image.compress(Bitmap.CompressFormat.PNG,100,it))
            }
        } finally { }
    }
}
