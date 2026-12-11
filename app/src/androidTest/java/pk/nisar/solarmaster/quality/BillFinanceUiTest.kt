package pk.nisar.solarmaster.quality

import android.graphics.Bitmap
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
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
import org.junit.Rule
import org.junit.Test
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.core.finance.*
import pk.nisar.solarmaster.ui.*
import pk.nisar.solarmaster.ui.quality.BillFinanceOverview
import java.io.File
import java.time.LocalDate

/** Actual Compose finance presentation, using only public-rate synthetic fixtures. */
class BillFinanceUiTest {
    @get:Rule val compose = createComposeRule()
    private val today = LocalDate.of(2026, 12, 9)
    private val now = MeterAccounting.startOf(today) + 3_600_000
    private val start = LocalDate.of(2026, 11, 28)
    private val end = LocalDate.of(2026, 12, 28)
    private val latest = RecordedBill(0, 2, BillDetails(start.toString(), 17_000, 300_000,
        null, null, "Protected", -1_500, null, 0, null))
    private val review = BillFinancialHistory.review(0, today, listOf(latest,
        latest.copy(revision = 1, details = latest.details.copy(amount = 310_000)),
        latest.copy(revision = 1, details = latest.details.copy(readingDate = "2026-10-28", amount = 270_000))))
    private val projection = MeterBillForecast.project(MeterBillProjectionInput(0, 0, now,
        now - 30_000, now - 60_000, true, start, WindowUsage(11_000, 0, true),
        Outlook(OutlookRisk.WATCH, WindowOutlook(today.plusDays(23), 23, 8000, 16000, 18000, 21000),
            WindowOutlook(end, 19, 11_000, 16_900, 17_000, 19_900), 100, 300, 500, 14,
            10, 6, 5, emptyList(), OutlookScope.CALENDAR_AND_BILLING, DataQuality.GOOD),
        now - 10_000, BillingWindow(start, end, true), ResidentialSupply(true, 150, true),
        DomesticClass.PROTECTED, IescoTariff2026.VERSION))

    private fun render(dark: Boolean, compact: Boolean = false, body: @Composable ColumnScope.() -> Unit) {
        compose.setContent {
            SolarTheme(dark) {
                val density = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(density.density, if (compact) 2f else 1f),
                    LocalReduceMotion provides true) {
                    Surface(Modifier.fillMaxSize(), color = C.bg) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                            Box(Modifier.width(if (compact) 320.dp else 480.dp).fillMaxHeight()) {
                                Screen("Meter bills", "Synthetic finance fixture", content = body)
                            }
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
    }

    private fun capture(name: String) {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(ctx.getExternalFilesDir(null), "product-review").apply { mkdirs() }
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        File(dir, "$name.png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    }

    @Test fun actualAndModeledCostsRemainSeparate() {
        render(false) { BillFinanceOverview(review, projection) }
        compose.onNodeWithText("Latest confirmed bill").assertIsDisplayed()
        compose.onNodeWithText("PKR 3,000.00").assertIsDisplayed()
        compose.onNodeWithText("PKR 3,100.00").assertDoesNotExist()
        compose.onNodeWithText("PKR 2,414.70").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Typical modeled base charges").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("PKR 2,401.69 – PKR 2,791.99 · conditional scenario range").performScrollTo().assertIsDisplayed()
        capture("finance-actual-and-projection-light")
    }

    @Test fun compactEvidenceRetainsUnknownZeroAndNegativeAdjustments() {
        render(true, compact = true) { BillFinanceOverview(review, null, IescoReferenceExamples.examples()) }
        compose.onNodeWithText("Recorded bill evidence").performScrollTo().performClick()
        compose.onNodeWithText("PKR -15.00").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("PKR 0.00").performScrollTo().assertIsDisplayed()
        compose.onAllNodesWithText("Not recorded").assertCountEquals(2)
        compose.onNodeWithText("Taxes").performScrollTo().assertIsDisplayed()
        capture("finance-recorded-evidence-dark-320-2x")
        compose.onNodeWithText("Forecast unavailable").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Tariff examples").performScrollTo().performClick()
        compose.onNodeWithText("Reference examples · energy charge only").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("PKR 1,964.70").performScrollTo().assertIsDisplayed()
        capture("finance-reference-examples-dark-320-2x")
        compose.onNodeWithText("Not applicable").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("PKR 6,653.10").performScrollTo().assertIsDisplayed()
    }

    @Test fun historicalComparisonIsExplicitAndOnlyForMatchingRevision() {
        val previous = latest.copy(revision = 1, details = latest.details.copy(
            readingDate = "2026-10-28", amount = 270_000))
        val comparison = BillBaseReconciliation.compare(previous, latest, true, today,
            BillingWindow(LocalDate.parse(previous.details.readingDate), start, true),
            ResidentialSupply(true, 150, true), IescoTariff2026.VERSION)!!
        val corrected = latest.copy(revision = 3, details = latest.details.copy(amount = 305_000))
        val correctedHistory = BillFinancialHistory.review(0, today, listOf(corrected, previous))
        render(true, compact = true) {
            BillFinanceOverview(review, null, reconciliation = comparison)
            BillFinanceOverview(correctedHistory, null, reconciliation = comparison)
        }
        // The first is matched; the second contains a newer bill revision.
        compose.onAllNodesWithText("Recorded bill evidence")[0].performScrollTo().performClick()
        compose.onNodeWithText("Historical base-charge comparison").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Actual minus modeled base").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("PKR 585.30").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Difference includes unmodeled adjustments and possible model error; it is not a billing discrepancy.")
            .performScrollTo().assertIsDisplayed()
        capture("finance-historical-comparison-dark-320-2x")
        // Expand the remaining disclosure; old comparison must not be repeated.
        compose.onNodeWithText("Recorded bill evidence").performScrollTo().performClick()
        compose.onAllNodesWithText("Historical base-charge comparison").assertCountEquals(1)
        compose.onAllNodesWithText("PKR 585.30").assertCountEquals(1)
    }

    @Test fun sharedProjectionUsesServerAmountsOnlyAndPreservesUnknownFixedCharge() {
        val fence=FinanceFence(0,"sel-"+"a".repeat(32),now-90000,now-1000,now-120000,
            start,2,now-120000,now-60000,now-60000,today.withDayOfMonth(1),20,21,22,
            "b".repeat(32),3,"c".repeat(32),"d".repeat(32),1,2,end,java.time.YearMonth.from(end),
            IescoTariff2026.VERSION,BillingScenarioClass.PROTECTED,"e".repeat(32))
        fun cost(u:Long,paisa:Long)=FinanceScenario(u,paisa,null,null,null)
        val server=SharedFinanceEnvelope(7,now,0,fence,SharedFinanceProjection(11000,14,
            cost(16900,170000),cost(17000,180000),cost(19900,190000)))
        render(true, compact=true){
            BillFinanceOverview(review,projection,IescoReferenceExamples.examples(),sharedPending=true,
                sharedProjection=server)
        }
        compose.onNodeWithText("Shared bill forecast").performScrollTo().assertIsDisplayed()
        compose.onAllNodesWithText("PKR 1,800.00").assertCountEquals(2)
        compose.onAllNodesWithText("PKR 1,800.00")[0].performScrollTo().assertIsDisplayed()
        compose.onAllNodesWithText("PKR 1,800.00")[1].performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Typical modeled energy charge only").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Not established").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("PKR 3,000.00").assertDoesNotExist()
        compose.onNodeWithText("PKR 2,414.70").assertDoesNotExist()
        compose.onNodeWithText("Tariff examples").assertDoesNotExist()
        capture("finance-shared-energy-only-dark-320-2x")
    }

    @Test fun sharedPendingNeverDisplaysLocalActualOrEstimatedAmounts() {
        render(true) { BillFinanceOverview(review, projection, IescoReferenceExamples.examples(), sharedPending = true) }
        compose.onNodeWithText("Awaiting the master's shared financial evidence.").assertIsDisplayed()
        compose.onNodeWithText("PKR 3,000.00").assertDoesNotExist()
        compose.onNodeWithText("PKR 2,414.70").assertDoesNotExist()
        compose.onNodeWithText("Tariff examples").assertDoesNotExist()
        capture("finance-shared-pending-dark")
    }
}
