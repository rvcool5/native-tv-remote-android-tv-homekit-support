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
 * InputSourceServices attached via tvService.addLinkedService(...).
 *
 * All InputSource items use strictly sequential Identifiers (1, 2, 3, ...),
 * non-blank ConfiguredName, IsConfigured = 1 (CONFIGURED), and
 * CurrentVisibilityState = 0 (SHOWN) so Apple Home displays them cleanly.
 */
class SonyTelevisionAccessory(
    private val context: Context,
    private val backend: TvControlBackend,
    initialName: String = TvAppLauncher.resolveTvDeviceName(context),
    private val baseSerialNumber: String = "SONY-HAP-0001"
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

    private sealed class InputAction {
        data object Home : InputAction()
        data class Hdmi(val port: Int) : InputAction()
        data class LaunchApp(val spec: TvAppLauncher.AppInputSpec) : InputAction()
        data object TvSettings : InputAction()
        data object WifiSettings : InputAction()
        data object FreeMemory : InputAction()
    }

    private data class InputEntry(
        val identifier: Int,
        val label: String,
        val sourceType: InputSourceTypeEnum,
        val deviceType: InputDeviceTypeEnum,
        val action: InputAction
    )

    private inner class TvInputSource(
        private val inputId: Int,
        initialLabel: String,
        private val sourceType: InputSourceTypeEnum,
        private val deviceType: InputDeviceTypeEnum
    ) : InputSourceAccessory,
        AccessoryWithIdentifier,
        AccessoryWithName,
        AccessoryWithInputDeviceType,
        AccessoryWithTargetVisibilityState {

        private val label = AtomicReference(initialLabel)
        private val configured = AtomicReference(IsConfiguredEnum.CONFIGURED) // code = 1
        private val currentVisibility = AtomicReference(CurrentVisibilityStateEnum.SHOWN) // code = 0
        private val targetVisibility = AtomicReference(TargetVisibilityStateEnum.SHOWN) // code = 0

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
            CompletableFuture.completedFuture("$baseSerialNumber-IN$inputId")

        override fun getModel(): CompletableFuture<String> =
            CompletableFuture.completedFuture("Bravia Input")

        override fun getManufacturer(): CompletableFuture<String> =
            CompletableFuture.completedFuture("Sony")

        override fun getFirmwareRevision(): CompletableFuture<String> =
            CompletableFuture.completedFuture(BuildConfig.VERSION_NAME.substringBefore('-'))

        override fun getConfiguredName(): CompletableFuture<String> =
            CompletableFuture.completedFuture(label.get())

        override fun setConfiguredName(value: String): CompletableFuture<Void> {
            val clean = value.trim().ifEmpty { label.get() }
            label.set(clean)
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
            CompletableFuture.completedFuture("$baseSerialNumber-SPK")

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

    // Cache installed streaming apps once per accessory instance.
    private val installedApps: List<TvAppLauncher.AppInputSpec> =
        TvAppLauncher.getInstalledApps(context)

    // TV InputSource wheel order (strictly sequential Identifier 1, 2, 3...):
    // 1. Home (Identifier = 1)
    // 2. Installed Apps (YouTube, Netflix, Prime Video, JioHotstar, Apple TV, Sony LIV, Zee5)
    // 3. TV Settings and Network & Wi-Fi
    // 4. HDMI 1, HDMI 2, HDMI 3, HDMI 4
    // 5. Kill All Apps & Free Memory
    private val inputEntries: List<InputEntry> = buildList {
        var nextId = 1
        add(InputEntry(nextId++, "Home", InputSourceTypeEnum.HOME_SCREEN, InputDeviceTypeEnum.TV, InputAction.Home))

        for (app in installedApps) {
            add(
                InputEntry(
                    identifier = nextId++,
                    label = app.displayName,
                    sourceType = InputSourceTypeEnum.APPLICATION,
                    deviceType = InputDeviceTypeEnum.PLAYBACK,
                    action = InputAction.LaunchApp(app)
                )
            )
        }

        add(
            InputEntry(
                identifier = nextId++,
                label = "TV Settings",
                sourceType = InputSourceTypeEnum.APPLICATION,
                deviceType = InputDeviceTypeEnum.OTHER,
                action = InputAction.TvSettings
            )
        )
        add(
            InputEntry(
                identifier = nextId++,
                label = "Network & Wi-Fi",
                sourceType = InputSourceTypeEnum.APPLICATION,
                deviceType = InputDeviceTypeEnum.OTHER,
                action = InputAction.WifiSettings
            )
        )

        add(InputEntry(nextId++, "HDMI 1", InputSourceTypeEnum.HDMI, InputDeviceTypeEnum.TV, InputAction.Hdmi(1)))
        add(InputEntry(nextId++, "HDMI 2", InputSourceTypeEnum.HDMI, InputDeviceTypeEnum.TV, InputAction.Hdmi(2)))
        add(InputEntry(nextId++, "HDMI 3", InputSourceTypeEnum.HDMI, InputDeviceTypeEnum.TV, InputAction.Hdmi(3)))
        add(InputEntry(nextId++, "HDMI 4", InputSourceTypeEnum.HDMI, InputDeviceTypeEnum.TV, InputAction.Hdmi(4)))

        add(
            InputEntry(
                identifier = nextId,
                label = "Kill All Apps & Free Memory",
                sourceType = InputSourceTypeEnum.APPLICATION,
                deviceType = InputDeviceTypeEnum.OTHER,
                action = InputAction.FreeMemory
            )
        )
    }

    private val inputEntriesById: Map<Int, InputEntry> =
        inputEntries.associateBy { it.identifier }

    private val inputSources: List<TvInputSource> = inputEntries.map { entry ->
        TvInputSource(
            inputId = entry.identifier,
            initialLabel = entry.label,
            sourceType = entry.sourceType,
            deviceType = entry.deviceType
        )
    }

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

    fun accessorySignature(): String {
        val inputsSig = inputEntries.joinToString(",") { "${it.identifier}:${it.label}" }
        return "${BuildConfig.VERSION_NAME}|name=${configuredName.get()}|ci=31|pureTv=true|vol=RELATIVE|pm=SHOW|in=[$inputsSig]"
    }

    override fun getId(): Int = 1

    override fun getName(): CompletableFuture<String> =
        CompletableFuture.completedFuture(configuredName.get())

    override fun identify() {
        Log.i(tag, "HomeKit Identify requested")
        BridgeState.recordEvent("HomeKit Identify requested")
    }

    override fun getSerialNumber(): CompletableFuture<String> =
        CompletableFuture.completedFuture(baseSerialNumber)

    override fun getModel(): CompletableFuture<String> =
        CompletableFuture.completedFuture("Bravia Android TV")

    override fun getManufacturer(): CompletableFuture<String> =
        CompletableFuture.completedFuture("Sony")

    override fun getFirmwareRevision(): CompletableFuture<String> =
        CompletableFuture.completedFuture(BuildConfig.VERSION_NAME.substringBefore('-'))

    // Return ONLY tvService so aid=1 (ci=31) is a pure standalone Television accessory.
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
        val entry = inputEntriesById[identifier] ?: inputEntries.first()
        BridgeState.recordEvent("HomeKit Input -> ${entry.label} (#${entry.identifier})")

        when (val action = entry.action) {
            is InputAction.Home -> {
                activeIdentifier.set(entry.identifier)
                backend.setInput(TvAppLauncher.INPUT_ID_HOME)
            }
            is InputAction.Hdmi -> {
                activeIdentifier.set(entry.identifier)
                backend.setInput(TvAppLauncher.INPUT_ID_HOME + action.port)
            }
            is InputAction.LaunchApp -> {
                activeIdentifier.set(entry.identifier)
                backend.setInput(action.spec.identifier)
            }
            is InputAction.TvSettings -> {
                backend.openTvSettings()
                activeIdentifier.set(1)
            }
            is InputAction.WifiSettings -> {
                backend.openWifiSettings()
                activeIdentifier.set(1)
            }
            is InputAction.FreeMemory -> {
                backend.setInput(TvAppLauncher.INPUT_ID_FREE_MEMORY)
                activeIdentifier.set(1)
            }
        }
        activeIdCallback?.changed()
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
