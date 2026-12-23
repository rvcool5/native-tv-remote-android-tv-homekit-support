package com.homekit.tvbridge.control

import android.content.Context
import com.homekit.tvbridge.bravia.BraviaClient
import com.homekit.tvbridge.bravia.BraviaSettings

/**
 * Pure Sony Bravia flavor factory (no AccessibilityService bundled or required).
 */
object FlavorControlFactory {
    fun create(context: Context): TvControlBackend {
        val appContext = context.applicationContext
        val client = BraviaClient(pskProvider = { BraviaSettings.getPsk(appContext) })
        return SonyTvBackend(appContext, client)
    }

    fun openAccessibilitySettings(context: Context) {
        // Not used in the Sony-only flavor.
    }
}
