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
    LaunchedEffect(Unit) { all = withContext(Dispatchers.IO) { History.all() } }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val text = withContext(Dispatchers.IO) { try { ctx.contentResolver.openInputStream(uri)?.bufferedReader()?.readText() } catch (e: Exception) { null } }
            val d = text?.let { Backup.decode(it) }
            if (d == null) note = "That file is not a Solar Master backup."
            else {
                Store.restorePrefs(d.prefs); Store.putDays(d.days)
                all = withContext(Dispatchers.IO) { History.all() }
                note = "Restored ${d.prefs.size} settings and ${d.days.size} days. The API key and passcode are not part of a backup; enter them again if needed."
            }
        }
    }

    Screen("Data", "History, export and backup", action = { Pill("← Back", C.dim, onClick = onBack) }) {
        note?.let { GCard(Modifier.fillMaxWidth().padding(bottom = 12.dp), glow = C.batt) { Text(it, color = C.text, fontSize = 13.sp) } }
        Section("Export and backup")
        GCard(Modifier.fillMaxWidth()) {
            RowItem("Export history as CSV", "Share", "${all.size} days, opens in Excel or Sheets") {
                share(ctx, "solar-history-${LocalDate.now()}.csv", Backup.csv(all), "text/csv")
            }
            RowItem("Back up settings and history", "Share", "A text file. The API key and passcode are left out on purpose.") {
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
