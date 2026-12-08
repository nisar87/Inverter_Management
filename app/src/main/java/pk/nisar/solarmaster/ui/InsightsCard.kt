package pk.nisar.solarmaster.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import pk.nisar.solarmaster.core.Insights
import pk.nisar.solarmaster.data.Store
import pk.nisar.solarmaster.service.Engine
import java.time.LocalDate

@Composable
fun InsightsCard() {
    val s = Engine.status.value
    val days = Store.daysSnapshot()
    val today = LocalDate.now().toString()
    val past = days.filter { it.date != today }
    pk.nisar.solarmaster.core.SystemProfile.syncSignature()
    val prof = pk.nisar.solarmaster.core.SystemProfile.current()
    val since = pk.nisar.solarmaster.core.SystemProfile.healthSince()
    Section("Insights")
    GCard(Modifier.fillMaxWidth()) {
        if (s != null) {
            val h = Insights.backupHours(s.battPct, s.loadW, prof.bankWh, prof.reservePct)
            RowItem("Battery backup at this load", when {
                h == null -> "Load is too small to tell"
                h < 0.1 -> "At the floor"
                else -> "%.1f h".format(h)
            }, "${s.battPct.toInt()}% now, ${s.loadW.toInt()} W, keeping ${prof.reservePct.toInt()}% in reserve (${prof.capAh.toInt()} Ah bank)")
        }
        val todayPv = days.firstOrNull { it.date == today }?.pv ?: 0.0
        Insights.solarPerformancePct(todayPv, past.takeLast(30).map { it.pv })?.let {
            RowItem("Solar today vs best recent day", "${it.toInt()}%", "%.1f units today".format(todayPv))
        }
        val pvEver = Store.f("pv_max_ever", 0f)
        if (pvEver > 0f) {
            val today = pk.nisar.solarmaster.core.PvMax.parse(Store.s("pv_max_log", "")).firstOrNull { it.first == LocalDate.now().toString() }?.second
            RowItem("Highest panel voltage ever seen", "${pvEver.toInt()} V", "on ${Store.s("pv_max_ever_date", "")}; today ${today?.toInt() ?: "-"} V; limit 500 V")
        }
        val rt = Insights.roundTrip(past.filter { since.isEmpty() || it.date >= since }.takeLast(30))
        RowItem("Battery health (energy returned)", rt?.let { "${(it * 100).toInt()}%" } ?: "-", Insights.roundTripLabel(rt))
        val st = Insights.outageStats(Insights.decodeOutages(Store.s("outages", "")), System.currentTimeMillis() - 30 * 86_400_000L)
        RowItem("Grid outages, last 30 days", "${st.count}",
            if (st.count == 0) "None recorded since the app started watching" else "${st.totalMin / 60} h ${st.totalMin % 60} m in total, longest ${st.longestMin} min, average ${st.avgMin} min")
        val grid = Insights.trend(past.map { it.gridUnits })
        val sol = Insights.trend(past.map { it.pv })
        grid.pct?.let { RowItem("Grid use, this week vs last", "%+.0f%%".format(it), "%.1f units a day now".format(grid.thisWeek)) }
        sol.pct?.let { RowItem("Solar, this week vs last", "%+.0f%%".format(it), "%.1f units a day now".format(sol.thisWeek)) }
        Text("Battery health compares energy taken out with energy put in. It is a hint, not a test.", color = C.dim, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
    }
}
