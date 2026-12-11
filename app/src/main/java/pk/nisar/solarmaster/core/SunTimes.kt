package pk.nisar.solarmaster.core

import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import kotlin.math.*

/** Approximate sunrise / sunset (good to a few minutes), used to judge solar production. */
object SunTimes {
    fun of(date: LocalDate, lat: Double, lon: Double, zone: ZoneId = ZoneId.systemDefault()): Pair<LocalTime, LocalTime> {
        val offset = zone.rules.getOffset(date.atStartOfDay()).totalSeconds / 3600.0
        fun rad(d: Double) = Math.toRadians(d)
        fun deg(r: Double) = Math.toDegrees(r)
        fun norm(x: Double, m: Double) = ((x % m) + m) % m
        fun calc(rise: Boolean): LocalTime {
            val n = date.dayOfYear
            val lngHour = lon / 15.0
            val t = n + ((if (rise) 6.0 else 18.0) - lngHour) / 24.0
            val mAnom = 0.9856 * t - 3.289
            val l = norm(mAnom + 1.916 * sin(rad(mAnom)) + 0.020 * sin(rad(2 * mAnom)) + 282.634, 360.0)
            var ra = norm(deg(atan(0.91764 * tan(rad(l)))), 360.0)
            ra = (ra + floor(l / 90.0) * 90.0 - floor(ra / 90.0) * 90.0) / 15.0
            val sinDec = 0.39782 * sin(rad(l))
            val cosDec = cos(asin(sinDec))
            val cosH = ((cos(rad(90.833)) - sinDec * sin(rad(lat))) / (cosDec * cos(rad(lat)))).coerceIn(-1.0, 1.0)
            val h = (if (rise) 360.0 - deg(acos(cosH)) else deg(acos(cosH))) / 15.0
            val ut = norm(h + ra - 0.06571 * t - 6.622 - lngHour, 24.0)
            val local = norm(ut + offset, 24.0)
            return LocalTime.ofSecondOfDay((local * 3600).toLong().coerceIn(0, 86399))
        }
        return calc(true) to calc(false)
    }
}
