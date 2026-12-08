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
data class BreakerState(val reading: BreakerReading?, val readAt: Long, val freshness: TuyaDecode.Freshness, val error: String?)

/**
 * Reads the breaker every minute or so: refresh (DPS 106), wait, query. It never switches the breaker. Each reading is stored,
 * and the energy counter goes into the meter ledger against the meter in use.
 */
object TuyaMonitor {
    val state = MutableStateFlow(BreakerState(null, 0, TuyaDecode.Freshness.UNKNOWN, null))
    private val mutex = Mutex()
    private var lastDps: Map<String, Any?> = emptyMap()
    private var prev: BreakerReading? = null
    private var fails = 0
    @Volatile private var lastPoll = 0L
    private var lastScan = 0L
    private var lastLedgerMs = 0L

    val configured: Boolean get() = Store.ready && Store.b("tuya_on", false) && Store.tuyaId.isNotEmpty() && Store.tuyaKey.length == 16 && Store.s("tuya_ip", "").isNotEmpty()

    suspend fun poll(ctx: android.content.Context, force: Boolean = false) = withContext(Dispatchers.IO) {
        if (!configured) return@withContext
        mutex.withLock {
            val now = System.currentTimeMillis()
            if (!force && now - lastPoll < 55_000L) return@withLock
            lastPoll = now
            try {
                var answered = false
                val dps = TuyaSocket(Store.s("tuya_ip", "")).use { sock ->
                    val s = TuyaSession(sock, Store.tuyaId, Store.tuyaKey)
                    s.connect()
                    answered = try { s.refresh() } catch (e: Exception) { false }
                    delay(1500)
                    s.query()
                }
                lastDps = TuyaDecode.merge(lastDps, dps)
                val r = TuyaDecode.decode(lastDps)
                val fresh = TuyaDecode.freshness(prev, r, answered, 0)
                prev = r; fails = 0
                state.value = BreakerState(r, now, fresh, null)
                History.saveBreaker(BreakerRow(now / 1000, r.importRaw, r.closed, r.watts, r.volts, r.amps, r.powerFactor, r.faultBits,
                    r.prepaidKwh?.let { Math.round(it * 10) }, fresh.name))
                val raw = r.importRaw
                if (raw != null && fresh != TuyaDecode.Freshness.STALE) {
                    val meter = MeterEngine.activeMeter()
                    val before = Store.s("ledger_log", "")
                    val after = LedgerLog.append(before, LedgerEvent(raw, meter, LocalDate.now()), now, lastLedgerMs)
                    if (after != before) { Store.quiet("ledger_log", after); lastLedgerMs = now }
                }
            } catch (e: Exception) {
                fails++
                state.value = state.value.copy(freshness = TuyaDecode.Freshness.STALE, error = e.message ?: "Cannot reach the breaker")
                if (fails >= 3 && now - lastScan > 10 * 60_000L) { lastScan = now; findAgain() }
            }
        }
    }

    /** Looks for the breaker on this phone's /24 network: only a device that holds the same local key passes the handshake. */
    fun findAgain(): String? {
        val me = try {
            NetworkInterface.getNetworkInterfaces().toList().flatMap { it.inetAddresses.toList() }
                .firstOrNull { it is java.net.Inet4Address && it.isSiteLocalAddress }?.hostAddress
        } catch (e: Exception) { null } ?: return null
        val prefix = me.substringBeforeLast(".")
        val pool = Executors.newFixedThreadPool(32)
        try {
            val tasks = (1..254).map { n -> Callable<String?> {
                val host = "$prefix.$n"
                try { TuyaSocket(host, connectMs = 300, readMs = 1500).use { TuyaSession(it, Store.tuyaId, Store.tuyaKey).connect() }; host } catch (e: Exception) { null }
            } }
            val found = pool.invokeAll(tasks).mapNotNull { try { it.get() } catch (e: Exception) { null } }.firstOrNull()
            if (found != null) { Store.set("tuya_ip", found); fails = 0 }
            return found
        } finally { pool.shutdownNow() }
    }
}
