package pk.nisar.solarmaster.ui

import androidx.compose.material3.*
import androidx.compose.runtime.*
import kotlinx.coroutines.*
import pk.nisar.solarmaster.core.LoadIntelligence
import pk.nisar.solarmaster.data.LoadRepository
import pk.nisar.solarmaster.data.Store

/** [clock], [sourceOverride] and [snapshotOverride] exist so tests can fix time and installation identity; production uses the defaults. */
@Composable
fun LoadsScreen(clock: () -> Long = { System.currentTimeMillis() }, sourceOverride: String? = null, snapshotOverride: pk.nisar.solarmaster.data.LoadSnapshot? = null) {
    val live by LoadRepository.state.collectAsState()
    val snapshot = snapshotOverride ?: live
    val version by Store.version.collectAsState()
    val source = remember(version, sourceOverride) { sourceOverride ?: Store.loadGeneration() }
    val confirmed = remember(version) { LoadRepository.comparable() }
    val scope = rememberCoroutineScope()
    var now by remember { mutableLongStateOf(clock()) }
    var notice by remember(source) { mutableStateOf("") }
    var action by remember(source) { mutableStateOf("") }
    LaunchedEffect(Unit) { while (true) { now = clock(); delay(5_000) } }
    val grid = snapshot.grid?.takeIf { snapshot.source == source && now-it.atMs in 0..LoadIntelligence.MAX_GAP_MS }
    Screen("Load observations", null) {
        if (Demo.on) {
            Text("Demo · Load observations require a connected installation.", color=C.text)
        } else {
            Text(grid?.watts?.let { "Whole-house demand  ${it.toInt()} W" } ?: "Whole-house demand unavailable", color=C.text)
            val external = snapshot.external?.takeIf { grid != null && confirmed }
            if (external != null) {
                Text("Inverter AC input  ${snapshot.inputW?.toInt()} W", color=C.text)
                Text("Estimated external load  ${external.watts.toInt()} ± ${external.toleranceW.toInt()} W", color=C.text)
                Text(when(snapshot.pattern) {
                    true -> "Similar to your labelled pump-on observations"
                    false -> "Similar to your labelled background demand"
                    null -> "Appliance identity uncertain"
                }, color=C.dim)
            }
            if (grid != null) snapshot.anomaly?.let {
                Text("Unusual demand for ${it.observedMinutes} min · ${it.latestW.toInt()} W against ${it.referenceW.toInt()} W across ${it.referenceDays} comparison days.", color=C.warn)
            }
            TextButton(onClick={ action=if (confirmed) "Clear confirmation" else "Confirm installation" },
                enabled=Store.tuyaId.isNotBlank() && Store.apiKey.isNotBlank()) {
                Text(if (confirmed) "Review or clear setup" else "Set up load comparison")
            }
            if (confirmed) {
                Text("Label the last four minutes only if you observed normal operation throughout.", color=C.dim)
                listOf("Label pump off","Label pump on").forEach { label ->
                    TextButton(onClick={action=label},enabled=external!=null) { Text(label) }
                }
            }
            if (snapshot.source == source && snapshot.episodes.isNotEmpty()) {
                Text("Recent pump-like demand", color=C.text)
                snapshot.episodes.forEach { event ->
                    val duration = (event.throughMs-event.fromMs)/60_000
                    val day = java.time.Instant.ofEpochMilli(event.fromMs)
                        .atZone(pk.nisar.solarmaster.core.MeterAccounting.zone)
                        .format(java.time.format.DateTimeFormatter.ofPattern("d MMM HH:mm"))
                    val cost = event.costAt(Store.f("rate",Float.NaN).toDouble())
                    Text("$day · $duration min observed · ${"%.3f".format(event.energyWh/1000)} kWh estimated", color=C.dim)
                    cost?.let { Text("At your current rate: Rs %.2f–%.2f".format(it.start,it.endInclusive),color=C.dim) }
                }
                Text("Estimates cover sampled intervals and are already included in whole-house consumption.", color=C.dim)
            }
            if (snapshot.source == source) snapshot.durationAlerts.forEach { a ->
                val at = java.time.Instant.ofEpochMilli(a.fromMs).atZone(pk.nisar.solarmaster.core.MeterAccounting.zone)
                    .format(java.time.format.DateTimeFormatter.ofPattern("d MMM HH:mm"))
                Text("Long pump-like run · $at",color=C.warn)
                Text("Observed at least ${a.observedMin} min; your earlier runs typically lasted ${a.typicalMin} min (alert level ${a.thresholdMin} min, from ${a.referenceEpisodes} runs). " +
                    "Power alone cannot show what caused it, so check the pump and tank.",color=C.dim)
                TextButton(onClick={
                    scope.launch {
                        try { withContext(Dispatchers.IO) { LoadRepository.acknowledgeDuration(source,a.fromMs) } }
                        catch(e:Exception) { notice="Could not acknowledge this alert." }
                    }
                }) { Text("Acknowledge long run") }
            }
            if (snapshot.source == source) snapshot.demandEvents.firstOrNull { !it.acknowledged }?.let { event ->
                val at = java.time.Instant.ofEpochMilli(event.throughMs).atZone(pk.nisar.solarmaster.core.MeterAccounting.zone)
                    .format(java.time.format.DateTimeFormatter.ofPattern("d MMM HH:mm"))
                Text("Unusual demand · $at",color=C.warn)
                Text("Peak ${event.peakW.toInt()} W. The same hour normally averaged around ${event.referenceW.toInt()} W across ${event.referenceDays} reference days.",color=C.dim)
                TextButton(onClick={
                    scope.launch {
                        try { withContext(Dispatchers.IO) { LoadRepository.acknowledge(source,event.fromMs) } }
                        catch(e:Exception) { notice="Could not acknowledge this observation." }
                    }
                }) { Text("Acknowledge observation") }
            }
            snapshot.error?.let { Text(it,color=C.warn) }
            if (notice.isNotEmpty()) Text(notice,color=C.dim)
        }
    }
    if (action.isNotEmpty()) AlertDialog(onDismissRequest={action=""},title={ Text(action) },text={
        Text(when(action) {
            "Confirm installation" -> "Confirm that all grid loads pass through this breaker, the pump is outside the inverter, and AC input watts measure real power from the same supply. Other appliances can contribute to the difference."
            "Clear confirmation" -> "Clear the pump training labels and disable paired load comparison?"
            else -> "Confirm that the pump was in this state throughout the last four minutes and other external loads were stable."
        })
    },confirmButton={ TextButton(onClick={
        val choice=action
        action=""
        scope.launch {
            notice=try {
                withContext(Dispatchers.IO) {
                    require(Store.loadGeneration()==source) { "Installation changed. Review setup again." }
                    when(choice) {
                        "Confirm installation" -> LoadRepository.confirmComparable(true)
                        "Clear confirmation" -> LoadRepository.confirmComparable(false)
                        else -> LoadRepository.labelRecent(source,choice=="Label pump on")
                    }
                }
                "Saved. The next observation will use this setup."
            } catch(e:Exception) { e.message ?: "Unable to save." }
        }
    }) { Text("Confirm") } },dismissButton={ TextButton(onClick={action=""}) { Text("Cancel") } })
}
