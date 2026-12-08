package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*
import java.time.LocalDate

class EquipmentCareTest {
    private val today=LocalDate.of(2026,12,30)
    private fun weather(date: LocalDate,rain:Double?=0.0,max:Double=29.0,min:Double=17.0)=
        WeatherDay(date,15.0,min,max,rain,10.0,8.0,null,null,0)

    @Test fun drySpellRequiresConsecutiveKnownDays() {
        val h=(7L..20L).map { weather(today.minusDays(it)) }
        assertEquals(14,EquipmentCare.drySpell(h,today)!!.days)
        assertNull(EquipmentCare.drySpell(h.filter { it.date!=today.minusDays(10) },today))
        assertNull(EquipmentCare.drySpell(h.map { if(it.date==today.minusDays(8)) it.copy(rainMm=null) else it },today))
        assertNull(EquipmentCare.drySpell(h.filter { it.date.isBefore(today.minusDays(9)) },today))
    }
    @Test fun onlyAdvanceConfirmedInspection() {
        val last=today.minusDays(20)
        val p=MaintenancePolicy.completed(MaintenancePolicy.initial(MaintenanceTask.PANELS,last),last,MaintenanceOutcome.CHECKED)
        val e=CareEvidence(dry=DrySpell(today.minusDays(7),13))
        assertEquals(today,EquipmentCare.advance(p,today,e).due)
        assertEquals(p,EquipmentCare.advance(p,today,CareEvidence()))
        val overdue=p.copy(due=today.minusDays(1))
        assertEquals(overdue,EquipmentCare.advance(overdue,today,e))
        val initial=MaintenancePolicy.initial(MaintenanceTask.PANELS,today.plusDays(1))
        assertEquals(initial,EquipmentCare.advance(initial,today,e))
    }
    @Test fun weatherHintRejectsUnfavorableAndMissingData() {
        val d=today.plusDays(1)
        assertEquals(d,EquipmentCare.inspectionWeather(listOf(weather(d)),today))
        assertNull(EquipmentCare.inspectionWeather(listOf(weather(d).copy(code=95),
            weather(d.plusDays(1)).copy(windKmh=null),weather(d.plusDays(2),rain=20.0)),today))
    }
    @Test fun warmWeatherRequiresCoveredCharging() {
        val days=(7L..9L).map { today.minusDays(it) }
        val w=days.map { weather(it,max=37.0) }
        val charge=days.map { ChargeDay(it,30.0,1300) }
        assertEquals(days.first(),EquipmentCare.hotCharging(w,charge,230.0,today))
        assertNull(EquipmentCare.hotCharging(w,charge.dropLast(1),230.0,today))
        assertNull(EquipmentCare.hotCharging(w,charge.map { it.copy(coveredMinutes=100) },230.0,today))
    }
    @Test fun coolingRequiresRepeatedMatchedConditions() {
        val days=(7L..16L).map { today.minusDays(it) }
        val w=days.map { weather(it) }
        val p=days.flatMap { date ->
            val start=MeterAccounting.startOf(date)/60000
            (10..11).flatMap { h -> (0..29).map { min ->
                CoolingMinute(start+h*60+min,if(date>=today.minusDays(9)) 58.0 else 47.0,1000.0,1400.0,20.0,0.0,"L","0")
            } }
        }
        val result=EquipmentCare.cooling(p,w,today,3200.0,3200.0,230.0)!!
        assertEquals(11.0,result.riseC,0.0)
        assertTrue(result.referenceDays>=5)
        assertNull(EquipmentCare.cooling(p,w.map { if(it.date>=today.minusDays(9)) it.copy(maxC=39.0) else it },today,3200.0,3200.0,230.0))
        assertNull(EquipmentCare.cooling(p.filter { it.inverterC==58.0 },w,today,3200.0,3200.0,230.0))
        assertNull(EquipmentCare.cooling(p.map { if(it.inverterC==58.0) it.copy(loadW=2200.0) else it },w,today,3200.0,3200.0,230.0))
    }
    @Test fun malformedTemperatureNotZero() {
        assertEquals(listOf(40.0,38.0),EquipmentCare.temperatures("40,38"))
        assertEquals(listOf(40.5),EquipmentCare.temperatures("40.5°C"))
        for(s in listOf("","bad40","40,invalid","200","NaN","40,"))
            assertTrue(EquipmentCare.temperatures(s).isEmpty())
    }
}
