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
import pk.nisar.solarmaster.core.AiEvidence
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
            GCard(Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
                Text("Link this phone as the owner", color = C.text, fontWeight = FontWeight.SemiBold)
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
        if (!DeviceLinkRepository.configured) { EmptyState(Ic.Pulse, "Link this phone to your server in Phones to see reports."); return@Screen }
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
        androidx.compose.foundation.text.selection.SelectionContainer { Text(c.link ?: c.code, color = C.text, fontSize = T.cap, modifier = Modifier.padding(top = 6.dp)) }
    }
    msg?.let { Text(it, color = C.warn, fontSize = T.cap) }
}
