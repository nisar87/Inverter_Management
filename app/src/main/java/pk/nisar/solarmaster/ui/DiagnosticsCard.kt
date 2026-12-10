package pk.nisar.solarmaster.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import pk.nisar.solarmaster.data.*

/**
 * M02/M06: under the backup card: diagnostic reports (on by default once Drive is connected) and the state of the server's
 * credential vault copy in Drive. Both use the Google Drive access already given for backups; neither asks for anything else.
 */
@Composable
fun DiagnosticsAndVaultCard() {
    if (Demo.on) return
    val driveOk = Store.b("archive_drive_authorised", false)
    var diag by remember { mutableStateOf(DiagnosticsRepository.status()) }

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
        val vault = VaultRepository.status()
        Text("Credential vault", color = C.text, fontSize = 14.sp)
        Text(when {
            vault.seq > 0 -> "Your server's encrypted vault is kept in Drive (updated " +
                java.time.Instant.ofEpochMilli(vault.storedAt).atZone(pk.nisar.solarmaster.core.MeterAccounting.zone).toLocalDate() + "). Only the vault key opens it, on a server."
            vault.problem != null -> "The vault could not be stored yet; it is tried again daily."
            else -> "Set up on the server (node vault.js init). The controlling phone then keeps the encrypted vault in Drive by itself."
        }, color = C.dim, fontSize = 12.sp)
    }
}
