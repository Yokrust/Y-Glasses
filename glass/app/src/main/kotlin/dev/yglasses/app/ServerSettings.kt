package dev.yglasses.app

import android.content.Context

/**
 * URL del servidor, guardada en SharedPreferences.
 *
 * Por defecto es [BuildConfig.DEFAULT_SERVER_URL]. Se cambia al arrancar con el extra
 * [EXTRA_SERVER_URL]:
 *
 * ```
 * adb shell am start -n dev.yglasses/.MainActivity --es server_url ws://192.168.1.20:8000/ws
 * ```
 */
class ServerSettings(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    var serverUrl: String
        get() = prefs.getString(KEY_URL, null)?.takeIf { isValid(it) } ?: BuildConfig.DEFAULT_SERVER_URL
        set(value) {
            prefs.edit().putString(KEY_URL, value.trim()).apply()
        }

    companion object {
        const val EXTRA_SERVER_URL = "server_url"
        private const val PREFS = "yglasses"
        private const val KEY_URL = "server_url"

        /** Solo ws:// o wss:// con algo detrás. */
        fun isValid(url: String): Boolean {
            val u = url.trim()
            return (u.startsWith("ws://") || u.startsWith("wss://")) && u.substringAfter("://").isNotBlank()
        }
    }
}
