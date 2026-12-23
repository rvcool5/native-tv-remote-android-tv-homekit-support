package com.homekit.tvbridge.bravia

import android.content.Context

/**
 * Persistent SharedPreferences store for customizable Sony Bravia IP Control settings.
 * Defaults to PSK "1234" whenever unset or blank.
 */
object BraviaSettings {
    private const val PREFS_NAME = "homekit_tv_settings"
    private const val KEY_PSK = "bravia_psk"
    const val DEFAULT_PSK = BraviaClient.DEFAULT_PSK

    fun getPsk(context: Context): String {
        return try {
            val raw = context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_PSK, null)
                ?.trim()
            if (raw.isNullOrEmpty()) DEFAULT_PSK else raw
        } catch (_: Throwable) {
            DEFAULT_PSK
        }
    }

    fun savePsk(context: Context, rawPsk: String): String {
        val effective = rawPsk.trim().ifEmpty { DEFAULT_PSK }
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PSK, effective)
            .commit()
        return effective
    }
}
