package pk.nisar.solarmaster.core

import java.time.LocalDate

/** A single published cache generation. Never acquire a network/repository monitor
 * from a reader in a Room transaction. No future, old, foreign or unconfirmed site
 * archive is eligible for product learning or maintenance evidence. */
data class WeatherArchiveView(val siteKey:String,val fetchedAt:Long,val rows:List<WeatherDay>) {
    fun select(confirmedSiteKey:String?,now:Long,trainingFrom:LocalDate):List<WeatherDay> {
        if(confirmedSiteKey.isNullOrBlank() || confirmedSiteKey!=siteKey || fetchedAt<=0 ||
            now<fetchedAt || now-fetchedAt>7L*86_400_000L || rows.size !in 1..90 ||
            rows.zipWithNext().any{(a,b)->b.date!=a.date.plusDays(1)})return emptyList()
        val today=MeterAccounting.date(now)
        return rows.filter{it.date in maxOf(trainingFrom,today.minusDays(60))..today.minusDays(1)}
    }
}
