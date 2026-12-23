package com.homekit.tvbridge.control

import android.content.Context
import android.view.KeyEvent
import com.homekit.tvbridge.bravia.BraviaClient
import com.homekit.tvbridge.state.BridgeState
import io.github.hapjava.characteristics.impl.television.RemoteKeyEnum

/**
 * Sony Bravia IP Control implementation of [TvControlBackend].
 * Uses AudioManager.dispatchMediaKeyEvent(KEYCODE_MEDIA_PLAY_PAUSE) as a fallback
 * when Sony IRCC Play/Pause is unavailable or fails.
 */
class SonyTvBackend(
    private val context: Context,
    private val braviaClient: BraviaClient
) : TvControlBackend {

    override val modeName: String = "Sony Bravia IRCC"
    override val showAccessibilityButton: Boolean = false

    override fun initializeAsync() {
        BridgeState.update {
            it.copy(
                controlMode = modeName,
                showAccessibilityButton = false,
                accessibilityEnabled = false
            )
        }
        braviaClient.refreshIrccCodesAsync()
    }

    override fun sendRemoteKey(key: RemoteKeyEnum) {
        when (key) {
            RemoteKeyEnum.ARROW_UP -> braviaClient.sendRemoteKey("Up", "Up")
            RemoteKeyEnum.ARROW_DOWN -> braviaClient.sendRemoteKey("Down", "Down")
            RemoteKeyEnum.ARROW_LEFT -> braviaClient.sendRemoteKey("Left", "Left")
            RemoteKeyEnum.ARROW_RIGHT -> braviaClient.sendRemoteKey("Right", "Right")
            RemoteKeyEnum.SELECT -> braviaClient.sendRemoteKey("Select", "Confirm", "Enter")
            RemoteKeyEnum.BACK -> braviaClient.sendRemoteKey("Back", "Return")
            RemoteKeyEnum.INFO -> braviaClient.sendRemoteKey("Info", "Display")
            RemoteKeyEnum.PLAY_PAUSE -> braviaClient.sendPlayPause {
                MediaKeyHelper.dispatchPlayPause(context)
            }
            RemoteKeyEnum.EXIT -> braviaClient.sendRemoteKey("Exit", "Exit", "Home", "Return")
            RemoteKeyEnum.FAST_FORWARD -> braviaClient.sendRemoteKey("FastForward", "Forward") {
                MediaKeyHelper.dispatchMediaKey(context, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, "KEYCODE_MEDIA_FAST_FORWARD")
            }
            RemoteKeyEnum.REWIND -> braviaClient.sendRemoteKey("Rewind", "Rewind") {
                MediaKeyHelper.dispatchMediaKey(context, KeyEvent.KEYCODE_MEDIA_REWIND, "KEYCODE_MEDIA_REWIND")
            }
            RemoteKeyEnum.NEXT_TRACK -> braviaClient.sendRemoteKey("Next", "Next") {
                MediaKeyHelper.dispatchMediaKey(context, KeyEvent.KEYCODE_MEDIA_NEXT, "KEYCODE_MEDIA_NEXT")
            }
            RemoteKeyEnum.PREV_TRACK -> braviaClient.sendRemoteKey("Prev", "Prev") {
                MediaKeyHelper.dispatchMediaKey(context, KeyEvent.KEYCODE_MEDIA_PREVIOUS, "KEYCODE_MEDIA_PREVIOUS")
            }
        }
    }

    override fun setPower(on: Boolean) = braviaClient.setPower(on)

    override fun setVolume(volume: Int) = braviaClient.setVolume(volume)

    override fun stepVolume(increment: Boolean) = braviaClient.stepVolume(increment)

    override fun setMute(muted: Boolean) = braviaClient.setMute(muted)

    override fun setInput(identifier: Int) {
        when (identifier) {
            TvAppLauncher.INPUT_ID_HOME -> braviaClient.goHome()
            TvAppLauncher.INPUT_ID_HDMI_1 -> braviaClient.setHdmiInput(1)
            TvAppLauncher.INPUT_ID_HDMI_2 -> braviaClient.setHdmiInput(2)
            TvAppLauncher.INPUT_ID_HDMI_3 -> braviaClient.setHdmiInput(3)
            TvAppLauncher.INPUT_ID_HDMI_4 -> braviaClient.setHdmiInput(4)
            TvAppLauncher.INPUT_ID_TV_SETTINGS -> openTvSettings()
            TvAppLauncher.INPUT_ID_WIFI_SETTINGS -> openWifiSettings()
            TvAppLauncher.INPUT_ID_FREE_MEMORY -> TvAppLauncher.freeTvMemoryAsync(context)
            else -> {
                val app = TvAppLauncher.findAppByIdentifier(identifier)
                if (app != null) {
                    TvAppLauncher.launchApp(context, app)
                } else {
                    braviaClient.goHome()
                }
            }
        }
    }

    override fun openTvSettings() {
        TvAppLauncher.openTvSettings(context) {
            braviaClient.sendRemoteKey("Settings", "Settings", "ActionMenu", "Options")
        }
    }

    override fun openWifiSettings() {
        TvAppLauncher.openWifiSettings(context)
    }

    override fun getPowerStatusSync(): Boolean? = braviaClient.getPowerStatusSync()

    override fun getVolumeInfoSync(): Pair<Int, Boolean>? = braviaClient.getVolumeInfoSync()

    override fun testApiAsync() = braviaClient.testLocalApiAsync()

    override fun refreshUiState() {
        BridgeState.update {
            it.copy(
                controlMode = modeName,
                showAccessibilityButton = false,
                accessibilityEnabled = false
            )
        }
    }

    override fun shutdown() = braviaClient.shutdown()
}
