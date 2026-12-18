package pk.nisar.solarmaster

import android.app.Application
import pk.nisar.solarmaster.core.MeterEngine
import pk.nisar.solarmaster.core.Notifier
import pk.nisar.solarmaster.data.Store
import pk.nisar.solarmaster.service.Engine

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        // The specification fixes the site clock to Asia/Karachi: every day, month and sunrise follows it, whatever the phone is set to (audit M-6).
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Asia/Karachi"))
        Store.init(this)
        // M01: diagnostics first, so a failure anywhere below is recorded.
        pk.nisar.solarmaster.data.DiagnosticsRepository.init(this, getString(R.string.diag_public_key))
        pk.nisar.solarmaster.data.SharedAlerts.appContext = this
        pk.nisar.solarmaster.data.ArchiveRepository.cacheDir = { java.io.File(cacheDir, "archive").apply { mkdirs() } }
        // LAI-08: the Drive service exists only once the owner has authorised it; a missing token pauses backups, nothing else.
        val app = this
        pk.nisar.solarmaster.data.ArchiveRepository.service = { if (Store.b("archive_drive_authorised", false)) pk.nisar.solarmaster.data.GoogleDriveRest({ pk.nisar.solarmaster.data.GoogleAuth.tokenOrNull(app) }, invalidate = { t -> pk.nisar.solarmaster.data.GoogleAuth.clearToken(app, t) }) else null }
        runCatching { pk.nisar.solarmaster.data.ArchiveRepository.refreshStatus() }.onFailure { pk.nisar.solarmaster.core.Diag.caught(pk.nisar.solarmaster.core.DiagCat.BACKUP, "archive.status", it) }
        Notifier.channels(this)
        Engine.schedule(this)
        pk.nisar.solarmaster.data.DiagnosticsRepository.schedule(this)
        pk.nisar.solarmaster.data.DeviceLinkRepository.defaultServer = getString(R.string.default_server_url)
        // No server any more. The device tests that exercise the old server code run under the test runner, where this stays off.
        pk.nisar.solarmaster.data.DeviceLinkRepository.serverOff = runCatching { Class.forName("androidx.test.platform.app.InstrumentationRegistry"); false }.getOrDefault(true)
        if (!pk.nisar.solarmaster.data.DeviceLinkRepository.serverOff) pk.nisar.solarmaster.data.DeviceLinkRepository.startLoop()
        pk.nisar.solarmaster.data.Updater.cleanup(this)
    }
}
