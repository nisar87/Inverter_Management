package pk.nisar.solarmaster

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*

class SharedSolarCodecTest{
    private val now=1_800_000_000_000L
    private fun sample()=SharedSolarOutlook(now,now-60_000,WeatherPolicy.dates(MeterAccounting.date(now))
        .mapIndexed{i,d->SharedSolarDay(d,if(i==0)0.0 else 5.0,8.0,22.0,null,8.0,7.0,0)})
    @Test fun referencePacketPreservesZeroAndUnknownWithoutLearnedClaims(){
        val o=sample();val j=SharedSolarCodec.encode(o)
        assertEquals(o,SharedSolarCodec.decode(JSONObject(j.toString())))
        assertTrue(j.getJSONArray("days").getJSONObject(0).isNull("rainMm"))
        assertFalse(j.getJSONArray("days").getJSONObject(0).has("harvestKwh"))
        j.getJSONArray("days").getJSONObject(0).put("harvestKwh",9)
        assertTrue(runCatching{SharedSolarCodec.decode(j)}.isFailure)
    }
    @Test fun sourceDatesAndWeatherAgeAreNotCoerced(){
        val o=sample()
        assertTrue(runCatching{SharedSolarCodec.encode(o.copy(weatherAt=now-WeatherPolicy.FRESH_AGE_MS-1))}.isFailure)
        assertTrue(runCatching{SharedSolarCodec.encode(o.copy(days=o.days.reversed()))}.isFailure)
        val j=SharedSolarCodec.encode(o)
        j.getJSONArray("days").getJSONObject(0).put("referenceKwh","0")
        assertTrue(runCatching{SharedSolarCodec.decode(j)}.isFailure)
    }
    @Test fun viewerExpiryIncludesTransportAgeAndCurrentAuthority(){
        val o=sample()
        val a=AuthorityState("phone-master",4,"active",0,true,"AUTO",1,null,"phone-viewer",false)
        val e=SharedSolarEnvelope("phone-master",4,now,1000,61_000,o)
        assertEquals(o,SharedSolarCodec.current(e,a,1000,now+1000))
        assertNull(SharedSolarCodec.current(e,a,119000,now))
        assertNull(SharedSolarCodec.current(e,a.copy(generation=5),0,now))
        assertNull(SharedSolarCodec.current(e,a.copy(controllerHealthy=false),0,now))
        assertNull(SharedSolarCodec.current(e,a,-1,now))
        assertNull(SharedSolarCodec.current(e,a,0,now+86_400_000))
    }
    @Test fun existingLearnedPredictionPublishesOnlyItsReference(){
        val date=WeatherPolicy.dates(MeterAccounting.date(now))
        val p=date.map{d->SolarPrediction(d,4.0,8.0,5.0,11.0,22,
            WeatherDay(d,12.0,8.0,22.0,null,9.0,6.0,null,null,0))}
        val outlook=SharedSolarCodec.fromPredictions(p,now-1000,now)!!
        assertTrue(outlook.days.all{it.referenceKwh==4.0})
        assertNull(SharedSolarCodec.fromPredictions(p.dropLast(1),now-1000,now))
    }
}
