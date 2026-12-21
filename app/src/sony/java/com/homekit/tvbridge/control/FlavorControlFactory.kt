package com.homekit.tvbridge.control

import android.content.Context
import com.homekit.tvbridge.bravia.BraviaClient

/**
 * Pure Sony Bravia flavor factory (no AccessibilityService bundled or required).
 */
object FlavorControlFactory {
    fun create(context: Context): TvControlBackend {
        return SonyTvBackend(context.applicationContext, BraviaClient())
    }

    fun openAccessibilitySettings(context: Context) {
        // Not used in the Sony-only flavor.
    }
}
