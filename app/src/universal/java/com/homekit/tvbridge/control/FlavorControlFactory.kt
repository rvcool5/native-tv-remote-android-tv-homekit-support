package com.homekit.tvbridge.control

import android.content.Context
import android.util.Log
import com.homekit.tvbridge.bravia.BraviaClient
import com.homekit.tvbridge.bravia.BraviaSettings
import com.homekit.tvbridge.state.BridgeState
import com.homekit.tvbridge.universal.UniversalTvController
import io.github.hapjava.characteristics.impl.television.RemoteKeyEnum
import java.util.concurrent.Executors

/**
 * Universal flavor factory: probes http://127.0.0.1/sony/system at startup and
 * selects Sony Bravia IRCC mode if available, otherwise Universal Android TV mode.
 */
object FlavorControlFactory {
    fun create(context: Context): TvControlBackend {
        val appContext = context.applicationContext
        val braviaClient = BraviaClient(pskProvider = { BraviaSettings.getPsk(appContext) })
        val sonyBackend = SonyTvBackend(appContext, braviaClient)
        val universalBackend = UniversalTvController(appContext)
        return AutoDetectTvBackend(braviaClient, sonyBackend, universalBackend)
    }

    fun openAccessibilitySettings(context: Context) {
        UniversalTvController.openAccessibilitySettings(context)
    }
}

private class AutoDetectTvBackend(
    private val braviaClient: BraviaClient,
    private val sonyBackend: SonyTvBackend,
    private val universalBackend: UniversalTvController
) : TvControlBackend {

    private val tag = "AutoDetectTvBackend"
    private val probeExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "TvModeProbe").apply { isDaemon = true }
    }

    @Volatile
    private var active: TvControlBackend = universalBackend

    override val modeName: String
        get() = active.modeName

    override val showAccessibilityButton: Boolean
        get() = active.showAccessibilityButton

    override fun initializeAsync() {
        BridgeState.update { it.copy(controlMode = "Detecting TV…") }
        probeExecutor.execute {
            val isSony = try {
                braviaClient.probeSonyApiSync()
            } catch (t: Throwable) {
                Log.w(tag, "Sony probe failed", t)
                false
            }
            active = if (isSony) sonyBackend else universalBackend
            val detectedMsg = if (isSony) {
                "Auto-detected Sony Bravia IP Control (http://127.0.0.1/sony/system)"
            } else {
                "Sony API not found on 127.0.0.1 — switched to Universal Android TV Mode"
            }
            Log.i(tag, detectedMsg)
            BridgeState.recordEvent(detectedMsg)
            active.initializeAsync()
        }
    }

    override fun sendRemoteKey(key: RemoteKeyEnum) = active.sendRemoteKey(key)

    override fun setPower(on: Boolean) = active.setPower(on)

    override fun setVolume(volume: Int) = active.setVolume(volume)

    override fun stepVolume(increment: Boolean) = active.stepVolume(increment)

    override fun setMute(muted: Boolean) = active.setMute(muted)

    override fun setInput(identifier: Int) = active.setInput(identifier)

    override fun openTvSettings() = active.openTvSettings()

    override fun openWifiSettings() = active.openWifiSettings()

    override fun getPowerStatusSync(): Boolean? = active.getPowerStatusSync()

    override fun getVolumeInfoSync(): Pair<Int, Boolean>? = active.getVolumeInfoSync()

    override fun testApiAsync() = active.testApiAsync()

    override fun refreshUiState() = active.refreshUiState()

    override fun shutdown() {
        probeExecutor.shutdownNow()
        sonyBackend.shutdown()
        universalBackend.shutdown()
    }
}
