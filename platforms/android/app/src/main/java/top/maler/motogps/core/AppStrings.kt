package top.maler.motogps.core

import android.content.Context
import androidx.annotation.StringRes

/**
 * Resolves localized strings outside Compose (models, BLE, services).
 * Installed by [top.maler.motogps.MotoApplication]; JVM unit tests install
 * their own resolver that reads res/values/strings.xml.
 */
object AppStrings {
    @Volatile
    var resolver: ((Int, Array<out Any>) -> String)? = null

    fun install(context: Context) {
        val app = context.applicationContext
        resolver = { id, args -> if (args.isEmpty()) app.getString(id) else app.getString(id, *args) }
    }
}

fun str(@StringRes id: Int, vararg args: Any): String =
    AppStrings.resolver?.invoke(id, args) ?: "#$id"
