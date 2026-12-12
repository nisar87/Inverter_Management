package pk.nisar.solarmaster.ui

import android.app.Activity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.android.gms.auth.api.identity.Identity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pk.nisar.solarmaster.data.*

/**
 * LAI-08 / LAI-10: the owner authorises Google Drive once (drive.file only), writes down the recovery key shown once, and the app
 * archives on its own. Status shows the last verified backup, what is pending and any problem. On a new phone the same card
 * recovers an archive with the recovery key. Authorisation is always the owner's own action in Google's screen.
 */
@Composable
fun ArchiveCard() {
    if (Demo.on) return
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val st by ArchiveRepository.status.collectAsState()
    // Pairing may have changed the installation: the archive association is re-checked whenever this card is shown.
    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { ArchiveRepository.refreshStatus() } }
    var busy by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf<String?>(null) }
    var recoveryShown by remember { mutableStateOf<String?>(null) }
    var typedBack by remember { mutableStateOf("") }
    var keyNote by remember { mutableStateOf<String?>(null) }
    var wantRecover by remember { mutableStateOf(false) }
    // LAI-10: the owner confirms the installation the archive belongs to before anything is restored.
    var confirm by remember { mutableStateOf<Pair<RecoveryRepository.Review, kotlinx.coroutines.CompletableDeferred<Boolean>>?>(null) }
    var archives by remember { mutableStateOf<List<String>>(emptyList()) }
    var recoverKey by remember { mutableStateOf("") }
    var next by remember { mutableStateOf<String?>(null) }   // what to do once authorised: "setup" or "recover"

    fun afterAuth(action: String?) {
        Store.set("archive_drive_authorised", true)
        val svc = ArchiveRepository.service() ?: return
        busy = true
        scope.launch {
            when (action) {
                "setup" -> { val key = withContext(Dispatchers.IO) { runCatching { ArchiveRepository.setUp(svc, System.currentTimeMillis()) }.getOrNull() }
                    if (key == null) note = "Backups could not be set up (Google Drive, or this phone's secure storage, was not available). Nothing was saved. Try again later." else recoveryShown = key }
                "recover" -> { archives = withContext(Dispatchers.IO) { runCatching { ArchiveRepository.discover(svc).map { it.first } }.getOrDefault(emptyList()) }
                    wantRecover = true; if (archives.isEmpty()) note = "No Solar Master archive was found in this Google account." }
                else -> { ArchiveRepository.clearProblem(); note = "Google Drive connected again. Backups resume on their own." }
            }
            busy = false
        }
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { res ->
        if (res.resultCode == Activity.RESULT_OK) runCatching { Identity.getAuthorizationClient(ctx).getAuthorizationResultFromIntent(res.data) }
            .onSuccess { afterAuth(next) }.onFailure { note = "Google Drive was not authorised." }
        else note = "Google Drive was not authorised. Nothing changed."
    }
    fun authorise(action: String) {
        next = action
        Identity.getAuthorizationClient(ctx).authorize(GoogleAuth.request()).addOnSuccessListener { r ->
            if (r.hasResolution()) r.pendingIntent?.let { launcher.launch(IntentSenderRequest.Builder(it.intentSender).build()) } else afterAuth(action)
        }.addOnFailureListener { note = "Google authorisation is not available on this phone or for this app yet." }
    }

    Section("Backup to Google Drive (optional)")
    GCard(Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
        Text("Encrypted on this phone before upload; Google sees only unreadable files in a SolarMaster folder. Only files this app creates are " +
            "accessible to it. Keys, passwords and approvals are never backed up.", color = C.dim, fontSize = 13.sp)
        if (busy) Text("Working with Google Drive. This can take up to a minute. Please keep the app open and do not close it.", color = C.text, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp))
        if (st.configured) {
            if (Store.b("archive_key_unconfirmed", false) && recoveryShown == null) {
                Text("You have not confirmed your recovery key. Without it you cannot restore on a new phone. Make a new one and write it down.", color = C.warn, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp))
            }
            Text(st.lastVerifiedAt?.let { "Last verified backup: " + java.time.Instant.ofEpochMilli(it).atZone(pk.nisar.solarmaster.core.MeterAccounting.zone).toLocalDateTime().toString().replace('T', ' ').take(16) }
                ?: "No verified backup yet.", color = C.text, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp))
            st.pendingSince?.let { Text("Changes waiting since ${java.time.Instant.ofEpochMilli(it).atZone(pk.nisar.solarmaster.core.MeterAccounting.zone).toLocalDate()}", color = C.dim, fontSize = 13.sp) }
            st.problem?.let { Text(it, color = C.warn, fontSize = 13.sp) }
            st.verifiedThroughMs?.let { Text("Recoverable up to: " + java.time.Instant.ofEpochMilli(it).atZone(pk.nisar.solarmaster.core.MeterAccounting.zone).toLocalDateTime().toString().replace('T', ' ').take(16), color = C.dim, fontSize = 13.sp) }
            // LAI-FINAL-08: the owner can withdraw Google access at any time; backups pause, everything else keeps working.
            if (!Store.b("archive_drive_authorised", false)) Button(enabled = !busy, onClick = { authorise("reconnect") }, modifier = Modifier.padding(top = 6.dp)) { Text("Reconnect Google Drive") }
            else TextButton(enabled = !busy, onClick = {
                busy = true
                scope.launch {
                    withContext(Dispatchers.IO) { GoogleAuth.tokenOrNull(ctx)?.let { GoogleAuth.revoke(it); GoogleAuth.clearToken(ctx, it) } }
                    Store.set("archive_drive_authorised", false); ArchiveRepository.disconnected()
                    note = "Google access removed. The archive already on Drive stays there; nothing on this phone was deleted."; busy = false
                }
            }, contentPadding = PaddingValues(0.dp)) { Text("Disconnect Google Drive") }
            OutlinedButton(enabled = !busy && Store.b("archive_drive_authorised", false), onClick = {
                val svc = ArchiveRepository.service()
                if (svc == null) { note = "Google Drive is not connected. Tap Reconnect Google Drive first." } else {
                    busy = true
                    scope.launch {
                        val key = withContext(Dispatchers.IO) { runCatching { ArchiveRepository.newRecoveryKey(svc) }.getOrNull() }
                        if (key == null) note = "A new recovery key could not be made. Nothing changed; your old key still works. Try again later." else recoveryShown = key
                        busy = false
                    }
                }
            }, modifier = Modifier.padding(top = 6.dp)) { Text("Make a new recovery key") }
        } else Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(enabled = !busy, onClick = { authorise("setup") }) { Text("Set up backups") }
            OutlinedButton(enabled = !busy, onClick = { authorise("recover") }) { Text("Recover from Drive") }
        }
        note?.let { Text(it, color = C.dim, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp)) }
    }
    recoveryShown?.let { key -> AlertDialog(onDismissRequest = {}, title = { Text("Write down your recovery key") },
        text = { SecureWhileShown(); Column {
            Text("You need this key to restore on a new phone. It is shown only now and is not stored anywhere by the app. Write it on paper, then type it below to prove you have it.", fontSize = 13.sp)
            Text(key, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold, fontSize = 18.sp, modifier = Modifier.padding(top = 10.dp))
            OutlinedTextField(typedBack, { typedBack = it.take(40) }, label = { Text("Type the key from your paper") }, singleLine = true,
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Password),
                modifier = Modifier.padding(top = 8.dp))
            keyNote?.let { Text(it, color = C.warn, fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp)) }
        } },
        confirmButton = { TextButton(enabled = typedBack.isNotBlank() && !busy, onClick = {
            busy = true
            scope.launch {
                val ok = withContext(Dispatchers.IO) { runCatching { ArchiveRepository.confirmRecoveryKey(ArchiveRepository.service(), typedBack) }.getOrDefault(false) }
                busy = false
                if (ok) { recoveryShown = null; typedBack = ""; keyNote = null; note = "Recovery key confirmed. Backups run on their own once a day." }
                else keyNote = "That does not match the key above. Check your paper and try again."
            }
        }) { Text("Confirm key") } }) }
    if (wantRecover && archives.isNotEmpty()) AlertDialog(onDismissRequest = { wantRecover = false }, title = { Text("Recover from Google Drive") },
        text = { SecureWhileShown(); Column {
            Text("${archives.size} archive(s) found. Enter the recovery key you wrote down when backups were set up.", fontSize = 13.sp)
            OutlinedTextField(recoverKey, { recoverKey = it.take(40) }, label = { Text("Recovery key") }, singleLine = true,
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Password), modifier = Modifier.padding(top = 8.dp))
        } },
        confirmButton = { TextButton(enabled = recoverKey.isNotBlank() && !busy, onClick = {
            val svc = ArchiveRepository.service() ?: return@TextButton
            busy = true
            scope.launch {
                note = withContext(Dispatchers.IO) { runCatching {
                    val dir = java.io.File(ctx.cacheDir, "recover").apply { mkdirs() }
                    archives.firstNotNullOfOrNull { id -> ArchiveRepository.recover(svc, id, recoverKey, dir) { review ->
                        val answer = kotlinx.coroutines.CompletableDeferred<Boolean>()
                        confirm = review to answer
                        kotlinx.coroutines.runBlocking { answer.await() }.also { confirm = null }
                    }.takeIf { !it.startsWith("That recovery key") } }
                        ?: "That recovery key does not open any archive in this account."
                }.getOrElse { "The archive could not be read. Nothing was restored." } }
                busy = false; wantRecover = false; recoverKey = ""
            }
        }) { Text("Recover") } },
        dismissButton = { TextButton(onClick = { wantRecover = false }) { Text("Cancel") } })
    confirm?.let { (review, answer) -> AlertDialog(onDismissRequest = {}, title = { Text("Restore this installation?") },
        text = { Text(review.summary() + (if (review.installationMismatch) "\n\nThis archive belongs to another installation." else ""), fontSize = 13.sp) },
        confirmButton = { TextButton(onClick = { answer.complete(true) }) { Text(if (review.installationMismatch) "Restore anyway" else "Restore") } },
        dismissButton = { TextButton(onClick = { answer.complete(false) }) { Text("Cancel") } }) }
}


/** Blocks screenshots, screen recording and the Recents preview of the dialog it is placed in, while it is on screen (audit M-9). */
@Composable
fun SecureWhileShown() {
    val view = androidx.compose.ui.platform.LocalView.current
    DisposableEffect(view) {
        val w = (view.parent as? androidx.compose.ui.window.DialogWindowProvider)?.window
        w?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        onDispose { w?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE) }
    }
}
