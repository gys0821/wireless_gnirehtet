package io.github.gys0821.wgni

import android.content.Context

// Mode and duration are independent. A requested setup must never start a regular
// relay after an auth error or a lost PIN. An old PIN alone is not consent.
internal class RelaySettings(context: Context) {
    private val prefs = context.getSharedPreferences("choices", Context.MODE_PRIVATE)
    val requested get() = prefs.contains(MODE)
    val verified get() = prefs.getBoolean(MODE, false)
    val minutes get() = prefs.getInt(MINUTES, 0)

    // Neither a saved PIN nor an existing managed session grants launch consent.
    var autoStart: Boolean
        get() = BuildConfig.APP_ROUTES && prefs.getBoolean(AUTO_START, false)
        set(value) {
            prefs.edit().putBoolean(AUTO_START, BuildConfig.APP_ROUTES && value).apply()
        }

    fun request() = prefs.edit().putBoolean(MODE, false).apply()

    fun confirmed(duration: Int) =
        prefs.edit().putBoolean(MODE, true).putInt(MINUTES, duration).apply()

    fun useRegular() = prefs.edit().remove(MODE).remove(MINUTES).remove(AUTO_START).apply()

    private companion object {
        const val AUTO_START = "relayAutoStart"
        const val MODE = "relayControlConfirmed"
        const val MINUTES = "relayConfirmedMinutes"
    }
}
