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
import pk.nisar.solarmaster.data.Status
import pk.nisar.solarmaster.service.Engine
import pk.nisar.solarmaster.ui.*
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/** Actual Android Compose UI with synthetic evidence only; no provider keys, devices or commands. */
class HomeDashboardUiTest {
    @get:Rule val compose=createComposeRule()
    private var priorDemo=false
    private var priorStatus:Status?=null
    private val fresh=HomePower(HomeReadingQuality.LIVE,solarW=1850.0,inverterGridW=0.0,
        inverterLoadW=1240.0,batteryDcW=288.0,batteryV=24.0,reportedPct=78.0,inverterTemperatureC=42.0)
    private val meterClicks=AtomicInteger()
    private val forecastClicks=AtomicInteger()
    private val batteryClicks=AtomicInteger()

    @Before fun isolate(){priorDemo=Demo.on;priorStatus=Engine.status.value;Demo.on=true}
    @After fun restore(){Engine.status.value=priorStatus;Demo.on=priorDemo}

    private fun render(power:HomePower,dark:Boolean,compact:Boolean=false,includePlans:Boolean=false){
        compose.setContent{
            SolarTheme(dark){
                val density=LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(density.density,if(compact)1.3f else 1f),
                    LocalReduceMotion provides true){
                    Surface(Modifier.fillMaxSize(),color=C.bg){
                        Box(Modifier.fillMaxSize(),contentAlignment=Alignment.TopCenter){
                            Box(Modifier.width(if(compact)320.dp else 480.dp).fillMaxHeight()){
                                Screen("Solar Master","Synthetic Home review"){
                                    HomeEnergyCard(power){batteryClicks.incrementAndGet()}
                                    if(includePlans){
                                        HomeMeterPanel(listOf("Meter 1","Meter 2"),0,listOf(5840L,null)){meterClicks.incrementAndGet()}
                                        HomePlanningPanel(listOf(
                                            HomePlanningRow("Tomorrow · solar","8.4 kWh","Expected harvested energy",C.solar),
                                            HomePlanningRow("Tomorrow · grid","5.2 kWh","Historical scenario",C.grid),
                                            HomePlanningRow("Nighttime battery plan","Readiness uncertain","Review charge",C.batt)),
                                            {forecastClicks.incrementAndGet()},{batteryClicks.incrementAndGet()})
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
    }
    private fun screenshot(name:String,target:SemanticsNodeInteraction=compose.onRoot()){
        val ctx=InstrumentationRegistry.getInstrumentation().targetContext
        val dir=File(ctx.getExternalFilesDir(null),"product-review").apply{mkdirs()}
        val image=target.captureToImage().asAndroidBitmap()
        File(dir,"$name.png").outputStream().use{check(image.compress(Bitmap.CompressFormat.PNG,100,it))}
    }

    @Test fun populatedLightShowsEnergyAndNavigablePlanning(){
        render(fresh,false,includePlans=true)
        compose.onNodeWithText("Live inverter readings").assertIsDisplayed()
        compose.onNodeWithText("1850 W").assertIsDisplayed()
        compose.onNodeWithText("0 W").assertIsDisplayed()
        screenshot("home-energy-light")
        compose.onNodeWithText("Meter allowances").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("58.4 kWh left").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Check meter readings").performScrollTo().assertIsDisplayed()
        screenshot("home-meters-light",compose.onNodeWithTag("home-meter-panel").performScrollTo().assertIsDisplayed())
        compose.onNodeWithText("Meter allowances").performScrollTo().performClick()
        org.junit.Assert.assertEquals(1,meterClicks.get())
        compose.onNodeWithText("Explore forecast").performScrollTo().performClick()
        org.junit.Assert.assertEquals(1,forecastClicks.get())
        compose.onNodeWithText("Battery and nighttime plan").performScrollTo().performClick()
        org.junit.Assert.assertEquals(1,batteryClicks.get())
        screenshot("home-plan-light")
    }

    @Test fun compactDarkPartialReadingsAndLargeText(){
        render(fresh.copy(quality=HomeReadingQuality.PARTIAL,inverterGridW=null,batteryDcW=null),true,compact=true)
        compose.onNodeWithText("Some readings unavailable").assertIsDisplayed()
        compose.onNodeWithText("Inverter grid").performScrollTo().assertIsDisplayed()
        compose.onAllNodesWithText("No reading").assertCountEquals(2)
        compose.onNodeWithText("0 W").assertDoesNotExist()
        screenshot("home-partial-dark-compact")
        compose.onNodeWithText("Reading details").performScrollTo().performClick()
        compose.onNodeWithText("Reported battery level").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("78%").assertIsDisplayed()
        screenshot("home-details-dark-compact")
    }

    @Test fun staleAndOfflineHaveNoInventedPowerOrBreakerClaims(){
        render(HomePower(HomeReadingQuality.STALE),false)
        compose.onNodeWithText("Inverter readings are stale").assertIsDisplayed()
        compose.onAllNodesWithText("No reading").assertCountEquals(4)
        compose.onNodeWithText("0 W").assertDoesNotExist()
        compose.onNodeWithText("OFF").assertDoesNotExist()
        screenshot("home-stale-light")
    }

    @Test fun realDashboardDemoDoesNotExposeRealRecordsOrControls(){
        Demo.enter()
        compose.setContent{SolarTheme(true){
            CompositionLocalProvider(LocalReduceMotion provides true){
                Surface(Modifier.fillMaxSize(),color=C.bg){
                    DashboardScreen(0,{}, {}, {}, {}, {})
                }
            }
        }}
        compose.waitForIdle()
        compose.onNodeWithText("Demo mode").assertIsDisplayed()
        compose.onNodeWithText("Demo · example readings").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Meter allowances").assertDoesNotExist()
        compose.onNodeWithText("Keep ON").assertDoesNotExist()
        compose.onNodeWithText("Plan ahead").assertDoesNotExist()
        screenshot("home-demo-dark")
    }
}
