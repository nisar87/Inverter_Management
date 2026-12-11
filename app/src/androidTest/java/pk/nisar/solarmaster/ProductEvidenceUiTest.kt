package pk.nisar.solarmaster

import android.graphics.Bitmap
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.ui.*
import java.io.File
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicInteger

/** Synthetic Android rendering of the new evidence pages; no network or equipment. */
class ProductEvidenceUiTest {
    @get:Rule val compose=createComposeRule()
    private var priorDemo=false
    private val today=LocalDate.of(2026,12,9)
    private val refreshes=AtomicInteger()
    @Before fun isolate(){priorDemo=Demo.on;Demo.on=true}
    @After fun restore(){Demo.on=priorDemo}
    private fun contrast(a:Color,b:Color):Float{
        val x=a.luminance();val y=b.luminance()
        return (maxOf(x,y)+0.05f)/(minOf(x,y)+0.05f)
    }
    private fun render(dark:Boolean,compact:Boolean=false,content:@Composable ColumnScope.()->Unit){
        compose.setContent{
            SolarTheme(dark){
                val scheme=MaterialTheme.colorScheme
                val surfaces=listOf(C.bg,C.card,C.card2)
                SideEffect{
                    // In both themes ensure Material text actions and filled button
                    // labels meet the project's 4.5:1 normal-text contrast target.
                    surfaces.forEach{assertTrue("Action text contrast",contrast(scheme.primary,it)>=4.5f)}
                    assertTrue("Filled button label contrast",contrast(scheme.primary,scheme.onPrimary)>=4.5f)
                    assertTrue("Manual mode label contrast",contrast(C.accent,C.onAccent)>=4.5f)
                }
                val density=LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(density.density,if(compact)1.3f else 1f),
                    LocalReduceMotion provides true){
                    Surface(Modifier.fillMaxSize(),color=C.bg){
                        Box(Modifier.fillMaxSize(),contentAlignment=Alignment.TopCenter){
                            Box(Modifier.width(if(compact)320.dp else 480.dp).fillMaxHeight()){
                                Screen("Installation evidence","Synthetic device review",content=content)
                            }
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
    }
    private fun screenshot(name:String){
        val ctx=InstrumentationRegistry.getInstrumentation().targetContext
        val dir=File(ctx.getExternalFilesDir(null),"product-review").apply{mkdirs()}
        val image=compose.onRoot().captureToImage().asAndroidBitmap()
        File(dir,"$name.png").outputStream().use{check(image.compress(Bitmap.CompressFormat.PNG,100,it))}
    }
    private fun measured(partial:Boolean=false):InstallationReview{
        val days=(1L..30L).map{i->
            val date=today.minusDays(i)
            fun e(kwh:Double)=EnergyObservation(kwh,if(partial && i==1L)720 else 1440,1440,if(partial && i==1L)720 else 0)
            PerformanceDay(date,e(if(i in 7L..8L)6.0 else 10.0),e(if(i<=2)12.0 else 8.0),e(2.0),e(1.0),null,null,null)
        }
        val wx=(7L..30L).map{i->WeatherDay(today.minusDays(i),18.0,15.0,25.0,0.0,10.0,8.0,null,null,0)}
        return InstallationReviewAnalysis.review(days,wx,today,4.0,3200.0,24.0,today.minusDays(30))!!
    }
    @Test fun repeatedPatternsAndEvidenceInLightTheme(){
        render(false){InstallationReviewCard(measured()){refreshes.incrementAndGet()}}
        compose.onNodeWithText("Repeated higher inverter demand").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Repeated lower weather-matched solar yield").performScrollTo().assertIsDisplayed()
        screenshot("review-signals-light")
        compose.onNodeWithText("Review evidence").performScrollTo().performClick()
        compose.onNodeWithText("Battery DC charge").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Complete-week demand change").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Refresh review").performScrollTo().performClick()
        assertEquals(1,refreshes.get())
    }
    @Test fun compactDarkIncompleteMonthAndWeekSelection(){
        render(true,compact=true){InstallationReviewCard(measured(partial=true))}
        compose.onNodeWithText("30 days").performScrollTo().performClick()
        compose.onAllNodesWithText("29/30 complete days",substring=true).onFirst().performScrollTo().assertIsDisplayed()
        screenshot("review-month-dark-compact")
        compose.onNodeWithText("7 days").performScrollTo().performClick()
        compose.onAllNodesWithText("observed subtotal",substring=true).onFirst().performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Review evidence").performScrollTo().performClick()
        compose.onNodeWithText("Complete-week demand change").assertDoesNotExist()
    }
    @Test fun missingReviewAndSecondaryGateDoNotImplyHealthy(){
        render(true,compact=true){InstallationReviewCard(null,eligible=false){refreshes.incrementAndGet()}}
        compose.onNodeWithText("Awaiting the master's installation review.").assertIsDisplayed()
        compose.onNodeWithText("Refresh review").assertIsNotEnabled()
        compose.onNodeWithText("No repeated deviation identified in the available comparisons.").assertDoesNotExist()
        screenshot("review-unavailable-dark")
    }
    @Test fun staleWeatherGridForecastKeepsBaselineAndAuditEvidence(){
        val b=GridUseBand(4.0,6.0,8.0);val w=GridUseBand(3.0,5.0,9.0)
        val forecast=GridUseForecast(14,today.minusDays(1),(1L..6L).map{GridUsePrediction(today.plusDays(it),b,w)},null,14)
        val e=GridErrorBand(0.2,0.8,-0.3,0.5)
        val audit=GridAuditSummary(18,10,2,listOf(GridAuditScore(1,8,e,GridRangeHits(5,2,1),4,e,e)))
        render(false){GridForecastCard(forecast,today,false,audit)}
        compose.onNodeWithText("6.0 kWh").assertIsDisplayed()
        compose.onNodeWithText("Recent-use historical scenario").assertIsDisplayed()
        compose.onNodeWithText("5.0 kWh").assertDoesNotExist()
        screenshot("grid-baseline-light")
        compose.onNodeWithText("Next six days and evidence").performScrollTo().performClick()
        compose.onNodeWithText("Issued forecast accuracy").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Same-target comparison · 4").performScrollTo().assertIsDisplayed()
        screenshot("grid-audit-light")
    }
    @Test fun sunsetAuditShowsCurrentPathNotChargeAccuracy(){
        val audit=SunsetPathAudit(8,6,2,listOf(SunsetPathScore(SunsetLead.MEDIUM,4,4.0,1.5,-2.0,1.0,3,2)))
        render(true,compact=true){SunsetAuditCard(audit)}
        compose.onNodeWithText("4 completed outlook comparisons").assertIsDisplayed()
        compose.onNodeWithText("Checks charge and discharge current paths, not actual battery charge percentage.").assertIsDisplayed()
        compose.onNodeWithText("Validation evidence").performScrollTo().performClick()
        compose.onNodeWithText("Charge / discharge MAE").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("4.0 / 1.5 Ah").assertIsDisplayed()
        screenshot("sunset-audit-dark-compact")
    }
}
