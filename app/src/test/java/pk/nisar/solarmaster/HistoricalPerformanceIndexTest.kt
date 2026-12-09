package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*
import java.time.LocalDate
import kotlin.random.Random

/** Independent slow reference for every channel, comparing the indexed integrator
 * against an explicit timestamp map, across missing runs and day boundaries. */
class HistoricalPerformanceIndexTest {
    private val startDate=LocalDate.of(2026,10,1)
    private val first=MeterAccounting.startOf(startDate)/60_000L
    private fun verify(days:Int,rows:List<PerformanceMinute>){
        val finish=first+days*1440L
        val endDate=startDate.plusDays(days.toLong())
        val result=HistoricalPerformance.analyze(rows,startDate,endDate.minusDays(1),endDate,4800.0,4800.0,24.0)!!
        val byMinute=rows.filter{it.minute in first..finish}.groupBy{it.minute}
        fun read(m:Long,channel:Int):Double?{
            val r=byMinute[m]?.singleOrNull() ?:return null
            if(channel==0)return r.pvW?.takeIf{it in 0.0..4800.0}
            if(channel==1)return r.outputW?.takeIf{it in 0.0..4800.0}
            val v=r.batteryV?.takeIf{it in 24.0*0.7..36.0} ?:return null
            val c=r.chargeA?.takeIf{it in 0.0..500.0} ?:return null
            val d=r.dischargeA?.takeIf{it in 0.0..500.0} ?:return null
            if(c>2 && d>2)return null
            return v*(if(channel==2)c else d)
        }
        fun expected(from:Long,to:Long,channel:Int):EnergyObservation{
            var covered=0;var missing=0;var longest=0;var wattMinutes=0.0
            for(m in from until to){
                val a=read(m,channel);val b=read(m+1,channel)
                if(a!=null && b!=null){covered++;missing=0;wattMinutes+=(a+b)/2}
                else{missing++;longest=maxOf(longest,missing)}
            }
            return EnergyObservation(if(covered==0)null else wattMinutes/60_000,covered,(to-from).toInt(),longest)
        }
        val totals=listOf(result.solar,result.output,result.batteryCharge,result.batteryDischarge)
        totals.forEachIndexed{i,actual->assertEquals(expected(first,finish,i),actual)}
        result.days.forEachIndexed{i,day->
            val from=first+i*1440L
            listOf(day.solar,day.output,day.batteryCharge,day.batteryDischarge).forEachIndexed{c,actual->
                assertEquals(expected(from,from+1440,c),actual)
            }
        }
    }
    @Test fun randomizedSparseAndInvalidChannelsMatchReference(){
        val random=Random(42)
        val rows=(0L..4*1440L).flatMap{i->
            if(random.nextInt(17)==0 || i in 1430..1450)emptyList() else {
                val row=PerformanceMinute(first+i,if(i%11==0L)null else random.nextInt(4801).toDouble(),
                    if(i%19==0L)Double.NaN else random.nextInt(4801).toDouble(),24.0,
                    if(i%13==0L)null else 10.0,if(i%23==0L)8.0 else 0.0)
                if(i%29==0L)listOf(row,row,row)else listOf(row)
            }
        }.shuffled(random)+PerformanceMinute(first-1,1000.0,500.0,24.0,10.0,0.0)+
            PerformanceMinute(first+4*1440+1,1000.0,500.0,24.0,10.0,0.0)
        verify(4,rows)
    }
    @Test fun maximumWindowAndRepeatedMidnightNeverReviveAnEndpoint(){
        val rows=(0L..60*1440L).map{i->PerformanceMinute(first+i,1000.0,0.0,24.0,10.0,0.0)}
        val midnight=rows[1440]
        verify(60,rows+midnight+midnight)
    }
    @Test fun emptySixtyDayWindowAndMissingRunAcrossDays(){
        verify(60,emptyList())
        val row=PerformanceMinute(first+1440,1.0,0.0,24.0,0.0,0.0)
        verify(2,listOf(row))
    }
}
