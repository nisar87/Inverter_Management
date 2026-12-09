package pk.nisar.solarmaster.data

import kotlinx.coroutines.flow.MutableStateFlow
import pk.nisar.solarmaster.core.*

/** A secondary only reads the master's bounded reference outlook. Never
 * invokes WeatherRepository.refresh(), history learning or a vendor service. */
object SharedSolarRepository{
    class Received internal constructor(val envelope:SharedSolarEnvelope,val began:Long,
        internal val session:DeviceLinkRepository.LiveSession)
    val state=MutableStateFlow<Received?>(null)
    private val flight=java.util.concurrent.atomic.AtomicBoolean(false)

    fun current(received:Received?,now:Long=System.currentTimeMillis(),
        mono:Long=DeviceLinkRepository.monoClock()):SharedSolarOutlook?{
        val r=received ?:return null
        val link=DeviceLinkRepository.state.value
        if(!r.session.current() || link.error!=null || !link.linked ||
            link.role(mono)!=DeviceRole.VIEWER)return null
        return SharedSolarCodec.current(r.envelope,link.status,mono-r.began,now)
    }

    fun sync(){
        val session=DeviceLinkRepository.liveSession() ?:run{state.value=null;return}
        if(!session.current() || !flight.compareAndSet(false,true))return
        try{
            val link=DeviceLinkRepository.state.value
            val mono=DeviceLinkRepository.monoClock()
            if(!link.linked || link.error!=null){state.value=null;return}
            val a=link.status ?:run{state.value=null;return}
            if(a.youAreController){
                state.value=null
                if(!DeviceLinkRepository.mayRunAutonomous())return
                val site=WeatherRepository.site();val weather=WeatherRepository.state.value
                val now=System.currentTimeMillis()
                val outlook=if(site!=null && weather.siteKey==WeatherRepository.key(site))
                    SharedSolarCodec.fromPredictions(weather.predictions,weather.fetchedAt,now)else null
                if(!session.current() || !DeviceLinkRepository.mayRunAutonomous() ||
                    DeviceLinkRepository.state.value.status?.generation!=a.generation)return
                // An intervening local site/consent change withdraws rather than
                // sending data for the previous site. Remote copies also expire.
                val publish=outlook.takeIf{WeatherRepository.site()==site && WeatherRepository.state.value===weather}
                session.link.publishSolarOutlook(a.generation,now,publish)
            }else if(link.role(mono)==DeviceRole.VIEWER){
                val got=session.link.solarOutlook().value?.snapshot
                if(!session.current())return
                val current=DeviceLinkRepository.state.value
                val elapsed=DeviceLinkRepository.monoClock()-mono
                state.value=got?.takeIf{current.error==null && current.linked &&
                    current.role(DeviceLinkRepository.monoClock())==DeviceRole.VIEWER &&
                    SharedSolarCodec.current(it,current.status,elapsed,System.currentTimeMillis())!=null}
                    ?.let{Received(it,mono,session)}
            }else state.value=null
        }finally{flight.set(false)}
    }
}
