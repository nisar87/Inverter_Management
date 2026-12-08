@file:OptIn(ExperimentalMaterial3Api::class)

package pk.nisar.solarmaster.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import pk.nisar.solarmaster.core.MeterEngine
import pk.nisar.solarmaster.core.Notifier
import pk.nisar.solarmaster.data.Store
import java.time.LocalDate

@Composable
fun MetersScreen(v: Int) {
    val ctx = LocalContext.current
    val today = LocalDate.now()
    val active = MeterEngine.activeMeter()
    val cs = MeterEngine.cycleStart(today)
    val next = MeterEngine.nextReading(today)
    var confirmSwitch by remember { mutableStateOf<Int?>(null) }
    var confirmRead by remember { mutableStateOf(false) }
    var adjust by remember { mutableStateOf<Int?>(null) }

    Screen("Meters", "Cycle ${MeterEngine.fmt(cs)} → ${MeterEngine.fmt(next)} · limit ${Store.limit.toInt()} units each") {
        if (MeterEngine.pendingSwitch()) {
            val to = MeterEngine.scheduledMeter(today)
            GCard(Modifier.fillMaxWidth().padding(bottom = 12.dp), glow = C.solar) {
                Text("Time to change to ${Store.meterName(to)}", color = C.solar, fontWeight = FontWeight.Bold, fontSize = 17.sp)
                Text("Switch the changeover, then confirm here. Reminders continue until you do.", color = C.text, fontSize = 13.sp)
                Spacer(Modifier.height(10.dp))
                Button(onClick = { MeterEngine.confirmSwitch(to); Notifier.cancel(ctx, Notifier.ID_METER_CHANGE) }) { Text("I changed the meter") }
            }
        }
        for (m in 0..1) {
            val u = MeterEngine.units(m)
            val fc = MeterEngine.forecast(m)
            val limit = Store.limit.toDouble()
            GCard(Modifier.fillMaxWidth().padding(bottom = 12.dp), glow = if (m == active) unitColor(u) else null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(132.dp), contentAlignment = Alignment.Center) {
                        val col = unitColor(u)
                        Canvas(Modifier.fillMaxSize().padding(8.dp)) {
                            val st = Stroke(12.dp.toPx(), cap = StrokeCap.Round)
                            drawArc(C.line, 135f, 270f, false, Offset.Zero, Size(size.width, size.height), style = st)
                            drawArc(col, 135f, 270f * (u / limit).toFloat().coerceIn(0f, 1f), false, Offset.Zero, Size(size.width, size.height), style = st)
                        }
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(u.f1(), color = col, fontSize = 28.sp, fontWeight = FontWeight.Bold)
                            Text("of ${limit.f0()}", color = C.dim, fontSize = 12.sp)
                        }
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(Store.meterName(m), color = C.text, fontSize = 19.sp, fontWeight = FontWeight.Bold)
                            Spacer(Modifier.width(8.dp))
                            if (m == active) Pill("IN USE", C.batt)
                        }
                        Spacer(Modifier.height(6.dp))
                        Text("${(limit - u).coerceAtLeast(0.0).f0()} units left · Rs ${(u * Store.rate).f0()}", color = C.dim, fontSize = 13.sp)
                        Text("Projected ${fc.projected.f0()} by ${MeterEngine.fmt(next)}", color = if (fc.projected >= limit) C.warn else C.dim, fontSize = 13.sp)
                        if (fc.crossDate != null && u < limit)
                            Text("Crosses limit around ${MeterEngine.fmt(fc.crossDate)}", color = C.danger, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        if (u < limit) MeterEngine.budget(m)?.let { Text("Budget: ${it.f1()} units on each day this meter is in use", color = C.dim, fontSize = 12.sp) }
                        if (u >= limit) Text("Limit crossed", color = C.danger, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
                Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (m != active) Pill("Switch to this meter now", C.accent.let { androidx.compose.ui.graphics.Color(0xFFB3A2FF) }) { confirmSwitch = m }
                    Pill("Correct units", C.dim) { adjust = m }
                }
            }
        }

        GCard(Modifier.fillMaxWidth()) {
            val fc = MeterEngine.forecast(active)
            Text("How units are counted", color = C.text, fontWeight = FontWeight.SemiBold)
            Text("Grid energy through the inverter (load + battery charging) plus the water pump estimate of " +
                    "${Store.pumpPerMonth.toInt()} units a month, charged to whichever meter is in use. " +
                    "Recent average: ${fc.avgPerDay.f1()} units a day. Each counter resets on the reading date; " +
                    "switching meters never resets it.", color = C.dim, fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp))
            Spacer(Modifier.height(10.dp))
            OutlinedButton(onClick = { confirmRead = true }) { Text("Meter was read today") }
        }
    }

    confirmSwitch?.let { m ->
        AlertDialog(onDismissRequest = { confirmSwitch = null }, title = { Text("Switch to ${Store.meterName(m)}?") },
            text = { Text("From now on units are counted on ${Store.meterName(m)}. Do this only after you have moved the changeover switch.") },
            confirmButton = { TextButton(onClick = { MeterEngine.confirmSwitch(m); confirmSwitch = null }) { Text("Yes, switched") } },
            dismissButton = { TextButton(onClick = { confirmSwitch = null }) { Text("Cancel") } })
    }
    if (confirmRead) AlertDialog(onDismissRequest = { confirmRead = false }, title = { Text("Meter read today?") },
        text = { Text("Both counters restart from today. Use this when the meter reader came on a different day than the ${Store.readingDay}th.") },
        confirmButton = { TextButton(onClick = { MeterEngine.markReadToday(); confirmRead = false }) { Text("Yes, reset") } },
        dismissButton = { TextButton(onClick = { confirmRead = false }) { Text("Cancel") } })
    adjust?.let { m ->
        EditDialog("Correct ${Store.meterName(m)}", MeterEngine.units(m).f1(),
            "Type the real units used on this meter since the last reading (from the meter itself). The app keeps the difference as a correction for this cycle.",
            KeyboardType.Decimal, onDismiss = { adjust = null }) { txt ->
            txt.toFloatOrNull()?.let { real ->
                MeterEngine.logReading(m, real.toDouble())            // may tune the pump estimate first
                val base = MeterEngine.units(m) - MeterEngine.adjust(m)   // so the correction is worked out afterwards
                MeterEngine.setAdjust(m, (real - base).toFloat())
            }
            adjust = null
        }
    }
}
