package pk.nisar.solarmaster.core

import android.content.Context
import pk.nisar.solarmaster.data.SolarApi
import pk.nisar.solarmaster.data.Status
import pk.nisar.solarmaster.data.Store
import java.time.LocalDate
import java.time.LocalTime

/**
 * Legacy inverter templates are observation-only during commissioning. Old saved preferences cannot enable writes.
 */
object Automation {
    var enabled: Boolean
        get() = Store.b("auto_on", false)
        set(v) = Store.set("auto_on", v)
    var dryRun: Boolean
        get() = true
        set(v) = Store.set("auto_dry", true)
    val maxPerDay: Int get() = Store.i("auto_max_day", 4)
    val minGapMin: Int get() = Store.i("auto_gap_min", 30)

    fun templateOn(id: String) = Store.b("auto_t_$id", false)

    private fun today() = LocalDate.now().toString()
    fun changesToday(): Int = if (Store.s("auto_day", "") == today()) Store.i("auto_count", 0) else 0

    fun log(text: String) {
        val line = System.currentTimeMillis().toString() + "\u001f" + text.replace('\n', ' ')
        val old = Store.s("auto_log", "").lines().filter { it.isNotBlank() }
        Store.set("auto_log", (listOf(line) + old).take(60).joinToString("\n"))
    }

    fun logLines(): List<Pair<Long, String>> = Store.s("auto_log", "").lines().mapNotNull {
        val p = it.split("\u001f", limit = 2)
        if (p.size == 2) (p[0].toLongOrNull() ?: return@mapNotNull null) to p[1] else null
    }

    suspend fun run(ctx: Context, s: Status) {
        if (!enabled) return
        if (System.currentTimeMillis() < Store.l("paused_until", 0)) return
        val st = AutoState(s.battPct, s.gridOn, LocalTime.now().hour)
        val active = AutoLogic.templates.filter { templateOn(it.id) }
        for (t in active) {
            val saved = Store.s("auto_prev_${t.id}", "").ifEmpty { null }
            if (!AutoLogic.mayAct(t, st, saved != null)) continue
            val now = System.currentTimeMillis()
            // Reading the current value costs one request. Whenever a rule's trigger holds, the settings are read
            // at most once every 30 minutes, whether or not the inverter already has the target value.
            if (now - Store.l("auto_checked_${t.id}", 0) < 30 * 60_000L) continue
            Store.quiet("auto_checked_${t.id}", now)
            val settings = try { SolarApi.settings() } catch (e: Exception) { return }
            val setting = settings.firstOrNull { it.key == t.key } ?: continue
            val action = AutoLogic.decide(t, st, setting.options, setting.value, saved) ?: continue
            val (to, from) = when (action) { is AutoAction.Apply -> action.value to setting.value; is AutoAction.Restore -> action.value to setting.value }
            val k = "${t.id}|$from|$to"
            if (Store.s("auto_dry_last", "") != k) {
                Store.quiet("auto_dry_last", k)
                log("DRY RUN: would change ${setting.label} from $from to $to (${t.title}). Nothing was sent.")
            }
        }
    }
}
