package pk.nisar.solarmaster.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pk.nisar.solarmaster.data.*

/**
 * M02/M06: two small owner controls under the backup card. Diagnostic reports (on by default once Drive is connected) and the
 * optional credential vault. Both use the Google Drive access already given for backups; neither asks for anything else.
 */
@Composable
fun DiagnosticsAndVaultCard() {
    if (Demo.on) return
    val scope = rememberCoroutineScope()
    val driveOk = Store.b("archive_drive_authorised", false)
    var diag by remember { mutableStateOf(DiagnosticsRepository.status()) }
    var busy by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf<String?>(null) }
    var shownKey by remember { mutableStateOf<String?>(null) }
    var askKey by remember { mutableStateOf(false) }
    var key by remember { mutableStateOf("") }

    Section("Diagnostics and credential vault")
    GCard(Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Send diagnostic reports", color = C.text, fontSize = 14.sp)
                Text("Errors and timings only — no keys, passwords, account details or readings — sealed so only the maintenance service can read them, " +
                    "in their own Drive folder.", color = C.dim, fontSize = 12.sp)
            }
            Switch(diag.enabled, { DiagnosticsRepository.enabled = it; diag = DiagnosticsRepository.status() })
        }
        Text(when {
            !diag.enabled -> "Off. Diagnostics stay on this phone only (at most 4 MB)."
            !diag.configured -> "This build has no maintenance key; diagnostics stay on this phone."
            !driveOk -> "Waiting for Google Drive (set up backups above)."
            diag.lastError != null -> "Last attempt did not finish; it is retried automatically."
            diag.lastUpload > 0 -> "Last sent: " + java.time.Instant.ofEpochMilli(diag.lastUpload).atZone(pk.nisar.solarmaster.core.MeterAccounting.zone).toLocalDateTime().toString().replace('T', ' ').take(16)
            else -> "Sent every 30 minutes, and soon after a serious error."
        } + if (diag.pendingBatches > 0) " (${diag.pendingBatches} waiting)" else "", color = C.dim, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))

        HorizontalDivider(Modifier.padding(vertical = 8.dp))
        Text("Credential vault (optional)", color = C.text, fontSize = 14.sp)
        Text("Keeps the inverter and breaker credentials encrypted in a separate Drive folder, opened only with its own recovery key. " +
            "It never restores control of the installation or any approval to switch.", color = C.dim, fontSize = 12.sp)
        Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!VaultRepository.on) OutlinedButton(enabled = driveOk && !busy, onClick = {
                busy = true
                scope.launch {
                    val r = withContext(Dispatchers.IO) { runCatching { ArchiveRepository.service()?.let { VaultRepository.setUp(it, System.currentTimeMillis()) } }.getOrNull() }
                    if (r == null) note = "Google Drive could not be reached. Try again later." else shownKey = r
                    busy = false
                }
            }) { Text("Turn on vault") } else Text("Vault is on; it updates itself when credentials change.", color = C.dim, fontSize = 12.sp)
            TextButton(enabled = driveOk && !busy, onClick = { askKey = true }) { Text("Restore credentials") }
        }
        note?.let { Text(it, color = C.dim, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp)) }
    }
    shownKey?.let { k -> AlertDialog(onDismissRequest = {}, title = { Text("Write down the vault key") },
        text = { Column {
            Text("This key opens the credential vault. It is different from the backup recovery key. Keep it apart from both; it is shown only now.", fontSize = 13.sp)
            Text(k, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold, fontSize = 18.sp, modifier = Modifier.padding(top = 10.dp))
        } },
        confirmButton = { TextButton(onClick = { shownKey = null; note = "Vault is on." }) { Text("I have written it down") } }) }
    if (askKey) AlertDialog(onDismissRequest = { askKey = false }, title = { Text("Restore credentials") },
        text = { OutlinedTextField(key, { key = it.take(40) }, label = { Text("Vault key") }, singleLine = true) },
        confirmButton = { TextButton(enabled = key.isNotBlank() && !busy, onClick = {
            busy = true
            scope.launch {
                note = withContext(Dispatchers.IO) { runCatching { ArchiveRepository.service()?.let { VaultRepository.restore(it, key).message } }.getOrNull() }
                    ?: "Google Drive could not be reached. Nothing changed."
                busy = false; askKey = false; key = ""
            }
        }) { Text("Restore") } },
        dismissButton = { TextButton(onClick = { askKey = false }) { Text("Cancel") } })
}
