@file:OptIn(ExperimentalMaterial3Api::class)

package pk.nisar.solarmaster.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pk.nisar.solarmaster.core.Backup
import pk.nisar.solarmaster.core.ImportReport
import pk.nisar.solarmaster.core.TelemetryImport
import pk.nisar.solarmaster.data.DayUsage
import pk.nisar.solarmaster.data.Store
import pk.nisar.solarmaster.data.db.History
import java.io.File
import java.time.LocalDate

private fun share(ctx: Context, name: String, text: String, mime: String) {
    val dir = File(ctx.cacheDir, "export").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
    val f = File(dir, name); f.writeText(text)
    val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", f)
    ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType(mime)
        .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Send file").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}

@Composable
fun DataScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val gate = rememberGate()
    val scope = rememberCoroutineScope()
    var all by remember { mutableStateOf<List<DayUsage>>(emptyList()) }
    var open by remember { mutableStateOf<String?>(null) }
    var note by remember { mutableStateOf<String?>(null) }
    var imp by remember { mutableStateOf<ImportResult?>(null) }
    var importing by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { all = withContext(Dispatchers.IO) { History.all() } }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val text = withContext(Dispatchers.IO) { try { ctx.contentResolver.openInputStream(uri)?.bufferedReader()?.readText() } catch (e: Exception) { null } }
            val d = text?.let { Backup.decode(it) }
            if (d == null) note = "That file is not a Solar Master backup."
            else {
                Store.restorePrefs(d.prefs); Store.putDays(d.days) { null }   // a backup says nothing about which inverter measured a day
                all = withContext(Dispatchers.IO) { History.all() }
                note = "Restored ${d.prefs.size} settings and ${d.days.size} days. The API key and passcode are not part of a backup; enter them again if needed."
            }
        }
    }

    val importPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        importing = true; imp = null
        scope.launch {
            imp = withContext(Dispatchers.IO) {
                try {
                    val bytes = ctx.contentResolver.openInputStream(uri)?.use { input ->
                        val limit = pk.nisar.solarmaster.core.ImportPlan.MAX_BYTES
                        val out = java.io.ByteArrayOutputStream(); val buf = ByteArray(64 * 1024); var total = 0L
                        while (true) { val n = input.read(buf); if (n < 0) break; total += n; if (total > limit) return@withContext ImportResult(null, null, "The file is larger than ${limit / (1024 * 1024)} MB; import it in parts."); out.write(buf, 0, n) }
                        out.toByteArray()
                    } ?: return@withContext ImportResult(null, null, "The file could not be opened.")
                    val texts = if (bytes.size > 3 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte()) TelemetryImport.readZip(bytes.inputStream())
                        else listOf(String(bytes, Charsets.UTF_8))
                    val (samples, report) = TelemetryImport.parse(texts)
                    if (samples.isEmpty()) ImportResult(report, null, null)
                    else ImportResult(report, History.storeSamples(samples, "import") to TelemetryImport.codeCounts(samples), null)
                } catch (e: Exception) { ImportResult(null, null, e.message ?: "The file could not be read.") }
            }
            importing = false
        }
    }

    Screen("Data", "History, export and backup", action = { Pill("Back", C.dim, onClick = onBack) }) {
        note?.let { GCard(Modifier.fillMaxWidth().padding(bottom = 12.dp), glow = C.batt) { Text(it, color = C.text, fontSize = 13.sp) } }
        Section("Import inverter data")
        GCard(Modifier.fillMaxWidth()) {
            RowItem("Import a Smart Solar export", if (importing) "Reading…" else "Choose file",
                "A .zip of daily files, or one day's .xls (it is tab-separated text). Importing twice adds nothing twice.") { if (!importing) importPicker.launch(arrayOf("*/*")) }
            imp?.let { r -> ImportSummary(r) }
        }
        val have = History.telemetryCount()
        if (have > 0) GCard(Modifier.fillMaxWidth().padding(top = 8.dp)) {
            val span = History.telemetrySpan()
            RowItem("Minutes stored on this phone", "$have", span?.let { (a, b) -> "${fmtMinute(a)} to ${fmtMinute(b)}" })
        }
        UnverifiedHistoryCard(imp)
        Section("Export and backup")
        GCard(Modifier.fillMaxWidth()) {
            RowItem("Export history as CSV", "Share", "${all.size} days, opens in Excel or Sheets") {
                share(ctx, "solar-history-${LocalDate.now()}.csv", Backup.csv(all), "text/csv")
            }
            RowItem("Back up settings and history", "Share", "Includes daily energy history, meter labels, billing days, rate and monitoring preferences. Keep the file private.") {
                share(ctx, "solar-master-backup-${LocalDate.now()}.txt", Backup.encode(Store.allPrefs(), all), "text/plain")
            }
            RowItem("Restore from a backup", "Choose file", "Asks for your passcode. Automation settings are never restored.") { gate(true) { picker.launch(arrayOf("*/*")) } }
        }
        Section("History by month")
        val months = all.groupBy { it.date.take(7) }.toSortedMap(reverseOrder())
        if (months.isEmpty()) GCard(Modifier.fillMaxWidth()) { Text("Nothing stored yet. Days are saved as the app reads them.", color = C.dim, fontSize = 13.sp) }
        months.forEach { (m, list) ->
            GCard(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
                RowItem(m, "%.0f grid · %.0f solar".format(list.sumOf { it.gridUnits }, list.sumOf { it.pv }),
                    "${list.size} days · peak load ${list.maxOf { it.peakLoad }.toInt()} W") { open = if (open == m) null else m }
                if (open == m) list.sortedByDescending { it.date }.forEach { d ->
                    Text("${d.date.takeLast(2)}   grid %.1f   solar %.1f   load %.1f".format(d.gridUnits, d.pv, d.outLoad),
                        color = C.dim, fontSize = 12.sp, modifier = Modifier.padding(vertical = 2.dp))
                }
            }
        }
    }
}

data class ImportResult(val report: ImportReport?, val stored: Pair<History.Stored, Pair<Map<String, Int>, Map<String, Int>>>?, val error: String?)

private fun fmtMinute(m: Long): String =
    java.time.Instant.ofEpochSecond(m * 60).atZone(java.time.ZoneId.of("Asia/Karachi")).format(java.time.format.DateTimeFormatter.ofPattern("d MMM yyyy HH:mm"))

@Composable
private fun ImportSummary(r: ImportResult) {
    if (r.error != null) { Text(r.error, color = C.danger, fontSize = T.cap, modifier = Modifier.padding(top = 8.dp)); return }
    val rep = r.report ?: return
    Column(Modifier.padding(top = 8.dp)) {
        Text("Import summary", color = C.text, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)
        val st = r.stored
        RowItem("Files read", "${rep.files}")
        RowItem("Rows read", "${rep.rows}")
        RowItem("Rejected rows", "${rep.invalidRows}", if (rep.invalidRows > 0) "They could not be read and were left out" else null)
        RowItem("Repeated minutes", "${rep.duplicates}", "Same minute twice in the files; the first is kept")
        RowItem("Missing minutes", "${rep.missingMinutes}", "Longest gap ${rep.longestGapMin} min. Gaps are never filled in.")
        if (st != null) {
            RowItem("New minutes saved", "${st.first.added}")
            RowItem("Already on this phone", "${st.first.alreadyThere}", "Not saved again")
            if (st.first.conflicts > 0) RowItem("Conflicting minutes", "${st.first.conflicts}", "Readings differ from ones already stored, or repeat inside the file with different values; these minutes were not saved from this file")
            st.first.refused?.let { RowItem("Not imported", "", it) }
            RowItem("Modes seen", st.second.first.entries.joinToString("  ") { "${it.key}: ${it.value}" })
            RowItem("Fault codes seen", st.second.second.entries.joinToString("  ") { "${it.key}: ${it.value}" }, "Shown as sent. No meaning is assumed for a code.")
        }
        rep.problems.take(5).forEach { Text(it, color = C.warn, fontSize = T.cap) }
    }
}

/**
 * Readings recorded before equipment identity was kept, imported files, or readings taken after a credential change. They are shown
 * but not used for forecasts or battery learning until the owner confirms, once, that they came from the inverter installed now.
 */
@Composable
private fun UnverifiedHistoryCard(refresh: Any?) {
    val scope = rememberCoroutineScope()
    data class Pending(val minutes: Int, val sources: Int, val days: Int, val from: LocalDate?, val to: LocalDate?)
    var pending by remember { mutableStateOf<Pending?>(null) }
    var ask by remember { mutableStateOf(false) }
    var tick by remember { mutableIntStateOf(0) }
    var fromText by remember { mutableStateOf("") }
    var toText by remember { mutableStateOf("") }
    var result by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(refresh, tick) {
        pending = withContext(Dispatchers.IO) {
            runCatching {
                val db = History.meterDatabase() ?: return@runCatching null
                val kind = pk.nisar.solarmaster.core.HistoryIdentity.INVERTER
                val per = db.telemetry().perSource().associateBy { it.sourceKey }
                val src = pk.nisar.solarmaster.data.db.HistorySources.unverified(db, kind).mapNotNull { per[it.sourceKey] }.filter { it.rowCount > 0 }
                val zone = pk.nisar.solarmaster.core.MeterAccounting.zone
                fun day(minute: Long) = java.time.Instant.ofEpochSecond(minute * 60).atZone(zone).toLocalDate()
                val trusted = Store.trustedDays().map { it.date }.toSet()
                val days = Store.daysSnapshot().map { it.date }.filter { it !in trusted }.mapNotNull { runCatching { LocalDate.parse(it) }.getOrNull() }
                val dates = src.flatMap { listOf(day(it.firstMinute), day(it.lastMinute)) } + days
                Pending(src.sumOf { it.rowCount }, src.size, days.size, dates.minOrNull(), dates.maxOrNull()).takeIf { it.minutes > 0 || it.days > 0 }
            }.getOrNull()
        }
        pending?.let { if (fromText.isEmpty()) fromText = it.from?.toString().orEmpty(); if (toText.isEmpty()) toText = it.to?.toString().orEmpty() }
    }
    val p = pending ?: return
    GCard(Modifier.fillMaxWidth().padding(top = 8.dp), glow = C.warn) {
        Text("Older records waiting for your confirmation", color = C.text, fontSize = 14.sp)
        Text("${p.minutes} minutes of readings from ${p.sources} source(s) and ${p.days} daily totals are shown but not used for forecasts or learning, " +
            "because the app cannot tell whether they came from the inverter you have now.", color = C.dim, fontSize = 13.sp)
        Text("Confirm only the dates you know the current inverter was installed. Dates you leave out stay unconfirmed.", color = C.dim, fontSize = 12.sp)
        OutlinedTextField(fromText, { fromText = it.trim() }, label = { Text("From (YYYY-MM-DD)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(toText, { toText = it.trim() }, label = { Text("To (YYYY-MM-DD)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        result?.let { Text(it, color = C.dim, fontSize = 12.sp) }
        TextButton(onClick = { ask = true }, enabled = pk.nisar.solarmaster.core.DayBinding.Range.parse("$fromText..$toText") != null) {
            Text("These dates came from my current inverter")
        }
    }
    val range = pk.nisar.solarmaster.core.DayBinding.Range.parse("$fromText..$toText")
    if (ask && range != null) AlertDialog(onDismissRequest = { ask = false },
        title = { Text("Use ${range.from} to ${range.to} for learning?") },
        text = { Text("Confirm only if every reading and daily total in these dates came from the inverter installed now. On a linked " +
            "installation the confirmation is recorded for every phone. If the inverter was replaced, record the replacement in the " +
            "equipment book instead and leave these dates unconfirmed.") },
        confirmButton = { TextButton(onClick = {
            ask = false
            scope.launch(Dispatchers.IO) {
                val why = runCatching { pk.nisar.solarmaster.data.HistoryConfirmations.confirm(pk.nisar.solarmaster.core.HistoryIdentity.INVERTER, range) }
                    .getOrElse { it.message ?: "The confirmation could not be saved." }
                result = why ?: "Confirmed ${range.from} to ${range.to}."
                tick++
            }
        }) { Text("Confirm") } },
        dismissButton = { TextButton(onClick = { ask = false }) { Text("Not now") } })
}
