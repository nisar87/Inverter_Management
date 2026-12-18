package pk.nisar.solarmaster

import android.app.Application
import androidx.test.runner.AndroidJUnitRunner
import androidx.work.WorkManager

/**
 * The tests share one process with the real app. The app schedules its own background jobs (sync, tuner, maintenance, weather) and its
 * link loop when it starts; they run at times the tests do not control and change the same stores, caches and test doubles the tests
 * are using (one archive round or one AI consultation taken by a background job makes a test see "success" where it injected a failure).
 * That made some tests pass or fail depending on when the emulator ran them. Here the app's own background work is stopped before the
 * first test, so each test is the only one acting.
 */
class IsolatedTestRunner : AndroidJUnitRunner() {
    override fun callApplicationOnCreate(app: Application) {
        super.callApplicationOnCreate(app)
        runCatching { WorkManager.getInstance(app).cancelAllWork().result.get() }
        runCatching { pk.nisar.solarmaster.data.DeviceLinkRepository.stopLoop() }
        // The app itself runs with its server off. The older device tests exercise the server code, so they run with it on;
        // StandaloneUiTest turns it off again to check the way the owner's phone really runs.
        pk.nisar.solarmaster.data.DeviceLinkRepository.serverOff = false
        // No archive round may start by itself while a test drives the archive on purpose.
        pk.nisar.solarmaster.data.ArchiveRepository.automaticRounds = false
    }
}
