package pk.nisar.solarmaster

import android.graphics.Bitmap
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.ui.*
import java.io.File
import java.time.LocalDate

/** Actual Compose rendering on Android, synthetic values only, no provider calls. */
class ProductPlanningUiTest {
    @get:Rule val compose=createComposeRule()
    private val day=LocalDate.of(2026,12,10)
    private val hours=(0 until 24).map { i ->
        val start=day.atStartOfDay().plusHours(i.toLong())
        val radiation=if(i in 10..13) 800.0 else 0.0
        SolarPlanningHour(start,start.plusHours(1),radiation,if(radiation>0) 2.5 else 0.0,
            if(radiation>0) 2.0 else 0.0,22.0,15.0,0.0)
    }
    private val plan=SolarDayPlan(hours,SolarPlanningWindow(day.atTime(10,0),day.atTime(12,0),800.0,5.0,4.0),10.0,8.0)
    private val profile=DailyDemandProfile(day.minusDays(2),14,98.0,DemandEnergyBand(9.0,12.0,15.0),
        List(24) { DemandEnergyBand(0.3,0.5,0.7) },5,0.8)
    private val demand=DemandDayForecast(day,profile)
    private val comparison=DailyDemandPlanning.compare(demand,plan)!!
    private var wasDemo=false

    @Before fun isolate() { wasDemo=Demo.on;Demo.on=true }
    @After fun restore() { Demo.on=wasDemo }

    private fun render(dark: Boolean,compact: Boolean=false,populated: Boolean=true,fresh: Boolean=true) {
        compose.setContent {
            SolarTheme(dark) {
                val density=LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(density.density,if(compact) 1.3f else 1f),
                    LocalReduceMotion provides true) {
                    Surface(Modifier.fillMaxSize(),color=C.bg) {
                        Box(Modifier.fillMaxSize(),contentAlignment=Alignment.TopCenter) {
                            Box(Modifier.width(if(compact) 320.dp else 480.dp).fillMaxHeight()) {
                                Screen("Forecast planning", "Synthetic device review") {
                                    SolarPlanningCard(if(populated) plan else null,fresh)
                                    DemandPlanningCard(if(populated) demand else null,
                                        if(populated && fresh) comparison else null)
                                }
                            }
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
    }

    private fun screenshot(name: String) {
        val ctx=InstrumentationRegistry.getInstrumentation().targetContext
        val dir=File(ctx.getExternalFilesDir(null),"product-review").apply { mkdirs() }
        val image=compose.onRoot().captureToImage().asAndroidBitmap()
        File(dir,"$name.png").outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG,100,it)) }
    }

    @Test fun populatedLightShowsForecastAndDemand() {
        render(false)
        compose.onNodeWithText("Tomorrow's solar window").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("10:00 – 12:00").assertIsDisplayed()
        screenshot("forecast-light")
        compose.onNodeWithText("Tomorrow's energy demand").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Direct solar scenario gap").performScrollTo().assertIsDisplayed()
        screenshot("demand-light")
        compose.onNodeWithText("Demand evidence").performScrollTo().performClick()
        compose.onNodeWithText("Retrospective validation").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("00:00 – 01:00").performScrollTo().assertIsDisplayed()
    }

    @Test fun compactDarkLargeTextKeepsControlsAccessible() {
        render(true,compact=true)
        compose.onNodeWithText("Tomorrow's solar window").performScrollTo().assertIsDisplayed()
        screenshot("forecast-dark-compact")
        compose.onNodeWithText("Hourly forecast details").performScrollTo().performClick()
        compose.onNodeWithText("Forecast radiation, not measured panel output").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Hide hourly forecast").performScrollTo().performClick()
        compose.onNodeWithText("Tomorrow's energy demand").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Demand evidence").performScrollTo().assertIsDisplayed()
        screenshot("demand-dark-compact")
        compose.onNodeWithText("Demand evidence").performScrollTo().performClick()
        compose.onNodeWithText("23:00 – 00:00").performScrollTo().assertIsDisplayed()
    }

    @Test fun staleWeatherDoesNotShowSolarComparison() {
        render(false,fresh=false)
        compose.onNodeWithText("Refresh the forecast before planning appliance use.").assertIsDisplayed()
        compose.onNodeWithText("10:00 – 12:00").assertDoesNotExist()
        compose.onNodeWithText("Direct solar scenario gap").assertDoesNotExist()
        compose.onNodeWithText("Tomorrow's energy demand").performScrollTo().assertIsDisplayed()
        screenshot("forecast-stale")
    }

    @Test fun missingDataShowsLearningInsteadOfInventedNumbers() {
        render(true,populated=false)
        compose.onNodeWithText("Hourly forecast incomplete or inconsistent. No productive window is estimated.").assertIsDisplayed()
        compose.onNodeWithText("Learning from at least seven sufficiently complete historical days. No demand estimate yet.")
            .performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Direct solar scenario gap").assertDoesNotExist()
        screenshot("forecast-learning-dark")
    }
}
