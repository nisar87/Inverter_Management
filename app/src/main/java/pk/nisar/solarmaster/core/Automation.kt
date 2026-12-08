package pk.nisar.solarmaster.core

import android.content.Context
import kotlinx.coroutines.delay
import pk.nisar.solarmaster.data.SolarApi
import pk.nisar.solarmaster.data.Status
import pk.nisar.solarmaster.data.Store
import java.time.LocalDate
import java.time.LocalTime

/**
 * Runs the automation templates. Everything is off until the owner turns on the master switch and a template,
 * and it starts in dry-run mode (it only writes what it WOULD do). Every action is written to the action log.
 */
object Automation {
    var enabled: Boolean
        get() = Store.b("auto_on", false)
        set(v) = Store.set("auto_on", v)
    var dryRun: Boolean
        get() = Store.b("auto_dry", true)
        set(v) = Store.set("auto_dry", v)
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
            if (!dryRun && !AutoLogic.allowed(now, changesToday(), Store.l("auto_last_change", 0), maxPerDay, minGapMin)) continue
            // Reading the current value costs one request. Whenever a rule's trigger holds, the settings are read
            // at most once every 30 minutes, whether or not the inverter already has the target value.
            if (now - Store.l("auto_checked_${t.id}", 0) < 30 * 60_000L) continue
            Store.quiet("auto_checked_${t.id}", now)
            val settings = try { SolarApi.settings() } catch (e: Exception) { return }
            val setting = settings.firstOrNull { it.key == t.key } ?: continue
            val action = AutoLogic.decide(t, st, setting.options, setting.value, saved) ?: continue
            val (to, from) = when (action) { is AutoAction.Apply -> action.value to setting.value; is AutoAction.Restore -> action.value to setting.value }
            if (dryRun) {
                val k = "${t.id}|$from|$to"
                if (Store.s("auto_dry_last", "") != k) {
                    Store.quiet("auto_dry_last", k)
                    log("DRY RUN: would change ${setting.label} from $from to $to (${t.title}). Nothing was sent.")
                }
                continue
            }
            try {
                Commands.send(Source.AUTOMATION, t.key, from, to, pk.nisar.solarmaster.service.Engine.status.value)
            } catch (e: Exception) {
                log("${t.title}: change was not sent (${e.message}). Automation turned off for safety.")
                enabled = false
                return
            }
            // The change is on the inverter now: remember the old value and count it before anything else can fail.
            if (action is AutoAction.Apply) Store.quiet("auto_prev_${t.id}", action.previous) else Store.quiet("auto_prev_${t.id}", "")
            if (Store.s("auto_day", "") != today()) { Store.quiet("auto_day", today()); Store.quiet("auto_count", 0) }
            Store.quiet("auto_count", Store.i("auto_count", 0) + 1)
            Store.quiet("auto_last_change", System.currentTimeMillis())
            // A failed read-back means "not confirmed", not "failed".
            var shown: String? = null
            try { delay(4000); shown = SolarApi.settings().firstOrNull { it.key == t.key }?.value } catch (e: Exception) { }
            val ok = shown == to
            Commands.result(t.key, ok)
            ChangeLog.add(Change(System.currentTimeMillis(), t.key, setting.label + " (automation)", from, to, ok))
            log("${t.title}: ${setting.label} $from → $to. " + if (ok) "Confirmed by the inverter." else "Not confirmed yet (inverter shows ${shown ?: "nothing"}).")
            Notifier.show(ctx, 70, Notifier.CH_ALERT, "auto", "Automation changed ${setting.label}", "$from → $to (${t.title}).", log = true)
            return   // one change per round
        }
    }
}
