package com.homekit.tvbridge.universal

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.provider.Settings
import android.util.Log
import android.view.KeyEvent
import android.view.View
import com.homekit.tvbridge.control.MediaKeyHelper
import com.homekit.tvbridge.control.TvAppLauncher
import com.homekit.tvbridge.control.TvControlBackend
import com.homekit.tvbridge.state.BridgeState
import io.github.hapjava.characteristics.impl.television.RemoteKeyEnum
import kotlin.math.roundToInt

/**
 * Universal Android TV / Google TV controller using AudioManager (volume, mute, media keys)
 * and TvRemoteAccessibilityService (D-pad focus navigation, Select, Back, Home).
 */
class UniversalTvController(
    private val context: Context
) : TvControlBackend {

    private val tag = "UniversalTvController"
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    override val modeName: String = "Universal Android TV"
    override val showAccessibilityButton: Boolean = true

    override fun initializeAsync() {
        refreshUiState()
        val enabled = isAccessibilityReady()
        BridgeState.recordEvent(
            if (enabled) {
                "Universal mode active (Accessibility ready)"
            } else {
                "Universal mode active — tap Enable Accessibility Control"
            }
        )
    }

    override fun sendRemoteKey(key: RemoteKeyEnum) {
        val service = TvRemoteAccessibilityService.instance
        when (key) {
            RemoteKeyEnum.ARROW_UP -> requireService(service, "Up") { moveFocus(View.FOCUS_UP, "Up") }
            RemoteKeyEnum.ARROW_DOWN -> requireService(service, "Down") { moveFocus(View.FOCUS_DOWN, "Down") }
            RemoteKeyEnum.ARROW_LEFT -> requireService(service, "Left") { moveFocus(View.FOCUS_LEFT, "Left") }
            RemoteKeyEnum.ARROW_RIGHT -> requireService(service, "Right") { moveFocus(View.FOCUS_RIGHT, "Right") }
            RemoteKeyEnum.SELECT -> requireService(service, "Select") { select() }
            RemoteKeyEnum.BACK -> requireService(service, "Back") { back() }
            RemoteKeyEnum.EXIT -> requireService(service, "Home") { home() }
            RemoteKeyEnum.INFO -> BridgeState.recordEvent("Info key not supported in Universal mode")
            RemoteKeyEnum.PLAY_PAUSE -> MediaKeyHelper.dispatchPlayPause(appContext)
            RemoteKeyEnum.FAST_FORWARD ->
                MediaKeyHelper.dispatchMediaKey(appContext, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, "KEYCODE_MEDIA_FAST_FORWARD")
            RemoteKeyEnum.REWIND ->
                MediaKeyHelper.dispatchMediaKey(appContext, KeyEvent.KEYCODE_MEDIA_REWIND, "KEYCODE_MEDIA_REWIND")
            RemoteKeyEnum.NEXT_TRACK ->
                MediaKeyHelper.dispatchMediaKey(appContext, KeyEvent.KEYCODE_MEDIA_NEXT, "KEYCODE_MEDIA_NEXT")
            RemoteKeyEnum.PREV_TRACK ->
                MediaKeyHelper.dispatchMediaKey(appContext, KeyEvent.KEYCODE_MEDIA_PREVIOUS, "KEYCODE_MEDIA_PREVIOUS")
        }
    }

    override fun setPower(on: Boolean) {
        if (!on) {
            val service = TvRemoteAccessibilityService.instance
            if (service != null) {
                service.sleepIfSupported()
            } else {
                BridgeState.recordEvent("Enable Accessibility Control for Power Off / Sleep")
            }
        } else {
            BridgeState.recordEvent("Power ON wake requires Sony IP Control or HDMI-CEC")
        }
    }

    override fun setVolume(volume: Int) {
        val am = audioManager ?: return
        try {
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            val target = ((volume.coerceIn(0, 100) / 100f) * max).roundToInt()
            am.setStreamVolume(AudioManager.STREAM_MUSIC, target, AudioManager.FLAG_SHOW_UI)
            BridgeState.recordEvent("AudioManager Volume -> ${volume.coerceIn(0, 100)}% ($target/$max)")
        } catch (t: Throwable) {
            Log.w(tag, "setVolume failed", t)
            BridgeState.recordEvent("Volume error: ${t.javaClass.simpleName}")
        }
    }

    override fun stepVolume(increment: Boolean) {
        val am = audioManager ?: return
        try {
            val direction = if (increment) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI)
            BridgeState.recordEvent("AudioManager Volume ${if (increment) "UP" else "DOWN"}")
        } catch (t: Throwable) {
            Log.w(tag, "stepVolume failed", t)
            BridgeState.recordEvent("Volume step error: ${t.javaClass.simpleName}")
        }
    }

    override fun setMute(muted: Boolean) {
        val am = audioManager ?: return
        try {
            val direction = if (muted) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI)
            BridgeState.recordEvent("AudioManager Mute -> $muted")
        } catch (t: Throwable) {
            Log.w(tag, "setMute failed", t)
            BridgeState.recordEvent("Mute error: ${t.javaClass.simpleName}")
        }
    }

    override fun setInput(identifier: Int) {
        when (identifier) {
            TvAppLauncher.INPUT_ID_HOME -> {
                val service = TvRemoteAccessibilityService.instance
                requireService(service, "Home") { home() }
            }
            TvAppLauncher.INPUT_ID_TV_SETTINGS -> openTvSettings()
            TvAppLauncher.INPUT_ID_WIFI_SETTINGS -> openWifiSettings()
            TvAppLauncher.INPUT_ID_FREE_MEMORY -> TvAppLauncher.freeTvMemoryAsync(appContext)
            else -> {
                val app = TvAppLauncher.findAppByIdentifier(identifier)
                if (app != null) {
                    TvAppLauncher.launchApp(appContext, app)
                } else {
                    BridgeState.recordEvent("HDMI switching requires Sony IP Control (port ${identifier - 1})")
                }
            }
        }
    }

    override fun openTvSettings() {
        TvAppLauncher.openTvSettings(appContext)
    }

    override fun openWifiSettings() {
        TvAppLauncher.openWifiSettings(appContext)
    }

    override fun getPowerStatusSync(): Boolean? = true

    override fun getVolumeInfoSync(): Pair<Int, Boolean>? {
        val am = audioManager ?: return null
        return try {
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            val current = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            val pct = ((current.toFloat() / max.toFloat()) * 100f).roundToInt().coerceIn(0, 100)
            val muted = am.isStreamMute(AudioManager.STREAM_MUSIC)
            pct to muted
        } catch (_: Throwable) {
            null
        }
    }

    override fun testApiAsync() {
        val volInfo = getVolumeInfoSync()
        val a11y = isAccessibilityReady()
        val summary = "Universal Test: A11y=${if (a11y) "ENABLED" else "OFF"}, " +
            if (volInfo != null) "Vol=${volInfo.first}%, Mute=${volInfo.second}" else "Vol=ERR"
        Log.i(tag, summary)
        BridgeState.recordEvent(summary)
        refreshUiState()
    }

    override fun refreshUiState() {
        val enabled = isAccessibilityReady()
        BridgeState.update {
            it.copy(
                controlMode = modeName,
                showAccessibilityButton = true,
                accessibilityEnabled = enabled
            )
        }
    }

    override fun shutdown() {
        // Nothing to tear down for AudioManager / AccessibilityService.
    }

    fun isAccessibilityReady(): Boolean =
        TvRemoteAccessibilityService.isConnected() ||
            TvRemoteAccessibilityService.isEnabledInSettings(appContext)

    private inline fun requireService(
        service: TvRemoteAccessibilityService?,
        label: String,
        action: TvRemoteAccessibilityService.() -> Unit
    ) {
        if (service != null) {
            service.action()
        } else {
            BridgeState.recordEvent("Enable Accessibility Control for $label")
        }
    }

    companion object {
        fun openAccessibilitySettings(context: Context) {
            try {
                val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
            } catch (t: Throwable) {
                BridgeState.recordCrash("Failed opening Accessibility settings", t, persist = false)
            }
        }
    }
}
