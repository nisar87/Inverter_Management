package pk.nisar.solarmaster.quality

import android.graphics.Bitmap
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Rule
import org.junit.Test
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.ui.*
import java.io.File
import java.time.LocalDate

/** Real Compose rendering of synthetic evidence, with no repository or control calls. */
class HistoricalEvidenceUiTest {
    @get:Rule val compose=createComposeRule()
    private val from=LocalDate.of(2026,12,2)
    private val through=from.plusDays(6)
    private val unknown=EnergyObservation(null,0,1440,1440)
    private val zero=EnergyObservation(0.0,1440,1440,0)
    private val partial=EnergyObservation(2.0,720,1440,720)
    private val complete=EnergyObservation(5.0,1440,1440,0)

    private fun render(dark:Boolean=true,body:@Composable ColumnScope.()->Unit){
        compose.setContent {
            SolarTheme(dark) {
                val density=LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(density.density,2f),LocalReduceMotion provides true) {
                    Surface(Modifier.fillMaxSize(),color=C.bg) {
                        Box(Modifier.fillMaxSize(),contentAlignment=Alignment.TopCenter) {
                            Box(Modifier.width(320.dp).fillMaxHeight()) {
                                Screen("Historical evidence","Synthetic fixture",content=body)
                            }
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
    }
    private fun shown(text:String)=compose.onNodeWithText(text).performScrollTo().assertIsDisplayed()
    private fun capture(name:String){
        val ctx=InstrumentationRegistry.getInstrumentation().targetContext
        val dir=File(ctx.getExternalFilesDir(null),"product-review").apply{mkdirs()}
        val image=compose.onRoot().captureToImage().asAndroidBitmap()
        File(dir,"$name.png").outputStream().use{check(image.compress(Bitmap.CompressFormat.PNG,100,it))}
    }

    @Test fun measuredTrendDistinguishesMissingTrueZeroAndPartialEnergy(){
        val days=(0L..6L).map{i->
            val solar=when(i){0L->unknown;1L->zero;2L->partial;else->complete}
            PerformanceDay(from.plusDays(i),solar,complete,unknown,unknown,null,null,null)
        }
        val summary=PerformanceSummary(from,through,days,EnergyObservation(22.0,6480,10080,1440),
            EnergyObservation(35.0,10080,10080,0),EnergyObservation(null,0,10080,10080),
            EnergyObservation(null,0,10080,10080),null,null,null)
        render {
            var expanded by remember{mutableStateOf(false)}
            GCard(Modifier.fillMaxWidth()){MeasuredHistoryEvidence(summary,expanded){expanded=!expanded}}
        }
        shown("Measured details").performClick()
        shown("Recent measured energy")
        shown("Shared observed scale: 0–5.0 kWh")
        val solar=compose.onNodeWithContentDescription("2 Dec: unavailable; 3 Dec: 0.0 kWh complete; 4 Dec: 2.0 kWh partial total",substring=true)
        solar.performScrollTo().assertIsDisplayed()
        compose.onNodeWithContentDescription("Inverter demand daily measured energy",substring=true)
            .performScrollTo().assertIsDisplayed()
        capture("measured-history-trend-dark-320-2x")
        compose.onNodeWithText("2026-12-03").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("0.0 kWh").performScrollTo().assertIsDisplayed()
        shown("Hide measured details").performClick()
        compose.onNodeWithText("Recent measured energy").assertDoesNotExist()
    }

    @Test fun savedForecastErrorRemainsAnEvidenceRange(){
        val learned=ForecastScore(1,ForecastKind.CALIBRATED,5,0.2,0.8,-0.4,0.3,99.0,3,1,1)
        val reference=ForecastScore(1,ForecastKind.REFERENCE,5,1.0,1.4,-0.5,0.8,99.0,0,0,0)
        val summary=ForecastAccuracySummary(16,12,2,listOf(learned,reference))
        render(false){ForecastAccuracyCard(summary)}
        shown("0.2–0.8 kWh")
        shown("Average absolute next-day error · 5 comparisons")
        shown("Accuracy details").performClick()
        shown("Ended forecast records")
        shown("12")
        shown("Planning range: 3 inside · 1 outside · 1 uncertain")
        shown("Reference · 1d ahead")
        capture("forecast-accuracy-evidence-light-320-2x")
    }

    private fun replay(checks:Int)=HistoricalReplayReport(from,through,10080,
        if(checks==0)0 else 8000,0,1440,5040,checks,
        if(checks==0)0 else 10,if(checks==0)0 else 5,checks,
        if(checks==0)0 else 2,if(checks==0)0 else 2,if(checks==0)0 else 3,
        emptyMap(),emptyList(),80.0,60.0)

    @Test fun replayRequiresExplicitHypotheticalDisclosure(){
        render {
            var expanded by remember{mutableStateOf(false)}
            GCard(Modifier.fillMaxWidth()){HistoricalReplayEvidence(replay(100),expanded){expanded=!expanded}}
        }
        shown("Evidence-only policy holds")
        compose.onNodeWithText("Simulated OFF requests").assertDoesNotExist()
        shown("Explore hypothetical exercise").performClick()
        shown("Hypothetical requests — not actual switching")
        shown("Simulated OFF requests")
        shown("Simulated ON requests")
        capture("replay-hypothetical-dark-320-2x")
    }

    @Test fun replayWithNoObservedChecksCannotShowSimulation(){
        render(false){GCard(Modifier.fillMaxWidth()){HistoricalReplayEvidence(replay(0),true){}}}
        shown("Not enough measured data to exercise the policy.")
        compose.onNodeWithText("Explore hypothetical exercise").assertDoesNotExist()
        compose.onNodeWithText("Simulated OFF requests").assertDoesNotExist()
        capture("replay-unavailable-light-320-2x")
    }
}
