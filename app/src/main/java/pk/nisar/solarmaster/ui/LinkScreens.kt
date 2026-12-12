package pk.nisar.solarmaster.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pk.nisar.solarmaster.core.AiEvidence
import pk.nisar.solarmaster.core.LocalReport
import pk.nisar.solarmaster.data.DeviceLinkRepository
import pk.nisar.solarmaster.data.Store

/** Optional link to your own server so several phones agree on one instruction and only one acts as the controller. */
@Composable
fun PhonesScreen() {
    val scope = rememberCoroutineScope()
    val link by DeviceLinkRepository.state.collectAsState()
    var url by remember { mutableStateOf(Store.s("server_url", "")) }
    var pass by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var msg by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { if (DeviceLinkRepository.configured) kotlinx.coroutines.withContext(Dispatchers.IO) { DeviceLinkRepository.sync() } }
    Screen("Phones", null) {
        StatusBanner(Kind.Info, "Optional", "Everything works on one phone without this. Linking is only for sharing your choice between phones. Nothing is switched yet.", modifier = Modifier.padding(bottom = 12.dp))
        GCard(Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
            Text("This phone", color = C.dim, fontSize = T.cap)
            Text(roleText(link.role(DeviceLinkRepository.monoClock())), color = C.text, fontSize = T.body, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 4.dp))
            link.error?.let { Text(it, color = C.warn, fontSize = T.cap, modifier = Modifier.padding(top = 4.dp)) }
            link.status?.let { s ->
                Text("Shared choice: ${intentText(s.intentMode)}", color = C.dim, fontSize = T.cap, modifier = Modifier.padding(top = 4.dp))
                Text("Controller: " + (s.controllerId ?: "none"), color = C.dim, fontSize = T.cap)
            }
        }
        if (!DeviceLinkRepository.configured) {
            GCard(Modifier.fillMaxWidth().padding(bottom = 12.dp)) { JoinInstallation() }
            var adv by remember { mutableStateOf(false) }
            GCard(Modifier.fillMaxWidth().padding(bottom = 12.dp), onClick = { adv = !adv }) {
                Text(if (adv) "Hide advanced" else "Advanced: link with address and passcode", color = C.dim, fontSize = T.cap)
            }
            if (adv) GCard(Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
                Text("Link this phone as the owner", color = C.text, fontWeight = FontWeight.SemiBold)
                Text("Works only for a server with a public https certificate. For your own server use the Live tab.", color = C.dim, fontSize = T.cap)
                OutlinedTextField(value = url, onValueChange = { url = it.take(200) }, label = { Text("Server address (https://…)") }, singleLine = true, modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
                OutlinedTextField(value = name, onValueChange = { name = it.take(40) }, label = { Text("Name for this phone") }, singleLine = true, modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
                OutlinedTextField(value = pass, onValueChange = { pass = it.take(100) }, label = { Text("Owner passcode (not saved)") }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
                Pill(if (busy) "Linking…" else "Link", C.accent, Modifier.padding(top = 10.dp)) {
                    if (!busy && url.isNotBlank() && pass.isNotEmpty() && name.isNotBlank()) {
                        busy = true
                        scope.launch(Dispatchers.IO) {
                            val r = DeviceLinkRepository.enroll(url, pass, name)
                            if (r == null) DeviceLinkRepository.sync()
                            pass = ""; msg = r ?: "Linked."; busy = false
                        }
                    }
                }
                msg?.let { Text(it, color = C.dim, fontSize = T.cap, modifier = Modifier.padding(top = 6.dp)) }
            }
        } else {
            GCard(Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
                Text("Roles", color = C.text, fontWeight = FontWeight.SemiBold)
                Text("Only the controller may act automatically, and only while the server confirms it. If this phone loses the server it stops acting until it is confirmed again.", color = C.dim, fontSize = T.cap, modifier = Modifier.padding(top = 4.dp))
                Row(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Pill("Refresh", C.accentSoft) { scope.launch(Dispatchers.IO) { DeviceLinkRepository.sync() } }
                    Pill("Unlink this phone", C.warn) { DeviceLinkRepository.unlink(); msg = null }
                }
                AddPhone()
                ManagePhones()
                StandaloneAndConflicts()
                Text("Choosing who is the controller is done by the owner from the server, not from here.", color = C.dim, fontSize = T.cap, modifier = Modifier.padding(top = 6.dp))
            }
        }
    }
}

/** Reports written by the optional advisor. Each report states which numbers it was given. Nothing here makes a decision. */
@Composable
fun ReportsScreen() {
    val scope = rememberCoroutineScope()
    val link by DeviceLinkRepository.state.collectAsState()
    var auto by remember { mutableStateOf(Store.b("ai_auto", false)) }
    var msg by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { if (DeviceLinkRepository.configured) kotlinx.coroutines.withContext(Dispatchers.IO) { DeviceLinkRepository.refreshAi() } }
    Screen("Reports", null) {
        StatusBanner(Kind.Info, "Advice only", "Reports explain your numbers. They cannot change any setting or switch anything.", modifier = Modifier.padding(bottom = 12.dp))
        // AUD-11: without the optional AI (off, paused, unreachable, or no server) the phone still summarises each completed period itself.
        val aiReady = DeviceLinkRepository.configured && link.ai?.let { it.enabled && it.suspended == null } == true
        if (!aiReady) LocalSummaries()
        if (!DeviceLinkRepository.configured) return@Screen
        GCard(Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
            val a = link.ai
            Text(when { a == null -> "AI status unknown"; !a.enabled -> "AI is switched off at the server"; a.suspended != null -> "AI is paused"; else -> "AI is on" }, color = C.text, fontWeight = FontWeight.SemiBold)
            a?.let { Text("Used this month: ${money(it.spentMicroUsd)} of ${money(it.capMicroUsd)}", color = C.dim, fontSize = T.cap, modifier = Modifier.padding(top = 4.dp)) }
            Text("Only totals and flags are sent: energy numbers, battery limits and meter balance. No names, places, bills or device ids.", color = C.dim, fontSize = T.cap, modifier = Modifier.padding(top = 4.dp))
            link.aiError?.let { Text(it, color = C.warn, fontSize = T.cap, modifier = Modifier.padding(top = 4.dp)) }
            SwitchItem("Analyse automatically", "Daily and weekly, when a day or week is complete. Off unless you turn it on.", auto) { auto = it; Store.set("ai_auto", it) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AiEvidence.latestPeriods(java.time.LocalDate.now(java.time.ZoneId.of("Asia/Karachi"))).forEach { r ->
                    Pill(r.kind.replaceFirstChar { it.uppercase() }, C.accentSoft) {
                        scope.launch(Dispatchers.IO) { msg = DeviceLinkRepository.requestReport(r) }
                    }
                }
            }
            msg?.let { Text(it, color = C.dim, fontSize = T.cap, modifier = Modifier.padding(top = 6.dp)) }
        }
        if (link.reports.isEmpty()) EmptyState(Ic.Pulse, "No reports yet.")
        link.reports.forEach { r ->
            GCard(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
                Text(r.key, color = C.dim, fontSize = T.cap)
                Text(r.summary, color = C.text, fontSize = T.body, modifier = Modifier.padding(top = 4.dp))
                r.findings.forEach { (t, d) -> Text("• $t: $d", color = C.text, fontSize = T.cap, modifier = Modifier.padding(top = 4.dp)) }
                Text("Figures it was given: " + r.evidence.joinToString(", ") { (k, v) -> "$k $v" }.ifEmpty { r.evidenceUsed.joinToString(", ").ifEmpty { "none" } },
                    color = C.dim, fontSize = T.cap, modifier = Modifier.padding(top = 4.dp))
            }
        }
    }
}

private fun money(micro: Long) = String.format(java.util.Locale.US, "$%.2f", micro / 1_000_000.0)

/** Master phone only: a short-lived, single-use code for another phone. It carries no key of any kind. */
@Composable
private fun AddPhone() {
    val scope = rememberCoroutineScope()
    val link by DeviceLinkRepository.state.collectAsState()
    var code by remember { mutableStateOf<pk.nisar.solarmaster.core.PairingCode?>(null) }
    var msg by remember { mutableStateOf<String?>(null) }
    if (link.role(DeviceLinkRepository.monoClock()) != pk.nisar.solarmaster.core.DeviceRole.CONTROLLER) return
    Text("Add a phone", color = C.text, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 12.dp))
    Text("Creates a code that works once for five minutes. The other phone needs nothing else.", color = C.dim, fontSize = T.cap)
    Pill("Create code", C.accent, Modifier.padding(top = 6.dp)) {
        scope.launch(Dispatchers.IO) {
            val r = DeviceLinkRepository.linkOrNull()?.createPairingCode()
            code = r?.value; msg = if (r?.value == null) "A code could not be made (${r?.reason ?: "not linked"})." else null
        }
    }
    code?.let { c ->
        val text = c.link ?: c.code
        val qr = remember(text) { runCatching { pk.nisar.solarmaster.core.Qr.encode(text) }.getOrNull() }
        if (qr != null) androidx.compose.foundation.Canvas(Modifier.padding(top = 8.dp).size(220.dp)) {
            val cell = size.width / qr.size
            drawRect(androidx.compose.ui.graphics.Color.White)
            for (y in 0 until qr.size) for (x in 0 until qr.size) if (qr[x, y]) drawRect(androidx.compose.ui.graphics.Color.Black, androidx.compose.ui.geometry.Offset(x * cell, y * cell), androidx.compose.ui.geometry.Size(cell + 0.5f, cell + 0.5f))
        }
        Text("Scan this with the other phone's camera, or type the link below.", color = C.dim, fontSize = T.cap, modifier = Modifier.padding(top = 4.dp))
        androidx.compose.foundation.text.selection.SelectionContainer { Text(text, color = C.text, fontSize = T.cap, modifier = Modifier.padding(top = 6.dp)) }
    }
    msg?.let { Text(it, color = C.warn, fontSize = T.cap) }
}

/** Who is in the household, who is the master, and the safe ways to change that. Revoking and recovery need the owner passcode. */
@Composable
private fun ManagePhones() {
    val scope = rememberCoroutineScope()
    val link by DeviceLinkRepository.state.collectAsState()
    var phones by remember { mutableStateOf<List<pk.nisar.solarmaster.core.PhoneInfo>>(emptyList()) }
    var handover by remember { mutableStateOf<String?>(null) }
    var accept by remember { mutableStateOf("") }
    var pass by remember { mutableStateOf("") }
    var recovery by remember { mutableStateOf<String?>(null) }
    var msg by remember { mutableStateOf<String?>(null) }
    val me = link.status?.you
    val iAmMaster = link.role(DeviceLinkRepository.monoClock()) == pk.nisar.solarmaster.core.DeviceRole.CONTROLLER
    fun reload() { scope.launch(Dispatchers.IO) { phones = DeviceLinkRepository.linkOrNull()?.phones()?.value ?: phones } }
    LaunchedEffect(link.lastOkMono) { reload() }
    Text("Phones in this installation", color = C.text, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 14.dp))
    phones.filter { !it.revoked }.forEach { p ->
        Text((p.name.ifBlank { p.id }) + (if (p.controller) " — master" else "") + (if (p.id == me) " (this phone)" else ""), color = C.text, fontSize = T.cap, modifier = Modifier.padding(top = 4.dp))
        if (iAmMaster && !p.controller) Pill("Make this the master", C.accentSoft, Modifier.padding(top = 2.dp)) {
            scope.launch(Dispatchers.IO) { val r = DeviceLinkRepository.linkOrNull()?.beginTransfer(p.id); handover = r?.value; msg = if (r?.value == null) "Could not start the hand-over (${r?.reason})." else null }
        }
    }
    handover?.let { n ->
        Text("Hand-over code (type it on the other phone within a few minutes):", color = C.dim, fontSize = T.cap, modifier = Modifier.padding(top = 6.dp))
        androidx.compose.foundation.text.selection.SelectionContainer { Text(n, color = C.text, fontSize = T.body) }
        Pill("Cancel hand-over", C.warn, Modifier.padding(top = 4.dp)) { scope.launch(Dispatchers.IO) { DeviceLinkRepository.linkOrNull()?.cancelTransfer(); handover = null } }
    }
    if (!iAmMaster) {
        OutlinedTextField(value = accept, onValueChange = { accept = it.trim().take(40) }, label = { Text("Hand-over code from the master phone") }, singleLine = true, modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
        Pill("Become the master", C.accent, Modifier.padding(top = 6.dp)) {
            if (accept.isNotEmpty()) scope.launch(Dispatchers.IO) {
                val r = DeviceLinkRepository.linkOrNull()?.acceptTransfer(accept)
                msg = if (r?.ok == true) "This phone is now the master." else "The code was not accepted."
                if (r?.ok == true) { accept = ""; DeviceLinkRepository.sync() }
            }
        }
    }
    Text("Owner actions (passcode, not saved)", color = C.text, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 14.dp))
    Text("Use these to remove a lost phone, to give a reinstalled phone a new code, or to choose a new master when the old one is gone.", color = C.dim, fontSize = T.cap)
    OutlinedTextField(value = pass, onValueChange = { pass = it.take(100) }, label = { Text("Owner passcode") }, singleLine = true, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
    phones.filter { !it.revoked }.forEach { p ->
        Text(p.name.ifBlank { p.id }, color = C.dim, fontSize = T.cap, modifier = Modifier.padding(top = 6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Pill("Revoke", C.warn) { if (pass.isNotEmpty()) scope.launch(Dispatchers.IO) { val r = DeviceLinkRepository.ownerAction(pass, "/api/authority/revoke", org.json.JSONObject().put("deviceId", p.id)); msg = r.message; reload() } }
            Pill("Recovery code", C.accentSoft) { if (pass.isNotEmpty()) scope.launch(Dispatchers.IO) { val r = DeviceLinkRepository.ownerAction(pass, "/api/authority/pair", org.json.JSONObject().put("replace", p.id)); recovery = r.json?.optString("link")?.ifEmpty { null } ?: r.json?.optString("code"); msg = r.message } }
            if (!p.controller) Pill("Make master (old one lost)", C.warn) { if (pass.isNotEmpty()) scope.launch(Dispatchers.IO) { val r = DeviceLinkRepository.ownerAction(pass, "/api/authority/takeover", org.json.JSONObject().put("to", p.id).put("acknowledged", true)); msg = r.message; reload(); DeviceLinkRepository.sync() } }
        }
    }
    recovery?.let { Text("Recovery code for that phone (works once, five minutes):", color = C.dim, fontSize = T.cap, modifier = Modifier.padding(top = 6.dp)); androidx.compose.foundation.text.selection.SelectionContainer { Text(it, color = C.text, fontSize = T.cap) } }
    msg?.let { Text(it, color = C.dim, fontSize = T.cap, modifier = Modifier.padding(top = 6.dp)) }
}

/** Leaving the installation on purpose, and the disagreements the shared data could not settle on its own. */
@Composable
private fun StandaloneAndConflicts() {
    val scope = rememberCoroutineScope()
    var conflicts by remember { mutableStateOf<List<pk.nisar.solarmaster.core.SyncConflict>>(emptyList()) }
    var msg by remember { mutableStateOf<String?>(null) }
    var confirm by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { conflicts = withContext(Dispatchers.IO) { DeviceLinkRepository.syncConflicts() } }
    if (conflicts.isNotEmpty()) {
        Text("Needs your attention", color = C.warn, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 14.dp))
        conflicts.takeLast(8).forEach { Text("${it.table}: ${it.reason} (${it.key})", color = C.dim, fontSize = T.cap, modifier = Modifier.padding(top = 2.dp)) }
        Text("These were not merged or deleted. Nothing was counted twice.", color = C.dim, fontSize = T.cap)
    }
    Text("Use this phone on its own", color = C.text, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 14.dp))
    Text("A phone that has joined an installation stays linked to its authority. Reconnect or request recovery; standalone use requires a separately commissioned isolated installation.", color = C.dim, fontSize = T.cap)
    if (!confirm) Pill("Check standalone eligibility", C.warn, Modifier.padding(top = 4.dp)) { confirm = true }
    else Pill("Check whether standalone is allowed", C.warn, Modifier.padding(top = 4.dp)) { scope.launch(Dispatchers.IO) { msg = DeviceLinkRepository.useStandalone() ?: "This phone now works on its own."; confirm = false } }
    msg?.let { Text(it, color = C.warn, fontSize = T.cap) }
}


/** AUD-11: summaries made on this phone from the same sanitized evidence, with no network call and no cost. */
@Composable
private fun LocalSummaries() {
    var rows by remember { mutableStateOf<List<String>>(emptyList()) }
    LaunchedEffect(Unit) {
        rows = kotlinx.coroutines.withContext(Dispatchers.IO) {
            val today = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Karachi"))
            val days = Store.trustedDays()
            AiEvidence.latestPeriods(today).mapNotNull { r -> runCatching { LocalReport.summary(r, AiEvidence.forRequest(r, days, today)) }.getOrNull() }
        }
    }
    GCard(Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
        Text("Summary on this phone", color = C.text, fontWeight = FontWeight.SemiBold)
        Text("Made here from your own numbers, without AI and without any cost.", color = C.dim, fontSize = T.cap)
        if (rows.isEmpty()) Text("Not enough complete days yet.", color = C.dim, fontSize = T.cap, modifier = Modifier.padding(top = 6.dp))
        rows.forEach { Text(it, color = C.text, fontSize = T.cap, modifier = Modifier.padding(top = 6.dp)) }
    }
}
