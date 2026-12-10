package top.maler.motogps

import android.app.Application
import top.maler.motogps.app.AppModel
import top.maler.motogps.core.AppStrings

class MotoApplication : Application() {
    /** Process-wide ride state; created lazily on the main thread. */
    val model: AppModel by lazy { AppModel(this) }

    override fun onCreate() {
        super.onCreate()
        AppStrings.install(this)
    }
}
