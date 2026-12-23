package com.homekit.tvbridge.control

import io.github.hapjava.characteristics.impl.television.RemoteKeyEnum

/**
 * Abstraction over TV control transports (Sony Bravia IP Control vs Universal Android TV).
 */
interface TvControlBackend {
    val modeName: String
    val showAccessibilityButton: Boolean

    fun initializeAsync()
    fun sendRemoteKey(key: RemoteKeyEnum)
    fun setPower(on: Boolean)
    fun setVolume(volume: Int)
    fun stepVolume(increment: Boolean)
    fun setMute(muted: Boolean)
    fun setInput(identifier: Int)
    fun openTvSettings()
    fun openWifiSettings()
    fun getPowerStatusSync(): Boolean?
    fun getVolumeInfoSync(): Pair<Int, Boolean>?
    fun testApiAsync()
    fun refreshUiState()
    fun shutdown()
}
