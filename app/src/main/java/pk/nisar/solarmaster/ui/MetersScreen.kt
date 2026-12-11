package pk.nisar.solarmaster.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import pk.nisar.solarmaster.core.MeterAccounting
import pk.nisar.solarmaster.core.DataQuality
import pk.nisar.solarmaster.core.Outlook
import pk.nisar.solarmaster.core.OutlookScope
import pk.nisar.solarmaster.core.OutlookRisk
import pk.nisar.solarmaster.core.WindowUsage
import pk.nisar.solarmaster.data.Store
import pk.nisar.solarmaster.data.db.MeterRepository
import pk.nisar.solarmaster.data.db.MeterSnapshot
import pk.nisar.solarmaster.service.TuyaMonitor
import java.time.LocalDate

@Composable
fun MetersScreen(v: Int) {
    var historyMeter by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<Int?>(null) }
    historyMeter?.let { meter ->
        androidx.activity.compose.BackHandler { historyMeter = null }
        BillHistoryScreen(meter) { historyMeter = null }
        return
    }
    val snapshot by MeterRepository.state.collectAsState()
    var scanBill by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    var accounts by remember { mutableStateOf<List<pk.nisar.solarmaster.core.RegisteredBillMeter>>(emptyList()) }
    LaunchedEffect(v,scanBill) {
        if(!Demo.on) accounts=withContext(Dispatchers.IO){pk.nisar.solarmaster.data.db.BillIdentityRepository.registered()}
    }
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var message by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var select by remember { mutableStateOf<Int?>(null) }
    var reconcile by remember { mutableStateOf<Int?>(null) }
    fun work(block: suspend () -> Unit) {
        if (busy || Demo.on) return
        busy = true
        scope.launch {
            try { withContext(Dispatchers.IO) { block() }; message = null }
            catch (e: Exception) { message = e.message ?: "Could not save. Try again." }
            finally { busy = false; now = System.currentTimeMillis() }
        }
    }
    LaunchedEffect(Unit) {
        if (!Demo.on) withContext(Dispatchers.IO) { MeterRepository.refresh() }
        while (true) { now = System.currentTimeMillis(); delay(15_000) }
    }
    Screen("Meters", "170 kWh allowance each · 200 kWh desired billing ceiling") {
        if (Demo.on) Text("Demo · example values only", color = C.warn, fontSize = T.cap)
        Button(onClick={scanBill=true},enabled=!Demo.on && !busy,modifier=Modifier.fillMaxWidth().padding(bottom=8.dp)) {
            Text("Scan either electricity bill")
        }
        message?.let { Text(it, color = C.warn, fontSize = T.cap) }
        snapshot.error?.let { Text(it, color = C.warn, fontSize = T.cap) }
        if (busy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        GCard(Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
            val active = snapshot.active
            Text(if (active == null) "Confirm the physical meter" else "${Store.meterName(active)} is in use",
                color = C.text, fontWeight = FontWeight.SemiBold, fontSize = 18.sp)
            if (active == null) {
                Text("Check the actual changeover position and confirm the meter. Until then, consumption is unassigned.", color = C.dim, fontSize = T.cap)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    (0..1).forEach { m ->
                        OutlinedButton(onClick = { select = m }, enabled = !busy && !Demo.on, modifier = Modifier.weight(1f)) { Text(Store.meterName(m)) }
                    }
                }
            } else {
                val left = snapshot.current(active, now)
                val other = snapshot.current(1-active, now)
                if (left != null && other != null && left <= 2000 && other > left) {
                    Text("Consider changing to ${Store.meterName(1-active)} when safe.", color = C.warn, fontSize = T.cap)
                }
                Text("Prepare before moving the physical changeover. Confirm the new position afterwards. The app does not switch either meter.", color = C.dim, fontSize = T.cap)
                OutlinedButton(onClick = { select = -1 }, enabled = !busy && !Demo.on) { Text("Prepare meter change") }
            }
            RowItem("Breaker counter", if (snapshot.lastCounterAt != null && MeterAccounting.isRecent(snapshot.lastCounterAt, now)) "Recently observed" else "Awaiting fresh data")
            OutlinedButton(onClick = { work {
                TuyaMonitor.poll(ctx, force = true)
                val refreshed = MeterRepository.refresh()
                check(MeterAccounting.isRecent(refreshed.lastCounterAt, System.currentTimeMillis())) { "No recent counter. Check the breaker connection." }
            } }, enabled = !busy && !Demo.on) { Text("Refresh reading") }
        }

        for (m in 0..1) {
            val a = snapshot.allowance(m)
            val left = snapshot.current(m, now)
            GCard(Modifier.fillMaxWidth().padding(bottom = 12.dp), glow = if (snapshot.active == m) C.batt else null) {
                Text(Store.meterName(m) + if (snapshot.active == m) " · In use" else "", color = C.text, fontWeight = FontWeight.Bold, fontSize = 19.sp)
                if(!Demo.on) accounts.firstOrNull{it.slot==m}?.let {
                    Text("Account ending ${it.identity.consumerSuffix} · serial ending ${it.identity.serialSuffix}",color=C.dim,fontSize=T.cap)
                }
                Text(left?.let { "${(it / 100.0).f1()} kWh remaining" } ?: "Allowance not confirmed",
                    color = if (left == null || left == 0L) C.warn else C.batt, fontSize = 24.sp, fontWeight = FontWeight.SemiBold)
                if (a.billing == null && snapshot.latestBills.getOrNull(m) != null)
                    Text("Reconcile the physical reading against the latest confirmed bill.",color=C.warn,fontSize=T.cap)
                if (left == null && a.remaining != null) Text("Last calculated: ${(a.remaining!! / 100.0).f1()} kWh remaining · not current", color = C.dim, fontSize = T.cap)
                if (left != null) LinearProgressIndicator(progress = { (1.0 - left / 17000.0).toFloat().coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp))
                RowItem("Calendar month", usageLabel(a.calendar))
                RowItem("Billing period", usageLabel(a.billing), a.billStart?.let { "Since $it" } ?: "Reading date not confirmed")
                if (!Demo.on) OutlookRows(snapshot.outlooks.getOrNull(m))
                TextButton(onClick = { historyMeter = m }, enabled = !Demo.on) { Text("Bill history") }
                OutlinedButton(onClick = { reconcile = m }, enabled = !busy && !Demo.on) { Text("Reconcile meter reading") }
            }
        }
        GCard(Modifier.fillMaxWidth()) {
            Text("How accounting works", color = C.text, fontWeight = FontWeight.SemiBold)
            Text("The whole-house breaker counter includes the water pump. No pump estimate is added. Each meter keeps its own calendar and billing history. Uncertain increments are reserved conservatively until reconciled.", color = C.dim, fontSize = T.cap)
        }
    }

    if(scanBill && !Demo.on) BillEditor(null,null){scanBill=false}

    select?.let { m ->
        AlertDialog(onDismissRequest = { select = null },
            title = { Text(if (m < 0) "Prepare physical meter change?" else "Confirm ${Store.meterName(m)}?") },
            text = { Text(if (m < 0) "The current position becomes unknown. Move the physical switch only when it is safe, then confirm the actual meter. No power command is sent." else "Confirm only after checking the physical changeover position.") },
            confirmButton = { TextButton(onClick = { select = null; work {
                MeterRepository.select(m)
                if (m >= 0) TuyaMonitor.poll(ctx, force = true)
            } }) { Text("Confirm") } },
            dismissButton = { TextButton(onClick = { select = null }) { Text("Cancel") } })
    }
    reconcile?.let { m ->
        val newest = snapshot.latestBills.getOrNull(m)?.details
        var billDate by remember(m) { mutableStateOf(maxOf(snapshot.allowance(m).billStart?.toString().orEmpty(),newest?.readingDate.orEmpty())) }
        val baseline = newest?.current?.takeIf { newest.readingDate == billDate }
        var usePhysical by remember(m) { mutableStateOf(false) }
        var bill by remember(m) { mutableStateOf("") }
        var plan by remember(m) { mutableStateOf("") }
        var inputError by remember(m) { mutableStateOf<String?>(null) }
        AlertDialog(onDismissRequest = { reconcile = null },
            title = { Text("Reconcile ${Store.meterName(m)}") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Enter actual units used (current physical reading minus the starting reading), not the lifetime reading itself. If calendar usage is unknown, leave it blank; the app preserves its established calendar ledger or uses a conservative bound where possible.")
                    OutlinedTextField(value = billDate, onValueChange = { billDate = it }, label = { Text("Last bill reading date (YYYY-MM-DD)") }, singleLine = true)
                    if (baseline != null) {
                        TextButton(onClick={usePhysical=!usePhysical;bill=""}) {
                            Text(if (usePhysical) "Enter units used instead" else "Use current physical reading")
                        }
                        if (usePhysical) Text("Last billed reading: ${pk.nisar.solarmaster.core.BillInput.display(baseline)} kWh")
                    }
                    OutlinedTextField(value = bill, onValueChange = { bill = it }, label = { Text(if (usePhysical && baseline!=null) "Current physical reading (kWh)" else "Billing units used") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), singleLine = true)
                    OutlinedTextField(value = plan, onValueChange = { plan = it }, label = { Text("Calendar units used (optional)") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), singleLine = true)
                    inputError?.let { Text(it, color = C.warn, fontSize = T.cap) }
                }
            },
            confirmButton = { TextButton(onClick = {
                val date = runCatching { LocalDate.parse(billDate.trim()) }.getOrNull()
                val b = if (usePhysical && baseline!=null) pk.nisar.solarmaster.core.BillInput.hundredths(bill)
                    ?.takeIf { it >= baseline }?.minus(baseline) else parseMeterUnits(bill)
                val p = if (plan.isBlank()) null else parseMeterUnits(plan)
                if (date == null || b == null || (plan.isNotBlank() && p == null)) {
                    inputError = "Enter a valid date and nonnegative units."
                } else {
                    reconcile = null
                    work { MeterRepository.reconcile(m, b, date, p, expectedBillId=if (usePhysical && baseline!=null) snapshot.latestBills[m]?.id else null) }
                }
            }) { Text("Save readings") } },
            dismissButton = { TextButton(onClick = { reconcile = null }) { Text("Cancel") } })
    }
}

@Composable
private fun OutlookRows(o: Outlook?) {
    if (o == null) return
    fun kwh(h: Long) = (h / 100.0).f1()
    val head = when (o.risk) {
        OutlookRisk.UNKNOWN -> when (o.quality) {
            DataQuality.STALE -> "No projection: the latest meter reading is old"
            else -> "Projection needs more data"
        }
        OutlookRisk.ON_TRACK -> if (o.scope == OutlookScope.CALENDAR_ONLY) "On track this calendar month at recent use (billing period not projected)" else "On track at recent use"
        OutlookRisk.WATCH -> "Watch: only higher days would pass the allowance"
        OutlookRisk.CHANGE_SOON -> "Plan a meter change"
        OutlookRisk.EXCEEDED -> "Allowance reached"
    }
    Text(head, color = if (o.risk >= OutlookRisk.CHANGE_SOON) C.warn else C.dim, fontSize = T.cap, fontWeight = FontWeight.SemiBold)
    if (o.typicalDaily != null && o.lowDaily != null && o.highDaily != null) {
        Text("Recent whole-house use ${kwh(o.typicalDaily)} kWh/day (${kwh(o.lowDaily)}–${kwh(o.highDaily)}) over ${o.qualifiedDays} complete days. A guide from recent days, not a bill guarantee.", color = C.dim, fontSize = T.cap)
        o.calendar?.let { Text("By ${it.windowEnd.minusDays(1)}: about ${kwh(it.typicalEnd)} kWh, up to ${kwh(it.highEnd)} kWh (calendar)", color = C.dim, fontSize = T.cap) }
        o.billing?.let { Text("By next reading (about ${it.windowEnd}): about ${kwh(it.typicalEnd)} kWh, up to ${kwh(it.highEnd)} kWh (billing)", color = C.dim, fontSize = T.cap) }
        o.daysToTargetTypical?.let { Text("About $it days to 170 kWh at typical use", color = C.dim, fontSize = T.cap) }
    }
    o.adjusted?.let { a ->
        listOfNotNull(a.calendarTypicalEnd?.let { "calendar ${kwh(it)} kWh" }, a.billingTypicalEnd?.let { "billing ${kwh(it)} kWh" }).takeIf { it.isNotEmpty() }?.let {
            Text("With forecast temperatures: about ${it.joinToString(", ")} (fitted on ${a.days} days; an association, not a guarantee)", color = C.dim, fontSize = T.cap)
        }
    }
    if (o.typicalDaily != null) Text("Projection assumes this meter stays in use for the rest of the period.", color = C.dim, fontSize = T.cap)
    o.reasons.forEach { Text(it, color = C.dim, fontSize = T.cap) }
}

private fun parseMeterUnits(s: String): Long? =
    s.trim().toDoubleOrNull()?.takeIf { it.isFinite() && it in 0.0..100000.0 }?.let { Math.round(it * 100) }

private fun usageLabel(w: WindowUsage?): String = when {
    w == null -> "Not established"
    !w.complete -> "Reconciliation required"
    w.uncertain > 0 -> "${(w.assigned / 100.0).f1()} + up to ${(w.uncertain / 100.0).f1()} kWh uncertain"
    else -> "${(w.assigned / 100.0).f1()} kWh"
}
