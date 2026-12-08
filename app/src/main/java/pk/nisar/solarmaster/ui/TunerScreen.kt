@file:OptIn(ExperimentalMaterial3Api::class)

package pk.nisar.solarmaster.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pk.nisar.solarmaster.core.Change
import pk.nisar.solarmaster.core.ChangeLog
import pk.nisar.solarmaster.core.Tuner
import pk.nisar.solarmaster.core.TunerRun
import pk.nisar.solarmaster.data.SolarApi
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** The tuning report: every run with its numbers and decisions, the switch for "apply", and the daily lines. */
@Composable
fun TunerScreen(v: Int, onBack: () -> Unit) {
    var tick by remember { mutableIntStateOf(0) }
    var msg by remember { mutableStateOf<String?>(null) }
    val gate = rememberGate()
    val scope = rememberCoroutineScope()
    val fmt = SimpleDateFormat("d MMM yyyy", Locale.US)
    key(tick, v) {
        val reports = TunerRun.reports()
        Screen("Tuning report", "Checked on the 1st and 15th of each month", action = { Pill("Back", C.dim, onClick = onBack) }) {
            msg?.let { GCard(Modifier.fillMaxWidth().padding(bottom = 12.dp), glow = C.solar) { Text(it, color = C.text, fontSize = 14.sp) } }
            GCard(Modifier.fillMaxWidth()) {
                val may = Tuner.mayEnableApply(reports)
                SwitchItem("Let the tuner change safe settings",
                    if (may) "Off by default. It may change only five settings, three at most per run, one step each."
                    else "Locked. It unlocks after two reports with enough data. For now it only writes reports.",
                    TunerRun.applyOn) { on ->
                    if (on) { if (may) gate(true) { TunerRun.applyOn = true; tick++ } } else { TunerRun.applyOn = false; tick++ }
                }
                Text("It never changes charging voltages, battery type, AC input range or output voltage. Other suggestions need your approval.",
                    color = C.dim, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
            }
            if (reports.isEmpty()) {
                Section("Reports")
                GCard(Modifier.fillMaxWidth()) { Text("No report yet. The first one is written on the next 1st or 15th, after 10:00.", color = C.dim, fontSize = 14.sp) }
            }
            reports.forEach { r ->
                Section("${r.periodFrom} to ${r.periodTo}")
                GCard(Modifier.fillMaxWidth()) {
                    Text(if (r.enough) "${r.days} days of data" else "Not enough data yet (${r.days} days, 10 needed)", color = if (r.enough) C.text else C.warn, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                    if (r.enough) {
                        RowItem("Battery reached full", "${r.fullDays} of ${r.fullOf} days")
                        RowItem("Lowest battery voltage", "%.1f V".format(Locale.US, r.lowestV))
                        RowItem("Grid outages", "${r.outages}", if (r.outages > 0) "${r.outageMin} minutes in total" else null)
                        RowItem("Solar made", "%.0f units".format(Locale.US, r.solarUnits))
                    }
                    Text(if (r.applyMode) "Mode: the tuner could change safe settings." else "Mode: report only. Nothing was changed.", color = C.dim, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
                    if (r.decisions.isEmpty() && r.enough) Text("No change is needed.", color = C.batt, fontSize = 14.sp, modifier = Modifier.padding(top = 6.dp))
                    r.decisions.forEach { d ->
                        Column(Modifier.padding(top = 10.dp)) {
                            Text("${d.label}: ${d.from} → ${d.to}", color = C.text, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                            Text(d.status, color = when (d.status) { Tuner.STATUS_APPLIED, Tuner.STATUS_KEPT -> C.batt; Tuner.STATUS_FAILED, Tuner.STATUS_RESTORED, Tuner.STATUS_NOT_CONFIRMED -> C.danger; else -> C.dim }, fontSize = 12.sp)
                            Text(d.reason, color = C.dim, fontSize = 13.sp)
                            if (d.data.isNotBlank()) Text(d.data, color = C.dim, fontSize = 12.sp)
                            if (d.status == Tuner.STATUS_APPLIED || d.status == Tuner.STATUS_KEPT) {
                                Spacer(Modifier.height(4.dp))
                                Pill("Undo", C.warn) {
                                    gate(true) {
                                        scope.launch {
                                            msg = try {
                                                withContext(Dispatchers.IO) {
                                                    val now = SolarApi.settings().firstOrNull { it.key == d.key }
                                                    if (now == null || now.value != d.to) "${d.label} is now ${now?.value ?: "unknown"}, so it was not changed."
                                                    else {
                                                        pk.nisar.solarmaster.core.Commands.send(pk.nisar.solarmaster.core.Source.RESTORE, d.key, d.to, d.from, null)
                                                        kotlinx.coroutines.delay(4000)
                                                        val shown = SolarApi.settings().firstOrNull { it.key == d.key }?.value
                                                        ChangeLog.add(Change(System.currentTimeMillis(), d.key, "${d.label} (undo)", d.to, d.from, shown == d.from))
                                                        if (shown == d.from) "${d.label} is back to ${d.from}." else "Sent, but the inverter shows ${shown ?: "nothing"}."
                                                    }
                                                }
                                            } catch (e: Exception) { "Not changed: ${e.message}" }
                                            tick++
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (r.checkDone.isNotBlank()) Text("3-day check: ${r.checkDone}", color = C.dim, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
                    Text(fmt.format(Date(r.time)), color = C.dim, fontSize = 11.sp, modifier = Modifier.padding(top = 6.dp))
                }
            }
            val daily = TunerRun.dailyLines()
            if (daily.isNotEmpty()) {
                Section("Daily notes")
                GCard(Modifier.fillMaxWidth()) { daily.take(15).forEach { Text(it, color = C.text, fontSize = 13.sp, modifier = Modifier.padding(vertical = 3.dp)) } }
            }
        }
    }
}
