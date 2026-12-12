package pk.nisar.solarmaster.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import pk.nisar.solarmaster.core.*

/** One-line server state with the applied settings version. Shows a warning banner when the server is stale or unreachable. Display only. */
@Composable
internal fun ServerStatusBanner(state: ServerState, decision: FallbackDecision?, appliedVersion: Long?, serverVersion: Long?) {
    val warning = ServerBannerText.of(state, decision)
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp).testTag("server-status-banner")) {
        val name = when (state) { ServerState.CONNECTED -> "connected"; ServerState.STALE -> "stale"; ServerState.UNREACHABLE -> "unreachable" }
        Text("Server: $name · ${SettingsVersionView.label(appliedVersion, serverVersion)}", color = C.dim, fontSize = T.cap)
        if (warning != null) Text(warning, color = C.warn, fontSize = T.cap)
    }
}
