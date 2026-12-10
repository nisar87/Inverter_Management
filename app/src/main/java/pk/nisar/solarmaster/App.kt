package pk.nisar.solarmaster

import android.app.Application
import pk.nisar.solarmaster.core.MeterEngine
import pk.nisar.solarmaster.core.Notifier
import pk.nisar.solarmaster.data.Store
import pk.nisar.solarmaster.service.Engine

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Store.init(this)
        pk.nisar.solarmaster.data.SharedAlerts.appContext = this
        Notifier.channels(this)
        Engine.schedule(this)
        pk.nisar.solarmaster.data.DeviceLinkRepository.defaultServer = getString(R.string.default_server_url)
        pk.nisar.solarmaster.data.DeviceLinkRepository.startLoop()
        pk.nisar.solarmaster.data.Updater.cleanup(this)
    }
}
