package pk.nisar.solarmaster.quality

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.ui.*
import java.io.File
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicInteger

/** Synthetic presentation-only fixtures. No local account, OCR request,
 * provider, analysis refresh, device action, database write or real bill. */
class EvidenceAndPhotoUiTest {
    @get:Rule val compose=createComposeRule()
    private val day=LocalDate.of(2026,12,7)

    private fun render(dark:Boolean=true,body:@Composable ColumnScope.()->Unit) {
        compose.setContent {
            SolarTheme(dark) {
                val density=LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(density.density,2f),LocalReduceMotion provides true) {
                    Surface(Modifier.fillMaxSize(),color=C.bg) {
                        Box(Modifier.fillMaxSize(),contentAlignment=Alignment.TopCenter) {
                            Box(Modifier.width(320.dp).fillMaxHeight()) {
                                Screen("Evidence review","Synthetic fixture",content=body)
                            }
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
    }

    private fun capture(name:String) {
        val ctx=InstrumentationRegistry.getInstrumentation().targetContext
        val dir=File(ctx.getExternalFilesDir(null),"product-review").apply{mkdirs()}
        val bitmap=compose.onRoot().captureToImage().asAndroidBitmap()
        File(dir,"$name.png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG,100,it)) }
    }

    private fun shown(text:String)=compose.onNodeWithText(text).performScrollTo().assertIsDisplayed()
    private fun state(label:String,value:String) {
        compose.onNodeWithText(label).assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription,value))
    }
    private fun cycle(i:Int,ratio:Double?)=BatteryCycleMeasurement(
        MeterAccounting.startOf(day.minusDays(4).plusDays(i.toLong()))/60_000,
        MeterAccounting.startOf(day.minusDays(3).plusDays(i.toLong()))/60_000,
        40.0,32.0,1.0,ratio ?: 1.1,ratio
    )

    @Test fun batteryRecoveryRangeAndEvidenceRemainExplicitlyNotHealth() {
        val review=BatteryCycleReview(4,listOf(cycle(0,0.7),cycle(1,0.8),cycle(2,0.9)),
            emptyMap(),0,0.8,0.7,0.9)
        render { BatteryCycleCard(review) }
        shown("80%")
        shown("Recorded recovery range: 70–90%")
        shown("Observed inverter-side DC energy, not measured battery health, capacity or AC efficiency.")
        state("Cycle evidence","Collapsed")
        shown("Cycle evidence").performClick()
        state("Hide cycle evidence","Expanded")
        shown("Full-charge references")
        compose.onAllNodesWithText("DC charge / discharge").assertCountEquals(3)
        compose.onAllNodesWithText("DC charge / discharge").onFirst().performScrollTo().assertIsDisplayed()
        capture("battery-recovery-evidence-dark-320-2x")
    }

    @Test fun inconsistentBatteryEvidenceDoesNotShowFavorableAggregate() {
        val review=BatteryCycleReview(3,listOf(cycle(0,0.8),cycle(1,null)),mapOf(CycleExclusion.MISSING_DATA to 1),
            1,null,null,null)
        render(false) { BatteryCycleCard(review) }
        shown("Measurements need review")
        shown("Some cycles recorded more discharge energy than charge energy. No efficiency aggregate is established.")
        compose.onNodeWithText("Recorded recovery range:",substring=true).assertDoesNotExist()
        compose.onNodeWithText("80%").assertDoesNotExist()
        shown("Cycle evidence").performClick()
        shown("Inconsistent")
        capture("battery-inconsistent-light-320-2x")
    }

    @Test fun periodicReportPreservesUnknownZeroAndPartialCoverage() {
        val w=HealthReportWindow(HealthReportKind.WEEKLY,day.minusDays(7),day.minusDays(1))
        val unknown=ReviewEnergy(null,0,10080,0,7)
        val zero=ReviewEnergy(0.0,10080,10080,7,7)
        val partial=ReviewEnergy(7.0,1440,10080,1,7)
        val p=ReviewPeriod(w.from,w.through,partial,zero,unknown,partial)
        val report=PeriodicHealthReport(w,w.endsAt+PeriodicHealthReports.DELAY_MS,p,0,0,0,0,null)
        assertTrue(PeriodicHealthReports.valid(report))
        render { GCard(Modifier.fillMaxWidth()) { SavedHealthReport(report) } }
        shown("7.0 kWh")
        shown("0.0 kWh")
        shown("Monitoring coverage needs review.")
        shown("Limited comparable evidence.")
        compose.onNodeWithText("No repeated deviation identified in available comparisons.").assertDoesNotExist()
        shown("Report evidence").performClick()
        state("Hide report evidence","Expanded")
        shown("Complete solar days")
        shown("1 / 7")
        shown("Complete demand days")
        shown("7 / 7")
        shown("Unavailable")
        capture("report-evidence-dark-320-2x")
    }

    @Test fun maintenanceReadyAndWaitingKeepObservationSeparateFromCausation() {
        val w=ServiceWindow(day.minusDays(8),day.minusDays(15),day.minusDays(9),day.minusDays(7),day.minusDays(1))
        val pairs=(0L..2L).map { i->OutcomePair(w.beforeFrom.plusDays(i),w.afterFrom.plusDays(i),0.7,0.8) }
        val ready=ServiceOutcome(ServiceArea.PANELS,OutcomeState.READY,w,pairs,0.7,0.8,10.0)
        val waiting=ServiceOutcome(ServiceArea.INVERTER,OutcomeState.WAITING,w)
        render(false) {
            var expanded by remember { mutableStateOf(false) }
            GCard(Modifier.fillMaxWidth()) { MaintenanceOutcomeEvidence(listOf(ready,waiting),expanded){expanded=!expanded} }
        }
        shown("+10.0 percentage points")
        shown("3 distinct day pairs · observed change, not proven service benefit")
        shown("Collecting seven complete days after servicing.")
        shown("Comparison evidence").performClick()
        state("Hide comparison evidence","Expanded")
        shown("Recorded before / after medians")
        shown("70.0% / 80.0%")
        compose.onAllNodesWithText("Recorded before / after medians").assertCountEquals(1)
        capture("maintenance-evidence-light-320-2x")
    }

    @Test fun cropSlidersPreserveCoordinateValuesAndConfirmationCallbacks() {
        val bitmap=Bitmap.createBitmap(600,800,Bitmap.Config.ARGB_8888)
        Canvas(bitmap).apply {
            drawColor(android.graphics.Color.WHITE)
            val ink=Paint(Paint.ANTI_ALIAS_FLAG).apply { color=android.graphics.Color.BLACK;textSize=30f }
            drawText("SYNTHETIC BILL",30f,70f,ink)
            for(i in 0..8) drawRect(30f,110f+i*60,570f,114f+i*60,ink)
        }
        var crop by mutableStateOf(BillPhotoCrop())
        var enabled by mutableStateOf(true)
        val uses=AtomicInteger()
        val retakes=AtomicInteger()
        val cancels=AtomicInteger()
        render {
            BillPhotoReview(bitmap,crop,{crop=it},{uses.incrementAndGet()},{retakes.incrementAndGet()},
                {cancels.incrementAndGet()},enabled)
        }
        shown("Crop edges (optional)").performClick()
        state("Hide crop controls","Expanded")
        val left=compose.onNodeWithContentDescription("Left crop edge").performScrollTo().assertIsDisplayed()
        left.performSemanticsAction(SemanticsActions.SetProgress) { action->action(0.1f) }
        compose.runOnIdle {
            assertEquals(0.1f,crop.left,0.0001f)
            assertEquals(0f,crop.top,0f)
            assertEquals(0f,crop.right,0f)
            assertEquals(0f,crop.bottom,0f)
            assertArrayEquals(intArrayOf(60,0,540,800),crop.bounds(600,800))
        }
        shown("10% trimmed")
        capture("bill-photo-crop-synthetic-dark-320-2x")
        shown("Reset crop").performClick()
        compose.runOnIdle { assertTrue(crop.isDefault); enabled=false }
        compose.onNodeWithText("Use photo and read bill").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithContentDescription("Left crop edge").performScrollTo().assertIsNotEnabled()
        compose.runOnIdle { enabled=true }
        shown("Use photo and read bill").performClick()
        shown("Retake").performClick()
        shown("Cancel photo").performClick()
        compose.runOnIdle { assertEquals(1,uses.get());assertEquals(1,retakes.get());assertEquals(1,cancels.get()) }
    }
}
