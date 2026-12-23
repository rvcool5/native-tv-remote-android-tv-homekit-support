package com.homekit.tvbridge.hap

import android.content.Context
import android.util.Log
import com.homekit.tvbridge.BuildConfig
import com.homekit.tvbridge.control.TvAppLauncher
import com.homekit.tvbridge.control.TvControlBackend
import com.homekit.tvbridge.state.BridgeState
import io.github.hapjava.accessories.InputSourceAccessory
import io.github.hapjava.accessories.TelevisionAccessory
import io.github.hapjava.accessories.TelevisionSpeakerAccessory
import io.github.hapjava.accessories.optionalcharacteristic.AccessoryWithIdentifier
import io.github.hapjava.accessories.optionalcharacteristic.AccessoryWithInputDeviceType
import io.github.hapjava.accessories.optionalcharacteristic.AccessoryWithName
import io.github.hapjava.accessories.optionalcharacteristic.AccessoryWithPowerMode
import io.github.hapjava.accessories.optionalcharacteristic.AccessoryWithTargetVisibilityState
import io.github.hapjava.accessories.optionalcharacteristic.AccessoryWithVolume
import io.github.hapjava.accessories.optionalcharacteristic.AccessoryWithVolumeControlType
import io.github.hapjava.accessories.optionalcharacteristic.AccessoryWithVolumeSelector
import io.github.hapjava.characteristics.HomekitCharacteristicChangeCallback
import io.github.hapjava.characteristics.impl.common.IsConfiguredEnum
import io.github.hapjava.characteristics.impl.inputsource.CurrentVisibilityStateEnum
import io.github.hapjava.characteristics.impl.inputsource.InputDeviceTypeEnum
import io.github.hapjava.characteristics.impl.inputsource.InputSourceTypeEnum
import io.github.hapjava.characteristics.impl.inputsource.TargetVisibilityStateEnum
import io.github.hapjava.characteristics.impl.television.PowerModeEnum
import io.github.hapjava.characteristics.impl.television.RemoteKeyEnum
import io.github.hapjava.characteristics.impl.television.SleepDiscoveryModeEnum
import io.github.hapjava.characteristics.impl.televisionspeaker.VolumeControlTypeEnum
import io.github.hapjava.characteristics.impl.televisionspeaker.VolumeSelectorEnum
import io.github.hapjava.services.Service
import io.github.hapjava.services.impl.InputSourceService
import io.github.hapjava.services.impl.TelevisionService
import io.github.hapjava.services.impl.TelevisionSpeakerService
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Standalone HomeKit Television accessory (aid=1, HAP Category 31).
 *
 * IMPORTANT: HomekitRegistry.reset() in HAP-Java 2.0.7 flattens every service's
 * getLinkedServices() directly into the accessory's service list. Therefore
 * getServices() MUST return only [tvService], with speakerService and all
 * InputSourceServices attached via tvService.addLinkedService(...), otherwise
 * HAP-Java emits duplicate services & duplicate IIDs in GET /accessories
 * (which causes iOS to reject pairing with OSStatus 200500).
 */
class SonyTelevisionAccessory(
    private val context: Context,
    private val backend: TvControlBackend,
    initialName: String = "Sony Android TV",
    private val serialNumber: String = "SONY-HAP-0001"
) : TelevisionAccessory, AccessoryWithPowerMode {

    private val tag = "SonyTvAccessory"

    private val active = AtomicBoolean(true)
    private val activeIdentifier = AtomicInteger(1)
    private val configuredName = AtomicReference(initialName)
    private val muted = AtomicBoolean(false)
    private val speakerVolume = AtomicInteger(20)

    @Volatile
    private var activeCallback: HomekitCharacteristicChangeCallback? = null

    @Volatile
    private var activeIdCallback: HomekitCharacteristicChangeCallback? = null

    @Volatile
    private var configuredNameCallback: HomekitCharacteristicChangeCallback? = null

    @Volatile
    private var sleepModeCallback: HomekitCharacteristicChangeCallback? = null

    @Volatile
    private var muteCallback: HomekitCharacteristicChangeCallback? = null

    @Volatile
    private var volumeCallback: HomekitCharacteristicChangeCallback? = null

    @Volatile
    private var volumeTypeCallback: HomekitCharacteristicChangeCallback? = null

    private inner class TvInputSource(
        private val inputId: Int,
        initialLabel: String,
        private val sourceType: InputSourceTypeEnum,
        private val deviceType: InputDeviceTypeEnum = InputDeviceTypeEnum.TV
    ) : InputSourceAccessory,
        AccessoryWithIdentifier,
        AccessoryWithName,
        AccessoryWithInputDeviceType,
        AccessoryWithTargetVisibilityState {

        private val label = AtomicReference(initialLabel)
        private val configured = AtomicReference(IsConfiguredEnum.CONFIGURED)
        private val currentVisibility = AtomicReference(CurrentVisibilityStateEnum.SHOWN)
        private val targetVisibility = AtomicReference(TargetVisibilityStateEnum.SHOWN)

        @Volatile
        private var nameCallback: HomekitCharacteristicChangeCallback? = null

        @Volatile
        private var configuredCallback: HomekitCharacteristicChangeCallback? = null

        @Volatile
        private var sourceTypeCallback: HomekitCharacteristicChangeCallback? = null

        @Volatile
        private var deviceTypeCallback: HomekitCharacteristicChangeCallback? = null

        @Volatile
        private var visibilityCallback: HomekitCharacteristicChangeCallback? = null

        @Volatile
        private var targetVisibilityCallback: HomekitCharacteristicChangeCallback? = null

        override fun getId(): Int = 10 + inputId

        override fun getIdentifier(): CompletableFuture<Int> =
            CompletableFuture.completedFuture(inputId)

        override fun getName(): CompletableFuture<String> =
            CompletableFuture.completedFuture(label.get())

        override fun identify() {
            this@SonyTelevisionAccessory.identify()
        }

        override fun getSerialNumber(): CompletableFuture<String> =
            CompletableFuture.completedFuture("$serialNumber-IN$inputId")

        override fun getModel(): CompletableFuture<String> =
            CompletableFuture.completedFuture("Bravia Input")

        override fun getManufacturer(): CompletableFuture<String> =
            CompletableFuture.completedFuture("Sony")

        override fun getFirmwareRevision(): CompletableFuture<String> =
            CompletableFuture.completedFuture(BuildConfig.VERSION_NAME.substringBefore('-'))

        override fun getConfiguredName(): CompletableFuture<String> =
            CompletableFuture.completedFuture(label.get())

        override fun setConfiguredName(value: String): CompletableFuture<Void> {
            label.set(value)
            nameCallback?.changed()
            return CompletableFuture.completedFuture(null)
        }

        override fun subscribeConfiguredName(callback: HomekitCharacteristicChangeCallback) {
            nameCallback = callback
        }

        override fun unsubscribeConfiguredName() {
            nameCallback = null
        }

        override fun isConfigured(): CompletableFuture<IsConfiguredEnum> =
            CompletableFuture.completedFuture(configured.get())

        override fun setIsConfigured(value: IsConfiguredEnum): CompletableFuture<Void> {
            configured.set(value)
            configuredCallback?.changed()
            return CompletableFuture.completedFuture(null)
        }

        override fun subscribeIsConfigured(callback: HomekitCharacteristicChangeCallback) {
            configuredCallback = callback
        }

        override fun unsubscribeIsConfigured() {
            configuredCallback = null
        }

        override fun getInputSourceType(): CompletableFuture<InputSourceTypeEnum> =
            CompletableFuture.completedFuture(sourceType)

        override fun subscribeInputSourceType(callback: HomekitCharacteristicChangeCallback) {
            sourceTypeCallback = callback
        }

        override fun unsubscribeInputSourceType() {
            sourceTypeCallback = null
        }

        override fun getInputDeviceType(): CompletableFuture<InputDeviceTypeEnum> =
            CompletableFuture.completedFuture(deviceType)

        override fun subscribeInputDeviceType(callback: HomekitCharacteristicChangeCallback) {
            deviceTypeCallback = callback
        }

        override fun unsubscribeInputDeviceType() {
            deviceTypeCallback = null
        }

        override fun getCurrentVisibilityState(): CompletableFuture<CurrentVisibilityStateEnum> =
            CompletableFuture.completedFuture(currentVisibility.get())

        override fun subscribeCurrentVisibilityState(callback: HomekitCharacteristicChangeCallback) {
            visibilityCallback = callback
        }

        override fun unsubscribeCurrentVisibilityState() {
            visibilityCallback = null
        }

        override fun getTargetVisibilityState(): CompletableFuture<TargetVisibilityStateEnum> =
            CompletableFuture.completedFuture(targetVisibility.get())

        override fun setTargetVisibilityState(value: TargetVisibilityStateEnum): CompletableFuture<Void> {
            targetVisibility.set(value)
            currentVisibility.set(
                if (value == TargetVisibilityStateEnum.SHOWN) {
                    CurrentVisibilityStateEnum.SHOWN
                } else {
                    CurrentVisibilityStateEnum.HIDDEN
                }
            )
            targetVisibilityCallback?.changed()
            visibilityCallback?.changed()
            return CompletableFuture.completedFuture(null)
        }

        override fun subscribeTargetVisibilityState(callback: HomekitCharacteristicChangeCallback) {
            targetVisibilityCallback = callback
        }

        override fun unsubscribeTargetVisibilityState() {
            targetVisibilityCallback = null
        }
    }

    private val speakerAccessory = object :
        TelevisionSpeakerAccessory,
        AccessoryWithVolume,
        AccessoryWithVolumeSelector,
        AccessoryWithVolumeControlType {

        override fun getId(): Int = 1

        override fun getName(): CompletableFuture<String> =
            CompletableFuture.completedFuture("TV Speaker")

        override fun identify() {
            this@SonyTelevisionAccessory.identify()
        }

        override fun getSerialNumber(): CompletableFuture<String> =
            CompletableFuture.completedFuture("$serialNumber-SPK")

        override fun getModel(): CompletableFuture<String> =
            CompletableFuture.completedFuture("Bravia Speaker")

        override fun getManufacturer(): CompletableFuture<String> =
            CompletableFuture.completedFuture("Sony")

        override fun getFirmwareRevision(): CompletableFuture<String> =
            CompletableFuture.completedFuture(BuildConfig.VERSION_NAME.substringBefore('-'))

        override fun isMuted(): CompletableFuture<Boolean> =
            CompletableFuture.completedFuture(muted.get())

        override fun setMute(value: Boolean): CompletableFuture<Void> {
            Log.i(tag, "HomeKit Mute -> $value")
            muted.set(value)
            backend.setMute(value)
            muteCallback?.changed()
            return CompletableFuture.completedFuture(null)
        }

        override fun subscribeMuteState(callback: HomekitCharacteristicChangeCallback) {
            muteCallback = callback
        }

        override fun unsubscribeMuteState() {
            muteCallback = null
        }

        override fun getVolume(): CompletableFuture<Int> =
            CompletableFuture.completedFuture(speakerVolume.get())

        override fun setVolume(value: Int): CompletableFuture<Void> {
            val clamped = value.coerceIn(0, 100)
            Log.i(tag, "HomeKit Volume -> $clamped")
            speakerVolume.set(clamped)
            backend.setVolume(clamped)
            volumeCallback?.changed()
            return CompletableFuture.completedFuture(null)
        }

        override fun subscribeVolume(callback: HomekitCharacteristicChangeCallback) {
            volumeCallback = callback
        }

        override fun unsubscribeVolume() {
            volumeCallback = null
        }

        override fun setVolumeSelector(selector: VolumeSelectorEnum): CompletableFuture<Void> {
            val increment = selector == VolumeSelectorEnum.INCREMENT
            Log.i(tag, "HomeKit VolumeSelector -> $selector")
            BridgeState.recordEvent("HomeKit Volume -> ${if (increment) "UP" else "DOWN"}")
            val updated = (speakerVolume.get() + if (increment) 1 else -1).coerceIn(0, 100)
            speakerVolume.set(updated)
            backend.stepVolume(increment)
            volumeCallback?.changed()
            return CompletableFuture.completedFuture(null)
        }

        // RELATIVE lets iOS Control Center Remote bind the iPhone's hardware Volume Up/Down buttons.
        override fun getVolumeControlType(): CompletableFuture<VolumeControlTypeEnum> =
            CompletableFuture.completedFuture(VolumeControlTypeEnum.RELATIVE)

        override fun subscribeVolumeControlType(callback: HomekitCharacteristicChangeCallback) {
            volumeTypeCallback = callback
        }

        override fun unsubscribeVolumeControlType() {
            volumeTypeCallback = null
        }
    }

    private val inputSources: List<TvInputSource> = buildList {
        add(TvInputSource(TvAppLauncher.INPUT_ID_HOME, "Home", InputSourceTypeEnum.HOME_SCREEN))
        add(TvInputSource(TvAppLauncher.INPUT_ID_HDMI_1, "HDMI 1", InputSourceTypeEnum.HDMI))
        add(TvInputSource(TvAppLauncher.INPUT_ID_HDMI_2, "HDMI 2", InputSourceTypeEnum.HDMI))
        add(TvInputSource(TvAppLauncher.INPUT_ID_HDMI_3, "HDMI 3", InputSourceTypeEnum.HDMI))
        add(TvInputSource(TvAppLauncher.INPUT_ID_HDMI_4, "HDMI 4", InputSourceTypeEnum.HDMI))

        // Only expose installed TV streaming apps so Apple Home's Input picker stays clean.
        for (app in TvAppLauncher.getInstalledApps(context)) {
            add(
                TvInputSource(
                    inputId = app.identifier,
                    initialLabel = app.displayName,
                    sourceType = InputSourceTypeEnum.APPLICATION,
                    deviceType = InputDeviceTypeEnum.PLAYBACK
                )
            )
        }

        // Utility action to clear background TV apps and report freed memory in Last Event.
        add(
            TvInputSource(
                inputId = TvAppLauncher.INPUT_ID_FREE_MEMORY,
                initialLabel = "Free TV Memory",
                sourceType = InputSourceTypeEnum.APPLICATION,
                deviceType = InputDeviceTypeEnum.OTHER
            )
        )
    }

    private val inputLabelsById: Map<Int, String> = mapOf(
        TvAppLauncher.INPUT_ID_HOME to "Home",
        TvAppLauncher.INPUT_ID_HDMI_1 to "HDMI 1",
        TvAppLauncher.INPUT_ID_HDMI_2 to "HDMI 2",
        TvAppLauncher.INPUT_ID_HDMI_3 to "HDMI 3",
        TvAppLauncher.INPUT_ID_HDMI_4 to "HDMI 4",
        TvAppLauncher.INPUT_ID_FREE_MEMORY to "Free TV Memory"
    ) + TvAppLauncher.SUPPORTED_APPS.associate { it.identifier to it.displayName }

    private val speakerService: TelevisionSpeakerService by lazy {
        TelevisionSpeakerService(speakerAccessory)
    }

    private val inputServices: List<InputSourceService> by lazy {
        inputSources.map { InputSourceService(it) }
    }

    private val tvService: TelevisionService by lazy {
        TelevisionService(this).apply {
            addLinkedService(speakerService)
            inputServices.forEach { addLinkedService(it) }
        }
    }

    // Standalone HomeKit Television accessory uses aid=1 (paired with ci=31 in mDNS).
    override fun getId(): Int = 1

    override fun getName(): CompletableFuture<String> =
        CompletableFuture.completedFuture(configuredName.get())

    override fun identify() {
        Log.i(tag, "HomeKit Identify requested")
        BridgeState.recordEvent("HomeKit Identify requested")
    }

    override fun getSerialNumber(): CompletableFuture<String> =
        CompletableFuture.completedFuture(serialNumber)

    override fun getModel(): CompletableFuture<String> =
        CompletableFuture.completedFuture("Bravia Android TV")

    override fun getManufacturer(): CompletableFuture<String> =
        CompletableFuture.completedFuture("Sony")

    override fun getFirmwareRevision(): CompletableFuture<String> =
        CompletableFuture.completedFuture(BuildConfig.VERSION_NAME.substringBefore('-'))

    // Return ONLY tvService so HomekitRegistry.reset() adds linked services once without duplicates.
    override fun getServices(): Collection<Service> = listOf<Service>(tvService)

    override fun getPrimaryService(): Service = tvService

    override fun isActive(): CompletableFuture<Boolean> =
        CompletableFuture.completedFuture(active.get())

    override fun setActive(isActive: Boolean): CompletableFuture<Void> {
        Log.i(tag, "HomeKit Power -> ${if (isActive) "ON" else "OFF"}")
        active.set(isActive)
        backend.setPower(isActive)
        activeCallback?.changed()
        return CompletableFuture.completedFuture(null)
    }

    override fun subscribeActive(callback: HomekitCharacteristicChangeCallback) {
        activeCallback = callback
    }

    override fun unsubscribeActive() {
        activeCallback = null
    }

    override fun getActiveIdentifier(): CompletableFuture<Int> =
        CompletableFuture.completedFuture(activeIdentifier.get())

    override fun setActiveIdentifier(identifier: Int): CompletableFuture<Void> {
        val validId = if (inputLabelsById.containsKey(identifier)) identifier else TvAppLauncher.INPUT_ID_HOME
        val inputName = inputLabelsById[validId] ?: "Input $validId"
        BridgeState.recordEvent("HomeKit Input -> $inputName (#$validId)")

        if (validId == TvAppLauncher.INPUT_ID_FREE_MEMORY) {
            backend.setInput(validId)
            // Keep Home selected so "Free TV Memory" can be tapped again anytime.
            activeIdentifier.set(TvAppLauncher.INPUT_ID_HOME)
            activeIdCallback?.changed()
        } else {
            activeIdentifier.set(validId)
            backend.setInput(validId)
            activeIdCallback?.changed()
        }
        return CompletableFuture.completedFuture(null)
    }

    override fun subscribeActiveIdentifier(callback: HomekitCharacteristicChangeCallback) {
        activeIdCallback = callback
    }

    override fun unsubscribeActiveIdentifier() {
        activeIdCallback = null
    }

    override fun getConfiguredName(): CompletableFuture<String> =
        CompletableFuture.completedFuture(configuredName.get())

    override fun setConfiguredName(name: String): CompletableFuture<Void> {
        configuredName.set(name)
        configuredNameCallback?.changed()
        return CompletableFuture.completedFuture(null)
    }

    override fun subscribeConfiguredName(callback: HomekitCharacteristicChangeCallback) {
        configuredNameCallback = callback
    }

    override fun unsubscribeConfiguredName() {
        configuredNameCallback = null
    }

    override fun setRemoteKey(key: RemoteKeyEnum): CompletableFuture<Void> {
        Log.i(tag, "HomeKit RemoteKey -> $key")
        backend.sendRemoteKey(key)
        return CompletableFuture.completedFuture(null)
    }

    override fun getSleepDiscoveryMode(): CompletableFuture<SleepDiscoveryModeEnum> =
        CompletableFuture.completedFuture(SleepDiscoveryModeEnum.ALWAYS_DISCOVERABLE)

    override fun subscribeSleepDiscoveryMode(callback: HomekitCharacteristicChangeCallback) {
        sleepModeCallback = callback
    }

    override fun unsubscribeSleepDiscoveryMode() {
        sleepModeCallback = null
    }

    override fun setPowerMode(mode: PowerModeEnum): CompletableFuture<Void> {
        Log.i(tag, "HomeKit PowerMode -> $mode")
        if (mode == PowerModeEnum.SHOW) {
            BridgeState.recordEvent("HomeKit View TV Settings -> Opening Settings")
            backend.openTvSettings()
        } else {
            BridgeState.recordEvent("HomeKit PowerMode -> $mode")
        }
        return CompletableFuture.completedFuture(null)
    }

    fun syncFromDevice() {
        try {
            backend.getPowerStatusSync()?.let { isOn ->
                if (active.getAndSet(isOn) != isOn) {
                    activeCallback?.changed()
                }
            }
            backend.getVolumeInfoSync()?.let { (vol, isMuted) ->
                if (speakerVolume.getAndSet(vol) != vol) {
                    volumeCallback?.changed()
                }
                if (muted.getAndSet(isMuted) != isMuted) {
                    muteCallback?.changed()
                }
            }
        } catch (t: Throwable) {
            Log.w(tag, "syncFromDevice failed", t)
        }
    }
}
