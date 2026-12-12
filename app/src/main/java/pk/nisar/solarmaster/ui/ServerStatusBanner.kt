package pk.nisar.solarmaster.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.DeviceLinkRepository
import pk.nisar.solarmaster.data.ServerInsightsRepository

/**
 * One-line server state with the applied settings version. Shows a warning banner when the server is stale or unreachable. Display only.
 * [extra] are short plain lines (backup, meter). [compact] leaves out the settings version line.
 */
@Composable
internal fun ServerStatusBanner(state: ServerState, decision: FallbackDecision?, appliedVersion: Long?, serverVersion: Long?,
                                extra: List<String> = emptyList(), compact: Boolean = false) {
    val warning = ServerBannerText.of(state, decision)
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp).testTag("server-status-banner")) {
        val name = when (state) { ServerState.CONNECTED -> "connected"; ServerState.STALE -> "stale"; ServerState.UNREACHABLE -> "unreachable" }
        Text(if (compact) "Server: $name" else "Server: $name · ${SettingsVersionView.label(appliedVersion, serverVersion)}", color = C.dim, fontSize = T.cap)
        if (warning != null) Text(warning, color = C.warn, fontSize = T.cap)
        for (line in extra) Text(line, color = C.warn, fontSize = T.cap)
    }
}

/** This phone's view of the server, from the existing link state. Never claims "connected" for old data. */
internal fun currentServerState(link: pk.nisar.solarmaster.data.LinkState): ServerState =
    ServerStateRules.classify(link.lastOkMono, link.error == null, false, android.os.SystemClock.elapsedRealtime())

/** Front page: shows nothing when all is fine (or no server is set up). Shows the banner only when something needs attention. */
@Composable
internal fun ServerAttentionBanner() {
    val link by DeviceLinkRepository.state.collectAsState()
    val backup by ServerInsightsRepository.backup.collectAsState()
    val meter by ServerInsightsRepository.meter.collectAsState()
    var tick by remember { mutableLongStateOf(0L) }
    LaunchedEffect(Unit) {
        while (true) {
            withContext(Dispatchers.IO) { runCatching { ServerInsightsRepository.refresh() } }
            delay(5 * 60_000L)
        }
    }
    LaunchedEffect(Unit) { while (true) { delay(15_000); tick++ } }
    val state = remember(link, tick) { currentServerState(link) }
    val lines = ServerAttention.lines(link.linked, state, backup, meter)
    if (lines.isEmpty()) return
    // Server state and its own warning text come from the existing rules. Extra lines are only for backup and meter.
    val extra = lines.filter { !it.startsWith("Server ") }
    ServerStatusBanner(state, if (state == ServerState.CONNECTED) null else OfflineFallback.decide(state, false, false, true), null, null, extra, compact = true)
}
