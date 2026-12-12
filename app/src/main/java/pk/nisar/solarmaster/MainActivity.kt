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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import pk.nisar.solarmaster.data.Store
import pk.nisar.solarmaster.service.Engine
import pk.nisar.solarmaster.ui.*

class MainActivity : androidx.fragment.app.FragmentActivity() {
    /** A `solarmaster://pair?...` link is only remembered; the owner confirms it on screen before anything is sent. */
    private fun handlePairingIntent(i: android.content.Intent?) {
        val data = i?.data?.toString() ?: return
        pk.nisar.solarmaster.core.PairingLinks.parse(data)?.let { pk.nisar.solarmaster.data.DeviceLinkRepository.incomingPairing.value = it }
    }
    override fun onNewIntent(intent: android.content.Intent) { super.onNewIntent(intent); handlePairingIntent(intent) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Store.init(this)
        val demo = intent?.getBooleanExtra("demo", false) == true
        if (demo) Demo.enter()
        val dark = if (intent?.hasExtra("dark") == true) intent.getBooleanExtra("dark", true) else null
        val start = intent?.getIntExtra("tab", 0) ?: 0
        // Screenshot tooling only: open a given sub-screen or the settings directly.
        val sub = intent?.getIntExtra("sub", 0) ?: 0
        val openSettings = intent?.getBooleanExtra("settings", false) == true
        handlePairingIntent(intent)
        setContent { if (dark != null) SolarTheme(dark) { Root(start, sub, openSettings) } else SolarTheme { Root(start, sub, openSettings) } }
    }
}

@Composable
fun Root(startTab: Int = 0, startSub: Int = 0, startSettings: Boolean = false) {
    val ctx = LocalContext.current
    val v by Store.version.collectAsState()
    val liveStatus by Engine.status.collectAsState()
    var tab by remember { mutableIntStateOf(startTab) }
    var activityStart by remember { mutableIntStateOf(if (startTab == 2) startSub else 0) }
    var energyStart by remember { mutableIntStateOf(if (startTab == 1) startSub else 0) }
    var settingsOpen by remember { mutableStateOf(startSettings) }
    // Detailed trail for support: which screen the owner was on (no readings, no values).
    LaunchedEffect(tab, settingsOpen) {
        pk.nisar.solarmaster.core.Diag.info(pk.nisar.solarmaster.core.DiagCat.APP, "nav.screen",
            ctx = mapOf("screen" to (if (settingsOpen) "settings" else when (tab) { 0 -> "home"; 1 -> "energy"; 3 -> "server"; else -> "activity" })))
    }
    val hasKey = remember(v) { Store.apiKey.isNotEmpty() }
    val paired = remember(v) { pk.nisar.solarmaster.data.DeviceLinkRepository.configured }
    val shown = hasKey || Demo.on || paired
    // A pairing link from the server page opens straight on the screen where the owner checks it and joins.
    val incomingLink by pk.nisar.solarmaster.data.DeviceLinkRepository.incomingPairing.collectAsState()
    LaunchedEffect(incomingLink) { if (incomingLink != null && shown) { tab = 3; settingsOpen = false } }

    val perm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= 33) perm.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
    LaunchedEffect(hasKey || paired) {
        if (!hasKey && !paired) return@LaunchedEffect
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
        if (!Store.secureOk) {
            val scope = rememberCoroutineScope()
            var retrying by remember { mutableStateOf(false) }
            Column(Modifier.padding(24.dp),verticalArrangement=Arrangement.Center) {
                Text("Secure storage unavailable",style=MaterialTheme.typography.titleLarge)
                Text("Unlock your phone and retry to access saved connections. Solar Master has paused credential access.")
                Button(enabled=!retrying,onClick={
                    retrying=true
                    scope.launch {
                        try { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { Store.openSecureStorage(ctx) } }
                        finally { retrying=false }
                    }
                }) { Text(if (retrying) "Checking…" else "Retry secure storage") }
            }
            return@Surface
        }
        if (!shown) { Onboarding(); return@Surface }
        Scaffold(
            containerColor = C.bg,
            bottomBar = {
                // Activity badge: alerts that arrived since the Activity tab was last open. Display only.
                var unseen by remember { mutableIntStateOf(0) }
                LaunchedEffect(tab, settingsOpen) {
                    while (true) {
                        val viewing = tab == 2 && !settingsOpen
                        if (viewing) Store.quiet("activity_seen_at", System.currentTimeMillis())
                        val seen = Store.l("activity_seen_at", 0L)
                        unseen = if (viewing) 0 else Store.alerts().count { it.time > seen }.coerceAtMost(99)
                        kotlinx.coroutines.delay(15_000)
                    }
                }
                NavigationBar(containerColor = C.card, tonalElevation = 0.dp) {
                    // Shown order: Home, Live, Energy, Activity. The numbers are the old tab numbers, so every link into a screen still works.
                    listOf(Triple(0, Ic.Home, "Home"), Triple(3, Ic.Pulse, "Live"), Triple(1, Ic.Energy, "Energy"), Triple(2, Ic.Alerts, "Activity"))
                        .forEach { (i, icon, label) ->
                            NavigationBarItem(
                                selected = tab == i && !settingsOpen,
                                onClick = { if (i != tab) { activityStart = 0; energyStart = 0 }; tab = i; settingsOpen = false },
                                icon = {
                                    if (i == 2 && unseen > 0) BadgedBox(badge = { Badge { Text(if (unseen > 9) "9+" else unseen.toString()) } }) {
                                        AppIcon(icon, if (tab == i && !settingsOpen) C.text else C.dim, 24)
                                    } else AppIcon(icon, if (tab == i && !settingsOpen) C.text else C.dim, 24)
                                },
                                label = { Text(label, fontSize = T.cap) },
                                colors = NavigationBarItemDefaults.colors(indicatorColor = C.accent.copy(alpha = 0.35f))
                            )
                        }
                }
            }
        ) { pad ->
            CompositionLocalProvider(LocalOpenSettings provides { settingsOpen = true }) {
            AppBackground(glow = liveStatus?.let { if (!it.gridOn) C.warn else null }) { Box(Modifier.padding(pad).fillMaxSize()) {
                if (settingsOpen) SettingsScreen(v) { settingsOpen = false }
                else when (tab) {
                    0 -> DashboardScreen(v, onSettings = { settingsOpen = true }, onMeters = { energyStart = 0; tab = 1 }, onMaintenance = { activityStart = 4; tab = 2 }, onForecast = { energyStart = 2; tab = 1 }, onBattery = { energyStart = 3; tab = 1 })
                    1 -> EnergyArea(v, onGear = { settingsOpen = true }, startTab = energyStart)
                    3 -> ServerWebScreen()
                    else -> ActivityArea(v, onGear = { settingsOpen = true }, startTab = activityStart)
                }
            } }
            }
        }
    }
}
