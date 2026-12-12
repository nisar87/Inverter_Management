package pk.nisar.solarmaster.service

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.Store
import pk.nisar.solarmaster.data.db.BreakerRow
import pk.nisar.solarmaster.data.db.History
import java.net.NetworkInterface
import java.time.LocalDate
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/** What the app knows about the whole-house breaker right now. */
data class BreakerState(val reading: BreakerReading?, val readAt: Long, val freshness: TuyaDecode.Freshness, val error: String?,
    val generation: String = "", val attemptedAt: Long = readAt)

/**
 * Reads the breaker every minute or so: refresh (DPS 106), wait, query. It never switches the breaker. Each reading is stored,
 * and the energy counter goes into the meter ledger against the meter in use.
 */
object TuyaMonitor {
    val state = MutableStateFlow(BreakerState(null, 0, TuyaDecode.Freshness.UNKNOWN, null))
    private val mutex = Mutex()
    private var prev: BreakerReading? = null
    private var fails = 0
    @Volatile private var lastPoll = 0L

    val configured: Boolean get() = Store.ready && Store.b("tuya_on", false) && Store.tuyaId.isNotEmpty() && Store.tuyaKey.length == 16 && Store.s("tuya_ip", "").isNotEmpty()

    suspend fun poll(ctx: android.content.Context, force: Boolean = false) = withContext(Dispatchers.IO) {
        if (!pk.nisar.solarmaster.data.DeviceLinkRepository.vendorAllowed()) return@withContext   // only the master talks to the breaker
        if (!configured) {
            state.value = BreakerState(null, 0, TuyaDecode.Freshness.UNKNOWN, "Breaker not configured")
            return@withContext
        }
        mutex.withLock {
            if(!pk.nisar.solarmaster.data.DeviceLinkRepository.vendorAllowed())return@withLock
            val now = System.currentTimeMillis()
            if (!force && now - lastPoll in 0..54_999L) return@withLock
            lastPoll = now
            val generation = Store.loadGeneration()
            try {
                var answered = false
                val deviceId = Store.tuyaId
                val localKey = Store.tuyaKey
                val dps = TuyaSocket(Store.s("tuya_ip", "")).use { sock ->
                    val s = TuyaSession(sock, deviceId, localKey)
                    s.connect()
                    check(pk.nisar.solarmaster.data.DeviceLinkRepository.vendorAllowed())
                    answered = if (Store.b("tuya_refresh", true)) try { s.refresh() } catch (e: Exception) { false } else false   // the one allowed write; owner can turn it off (audit M-1)
                    delay(1500)
                    check(pk.nisar.solarmaster.data.DeviceLinkRepository.vendorAllowed())
                    s.query()
                }
                val received = System.currentTimeMillis()
                if (!pk.nisar.solarmaster.data.DeviceLinkRepository.mayRunAutonomous() || generation != Store.loadGeneration() || deviceId != Store.tuyaId || localKey != Store.tuyaKey || !configured) {
                    state.value = BreakerState(null, 0, TuyaDecode.Freshness.UNKNOWN, "Breaker configuration changed")
                    return@withLock
                }
                // A partial reply must not refresh previously cached data points.
                val r = TuyaDecode.decode(dps)
                val fresh = TuyaDecode.freshness(prev, r, answered, received - now)
                prev = r; fails = 0
                state.value = BreakerState(r, received, fresh, null, generation, received)
                History.saveBreaker(BreakerRow("", received / 1000, r.importRaw, r.closed, r.watts, r.volts, r.amps, r.powerFactor, r.faultBits,
                    r.prepaidKwh?.let { Math.round(it * 10) }, fresh.name))
                val raw = r.importRaw
                if (raw != null && answered && fresh in setOf(TuyaDecode.Freshness.FRESH, TuyaDecode.Freshness.UNCHANGED)) {
                    // Use the start of the transaction as the conservative observation time.
                    pk.nisar.solarmaster.data.db.MeterRepository.observe(raw, now, deviceId)
                }
            } catch (e: Exception) {
                fails++
                pk.nisar.solarmaster.core.Diag.warn(pk.nisar.solarmaster.core.DiagCat.TUYA, "breaker.read", ctx = mapOf("consecutiveFailures" to fails), error = e)
                // GAP-17: never scan the network on its own. After repeated failures the owner is told and can search from Settings.
                state.value = BreakerState(null, 0, TuyaDecode.Freshness.STALE,
                    if (fails >= 3) "Cannot reach the breaker. If its address changed, use Settings → Find the breaker again." else "Cannot reach the breaker",
                    generation, now)
            }
        }
    }

    /**
     * Owner-initiated only (GAP-17): looks for the breaker on this phone's /24 network; only a device that holds the same local key passes
     * the handshake. Hosts are first checked for the Tuya port, so the handshake goes only to devices that offer it.
     */
    fun findAgain(): String? {
        if (!pk.nisar.solarmaster.data.DeviceLinkRepository.vendorAllowed()) return null
        val me = try {
            NetworkInterface.getNetworkInterfaces().toList().flatMap { it.inetAddresses.toList() }
                .firstOrNull { it is java.net.Inet4Address && it.isSiteLocalAddress }?.hostAddress
        } catch (e: Exception) { null } ?: return null
        val prefix = me.substringBeforeLast(".")
        val pool = Executors.newFixedThreadPool(32)
        try {
            val tasks = (1..254).map { n -> Callable<String?> {
                val host = "$prefix.$n"
                if(!pk.nisar.solarmaster.data.DeviceLinkRepository.vendorAllowed())return@Callable null
                val open = try { java.net.Socket().use { s -> s.connect(java.net.InetSocketAddress(host, pk.nisar.solarmaster.core.TuyaProtocol.PORT), 300); true } } catch (e: Exception) { false }
                if (!open) return@Callable null
                try { TuyaSocket(host, connectMs = 300, readMs = 1500).use { TuyaSession(it, Store.tuyaId, Store.tuyaKey).connect() }; host } catch (e: Exception) { null }
            } }
            val found = pool.invokeAll(tasks).mapNotNull { try { it.get() } catch (e: Exception) { null } }.firstOrNull()
            if (found != null && pk.nisar.solarmaster.data.DeviceLinkRepository.mayRunAutonomous()) { Store.set("tuya_ip", found); fails = 0; return found }
            return null
        } finally { pool.shutdownNow() }
    }
}
