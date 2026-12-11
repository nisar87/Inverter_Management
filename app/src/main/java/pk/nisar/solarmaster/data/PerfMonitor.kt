package pk.nisar.solarmaster.data

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import pk.nisar.solarmaster.core.Diag
import pk.nisar.solarmaster.core.DiagCat
import pk.nisar.solarmaster.core.DiagLevel

/**
 * Audit item 4: bounded performance monitoring with negligible cost.
 *  - UI responsiveness: a watchdog thread posts one empty task to the main thread every 5 s and measures how late it ran. A delay
 *    of 1.5 s or more is a "ui.stall" (WARN); 5 s or more is "ui.unresponsive" (ERROR, close to the system's "not responding").
 *  - Memory: at most once an hour a "heartbeat" line with heap and native memory and the system's low-memory flag (it also tells
 *    the intake that diagnostics are flowing); "memory.high" when the heap is over 85 % of its limit; "memory.trim" when the
 *    system asks the app to release memory.
 * Slow operations are timed where they run (Diag.timed); caught failures are reported where they are caught (Diag.caught).
 */
object PerfMonitor {
    const val STALL_MS = 1_500L
    const val UNRESPONSIVE_MS = 5_000L
    private const val PERIOD_MS = 5_000L
    @Volatile private var started = false
    @Volatile private var lastHeartbeat = 0L

    /** Pure classification of a main-thread delay (tested on the JVM). */
    fun classify(delayMs: Long): DiagLevel? = when { delayMs >= UNRESPONSIVE_MS -> DiagLevel.ERROR; delayMs >= STALL_MS -> DiagLevel.WARN; else -> null }

    fun start(ctx: Context) {
        if (started) return; started = true
        val app = ctx.applicationContext
        val main = Handler(Looper.getMainLooper())
        Thread({
            while (true) {
                try { Thread.sleep(PERIOD_MS) } catch (_: InterruptedException) { return@Thread }
                val posted = SystemClock.uptimeMillis()
                main.post {
                    val delay = SystemClock.uptimeMillis() - posted
                    classify(delay)?.let { level -> Diag.event(level, DiagCat.PERF, if (level == DiagLevel.ERROR) "ui.unresponsive" else "ui.stall", ctx = mapOf("ms" to delay)) }
                }
            }
        }, "diag-watchdog").apply { isDaemon = true; priority = Thread.MIN_PRIORITY; start() }
        app.registerComponentCallbacks(object : ComponentCallbacks2 {
            override fun onTrimMemory(level: Int) {
                if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) Diag.warn(DiagCat.PERF, "memory.trim", ctx = mapOf("level" to level) + memory(app))
            }
            override fun onConfigurationChanged(newConfig: Configuration) {}
            @Deprecated("Deprecated in Java") override fun onLowMemory() { Diag.warn(DiagCat.PERF, "memory.low", ctx = memory(app)) }
        })
    }

    fun memory(ctx: Context): Map<String, Any?> {
        val rt = Runtime.getRuntime()
        val used = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024); val max = rt.maxMemory() / (1024 * 1024)
        val mi = ActivityManager.MemoryInfo().also { runCatching { (ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(it) } }
        return mapOf("heapMb" to used, "heapMaxMb" to max, "nativeMb" to android.os.Debug.getNativeHeapAllocatedSize() / (1024 * 1024), "systemLow" to mi.lowMemory)
    }

    /** Called from the diagnostics worker (every 30 minutes); writes at most one heartbeat an hour. */
    fun sample(ctx: Context, now: Long = System.currentTimeMillis()) {
        val m = memory(ctx)
        val used = (m["heapMb"] as Long); val max = (m["heapMaxMb"] as Long).coerceAtLeast(1)
        if (used * 100 / max >= 85) Diag.warn(DiagCat.PERF, "memory.high", ctx = m)
        if (now - lastHeartbeat >= 3_600_000L) { lastHeartbeat = now; Diag.info(DiagCat.APP, "heartbeat", ctx = m) }
    }
}
