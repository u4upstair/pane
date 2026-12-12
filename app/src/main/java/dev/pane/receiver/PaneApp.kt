package dev.pane.receiver

import android.app.Application

/**
 * Process-wide owner of the receiver. Keeping it here (not in an Activity) means the
 * receiver keeps running when the UI is recreated, rotated or sent to the background.
 */
class PaneApp : Application() {

    lateinit var core: ReceiverCore
        private set

    override fun onCreate() {
        super.onCreate()
        LogBus.init(this)
        val version = packageManager.getPackageInfo(packageName, 0).versionName
        LogBus.log("Pane started, version $version")
        core = ReceiverCore(this)
    }
}
