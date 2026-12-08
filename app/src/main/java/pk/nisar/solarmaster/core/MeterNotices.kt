package pk.nisar.solarmaster.core

import android.content.Context
import pk.nisar.solarmaster.data.Store
import pk.nisar.solarmaster.data.db.MeterRepository

/** The notices share the same conservative allowance as the simulation; they never switch equipment. */
object MeterNotices {
    fun check(ctx: Context, now: Long = System.currentTimeMillis()) {
        val s = MeterRepository.state.value
        val m = s.active ?: return
        val remaining = s.current(m, now) ?: return
        val level = when { remaining == 0L -> 0; remaining <= 1000L -> 10; remaining <= 3000L -> 30; else -> return }
        val key = "meter_notice_v3_${m}_${MeterAccounting.date(now).withDayOfMonth(1)}_${s.allowance(m).billStart}_$level"
        if (Store.b(key, false)) return
        Store.set(key, true)
        val other = s.current(1-m, now)
        val hint = if (other != null && other > remaining) " Consider using ${Store.meterName(1-m)} when safe." else ""
        Notifier.show(ctx, 60+m, Notifier.CH_METER, "m_warn",
            "${Store.meterName(m)}: ${remaining / 100.0} kWh allowance left",
            "Both calendar and billing usage are considered.$hint No power has been switched.")
    }
}
