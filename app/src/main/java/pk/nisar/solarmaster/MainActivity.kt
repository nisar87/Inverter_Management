package pk.nisar.solarmaster

import android.Manifest
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import pk.nisar.solarmaster.data.Store
import pk.nisar.solarmaster.service.Engine
import pk.nisar.solarmaster.ui.*

class MainActivity : androidx.fragment.app.FragmentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Store.init(this)
        pk.nisar.solarmaster.core.Commands.reconcileAfterRestart()
        setContent { SolarTheme { Root() } }
    }
}

@Composable
fun Root() {
    val ctx = LocalContext.current
    val v by Store.version.collectAsState()
    var tab by remember { mutableIntStateOf(0) }
    var settingsOpen by remember { mutableStateOf(false) }
    val hasKey = remember(v) { Store.apiKey.isNotEmpty() }

    val perm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= 33) perm.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
    LaunchedEffect(hasKey) {
        if (!hasKey) return@LaunchedEffect
        Engine.startService(ctx)
        pk.nisar.solarmaster.data.Updater.autoCheck(ctx)
        Engine.pollStatus(ctx)
        Engine.syncUsage(ctx)
        while (true) {
            delay(Store.pollSec * 1000L)
            if (!Engine.serviceRunning) { Engine.pollStatus(ctx); Engine.syncUsage(ctx) }
        }
    }

    Surface(Modifier.fillMaxSize(), color = C.bg) {
        if (!hasKey) { Onboarding(); return@Surface }
        Scaffold(
            containerColor = C.bg,
            bottomBar = {
                NavigationBar(containerColor = C.card) {
                    listOf(Ic.Home to "Home", Ic.Meters to "Meters", Ic.Energy to "Energy", Ic.Alerts to "Alerts", Ic.Control to "Control")
                        .forEachIndexed { i, (icon, label) ->
                            NavigationBarItem(
                                selected = tab == i && !settingsOpen,
                                onClick = { tab = i; settingsOpen = false },
                                icon = { AppIcon(icon, if (tab == i && !settingsOpen) C.text else C.dim, 24) },
                                label = { Text(label, fontSize = T.cap) },
                                colors = NavigationBarItemDefaults.colors(indicatorColor = C.accent.copy(alpha = 0.35f))
                            )
                        }
                }
            }
        ) { pad ->
            CompositionLocalProvider(LocalOpenSettings provides { settingsOpen = true }) {
            AppBackground(glow = Engine.status.value?.let { if (!it.gridOn) C.warn else null }) { Box(Modifier.padding(pad).fillMaxSize()) {
                if (settingsOpen) SettingsScreen(v) { settingsOpen = false }
                else when (tab) {
                    0 -> DashboardScreen(v, onSettings = { settingsOpen = true }, onMeters = { tab = 1 })
                    1 -> MetersScreen(v)
                    2 -> HistoryScreen(v)
                    3 -> AlertsScreen(v)
                    else -> ControlScreen(v)
                }
            } }
            }
        }
    }
}
