package com.homekit.tvbridge.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.homekit.tvbridge.R
import com.homekit.tvbridge.auth.HapAuthStore
import com.homekit.tvbridge.bravia.BraviaSettings
import com.homekit.tvbridge.control.FlavorControlFactory
import com.homekit.tvbridge.control.TvAppLauncher
import com.homekit.tvbridge.control.TvControlBackend
import com.homekit.tvbridge.hap.CryptoBootstrap
import com.homekit.tvbridge.hap.NsdHomekitAdvertiser
import com.homekit.tvbridge.hap.SonyTelevisionAccessory
import com.homekit.tvbridge.state.BridgeState
import com.homekit.tvbridge.state.ServiceStatus
import com.homekit.tvbridge.ui.MainActivity
import io.github.hapjava.server.impl.StandaloneTvServerFactory
import io.github.hapjava.server.impl.crypto.HAPSetupCodeUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

class HomekitTvService : Service() {

    private val tag = "HomekitTvService"
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lifecycleMutex = Mutex()

    @Volatile
    private var authStore: HapAuthStore? = null

    @Volatile
    private var controlBackend: TvControlBackend? = null

    @Volatile
    private var tvAccessory: SonyTelevisionAccessory? = null

    @Volatile
    private var nsdAdvertiser: NsdHomekitAdvertiser? = null

    @Volatile
    private var serverHandle: StandaloneTvServerFactory.Handle? = null

    private var multicastLock: WifiManager.MulticastLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallbackRegistered = false

    @Volatile
    private var networkLostSinceStart = false

    @Volatile
    private var activeAddress: String? = null

    @Volatile
    private var activeConfigIndex: Int = 1

    @Volatile
    private var currentPin: String = "--- -- ---"

    @Volatile
    private var currentPairedCount: Int = 0

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            handleNetworkEvent("onAvailable", network)
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            handleNetworkEvent("onLinkPropertiesChanged", network)
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            if (networkLostSinceStart) {
                handleNetworkEvent("onCapabilitiesChanged", network)
            }
        }

        override fun onLost(network: Network) {
            val stillIp = findLocalIpv4Address()?.hostAddress
            if (stillIp != null && stillIp == activeAddress) {
                Log.d(tag, "Secondary network lost, active IPv4 $stillIp still up — keeping JmDNS intact")
                return
            }
            networkLostSinceStart = true
            activeAddress = null
            Log.i(tag, "Network lost")
            BridgeState.recordEvent("Network lost — will re-register NSD on reconnect")
        }
    }

    private fun handleNetworkEvent(reason: String, network: Network) {
        serviceScope.launch {
            try {
                acquireLocksIfNeeded()
                val nextAddress = findLocalIpv4Address(network)?.hostAddress
                    ?: findLocalIpv4Address()?.hostAddress
                    ?: return@launch
                if (!networkLostSinceStart && serverHandle != null && nsdAdvertiser != null && nextAddress == activeAddress) {
                    Log.d(tag, "Ignoring $reason on $nextAddress — NSD/HAP already running on same IP")
                    return@launch
                }
                networkLostSinceStart = false
                Log.i(tag, "Network $reason on $nextAddress (was $activeAddress); starting NSD & HAP server")
                BridgeState.recordEvent("Wi-Fi/LAN IP changed ($nextAddress) — registering NSD")
                startHapServerOnIo(forceRestart = false)
            } catch (t: Throwable) {
                BridgeState.recordCrash("NetworkCallback ($reason) error", t)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        try {
            BridgeState.attachContext(this)
            BridgeState.update { it.copy(braviaPsk = BraviaSettings.getPsk(this)) }
            acquireLocksIfNeeded()
            createNotificationChannel()
            startInForeground(ServiceStatus.STARTING)
        } catch (t: Throwable) {
            BridgeState.recordCrash("Service onCreate error", t)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startInForegroundSafe(BridgeState.state.value.status)

        try {
            acquireLocksIfNeeded()
            registerNetworkCallbackIfNeeded()

            when (intent?.action) {
                ACTION_STOP -> {
                    stopSelf()
                    return START_NOT_STICKY
                }

                ACTION_RESTART -> {
                    BridgeState.clearSavedCrash()
                    serviceScope.launch {
                        startHapServerOnIo(forceRestart = true)
                    }
                }

                ACTION_RESET_PAIRINGS -> {
                    BridgeState.clearSavedCrash()
                    serviceScope.launch {
                        try {
                            ensureComponentsOnIo().first.resetPairings()
                            currentPairedCount = 0
                            BridgeState.recordEvent("Pairings cleared — re-advertising via NSD/mdnsd (sf=1)")
                            startHapServerOnIo(forceRestart = true, bumpConfigIndex = true)
                        } catch (t: Throwable) {
                            BridgeState.recordCrash("Reset pairings error", t)
                            updateNotificationSafe(ServiceStatus.ERROR)
                        }
                    }
                }

                ACTION_TEST_API -> {
                    serviceScope.launch {
                        try {
                            ensureComponentsOnIo().second.testApiAsync()
                        } catch (t: Throwable) {
                            BridgeState.recordCrash("Test API error", t)
                        }
                    }
                }

                ACTION_REFRESH_UI -> {
                    controlBackend?.refreshUiState()
                }

                else -> {
                    serviceScope.launch {
                        startHapServerOnIo(forceRestart = false)
                    }
                }
            }
        } catch (t: Throwable) {
            BridgeState.recordCrash("Service onStartCommand error", t)
            updateNotificationSafe(ServiceStatus.ERROR)
        }

        return START_STICKY
    }

    override fun onDestroy() {
        try {
            unregisterNetworkCallback()
            stopHapServer()
            controlBackend?.shutdown()
            releaseLocks()
            serviceScope.cancel()
            BridgeState.update { it.copy(status = ServiceStatus.STOPPED) }
        } catch (t: Throwable) {
            Log.e(tag, "Error during service destroy", t)
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun ensureComponentsOnIo(): Triple<HapAuthStore, TvControlBackend, SonyTelevisionAccessory> {
        val existingAuth = authStore
        val existingBackend = controlBackend
        val existingTv = tvAccessory
        if (existingAuth != null && existingBackend != null && existingTv != null) {
            return Triple(existingAuth, existingBackend, existingTv)
        }

        val cryptoResult = CryptoBootstrap.ensureInitialized()
        if (cryptoResult.missingClasses.isNotEmpty()) {
            throw IllegalStateException(
                "Missing crypto classes in DEX: ${cryptoResult.missingClasses.joinToString()}"
            )
        }
        BridgeState.recordEvent("Crypto ready: ${cryptoResult.providerSummary}")

        val newAuth = HapAuthStore(applicationContext) { count ->
            currentPairedCount = count
            BridgeState.update { it.copy(pairedCount = count) }
            updateNotificationSafe(BridgeState.state.value.status)
        }
        val newBackend = FlavorControlFactory.create(applicationContext)
        val deviceName = TvAppLauncher.resolveTvDeviceName(applicationContext)
        BridgeState.recordEvent("Detected TV device name: $deviceName")
        val newTv = SonyTelevisionAccessory(
            context = applicationContext,
            backend = newBackend,
            initialName = deviceName
        )

        authStore = newAuth
        controlBackend = newBackend
        tvAccessory = newTv
        currentPin = newAuth.pin
        currentPairedCount = newAuth.pairedCount()

        val setupUri = newAuth.buildSetupUri(StandaloneTvServerFactory.CATEGORY_TELEVISION)
        BridgeState.update {
            it.copy(
                pairingCode = newAuth.pin,
                setupUri = setupUri,
                macAddress = newAuth.mac,
                pairedCount = currentPairedCount
            )
        }

        return Triple(newAuth, newBackend, newTv)
    }

    private fun resolveConfigIndex(accessorySignature: String, forceBump: Boolean = false): Int {
        val prefs = getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
        val prevC = prefs.getInt(KEY_CONFIG_INDEX, INITIAL_CONFIG_FLOOR)
        val prevSig = prefs.getString(KEY_ACCESSORY_SIG, null)
        val sigChanged = prevSig != accessorySignature
        val nextC = if (forceBump || sigChanged || prevC < INITIAL_CONFIG_FLOOR) {
            val bumped = if (prevC >= 65534) 1 else (prevC + 1).coerceAtLeast(INITIAL_CONFIG_FLOOR)
            prefs.edit()
                .putInt(KEY_CONFIG_INDEX, bumped)
                .putString(KEY_ACCESSORY_SIG, accessorySignature)
                .commit()
            if (sigChanged) {
                Log.i(tag, "Accessory services/inputs changed — bumped c# from $prevC to $bumped")
            } else if (forceBump) {
                Log.i(tag, "Forced c# bump from $prevC to $bumped")
            }
            bumped
        } else {
            prevC.coerceAtLeast(1)
        }
        return nextC
    }

    private suspend fun startHapServerOnIo(
        forceRestart: Boolean = false,
        bumpConfigIndex: Boolean = false
    ) = lifecycleMutex.withLock {
        val currentAddress = findLocalIpv4Address()
        if (!forceRestart &&
            !networkLostSinceStart &&
            serverHandle != null &&
            nsdAdvertiser != null &&
            currentAddress != null &&
            currentAddress.hostAddress == activeAddress
        ) {
            Log.d(tag, "HAP/NSD already active on ${currentAddress.hostAddress} — skipping duplicate start")
            return@withLock
        }

        stopHapServer()
        BridgeState.update {
            it.copy(
                status = ServiceStatus.STARTING,
                errorMessage = null
            )
        }
        updateNotificationSafe(ServiceStatus.STARTING)

        try {
            acquireLocksIfNeeded()
            val (store, client, accessory) = ensureComponentsOnIo()
            val cNum = resolveConfigIndex(accessory.accessorySignature(), forceBump = bumpConfigIndex)
            activeConfigIndex = cNum

            val setupUri = store.buildSetupUri(StandaloneTvServerFactory.CATEGORY_TELEVISION)
            val sh = HAPSetupCodeUtils.generateSHA512Hash(store.setupId + store.mac)

            BridgeState.update {
                it.copy(
                    status = ServiceStatus.STARTING,
                    pairingCode = store.pin,
                    setupUri = setupUri,
                    macAddress = store.mac,
                    configIndex = cNum,
                    pairedCount = store.pairedCount(),
                    errorMessage = null
                )
            }
            updateNotificationSafe(ServiceStatus.STARTING)

            val address = currentAddress ?: findLocalIpv4Address()
                ?: throw IllegalStateException("No LAN IPv4 address found (check Wi-Fi/Ethernet)")

            activeAddress = address.hostAddress
            val base36Part = setupUri.removePrefix("X-HM://").take(9)
            val decoded = java.lang.Long.parseLong(base36Part, 36)
            val decodedCat = decoded ushr 31
            val decodedFlags = (decoded ushr 27) and 0xFL
            val decodedPin = decoded and 0x7FFFFFFL
            BridgeState.recordEvent(
                "QR: $setupUri (cat=$decodedCat, flags=$decodedFlags[IP], pin=$decodedPin) | SetupID=${store.setupId} | id=${store.mac} | sh=$sh"
            )
            BridgeState.recordEvent("Starting NSD (mdnsd) & HAP on 0.0.0.0:$HAP_PORT (LAN ${address.hostAddress}, c#=$cNum)…")

            // Single native Android NsdManager (mdnsd) advertiser — JmDNS completely disabled.
            val createdAdvertiser = NsdHomekitAdvertiser(applicationContext) { updatedC, _, _ ->
                activeConfigIndex = updatedC
                BridgeState.update { it.copy(configIndex = updatedC) }
            }

            val createdHandle = StandaloneTvServerFactory.createAndStart(
                HAP_PORT,
                store,
                accessory,
                StandaloneTvServerFactory.CATEGORY_TELEVISION,
                cNum,
                createdAdvertiser
            )

            nsdAdvertiser = createdAdvertiser
            serverHandle = createdHandle

            BridgeState.update {
                it.copy(
                    status = ServiceStatus.RUNNING,
                    hostAddress = address.hostAddress ?: "—",
                    port = HAP_PORT,
                    configIndex = cNum,
                    pairingCode = store.pin,
                    setupUri = setupUri,
                    macAddress = store.mac,
                    pairedCount = store.pairedCount(),
                    errorMessage = null
                )
            }
            BridgeState.recordEvent("HAP TV ready at ${address.hostAddress}:$HAP_PORT (c#=$cNum) — OK")
            updateNotificationSafe(ServiceStatus.RUNNING)

            client.initializeAsync()
            accessory.syncFromDevice()
        } catch (t: Throwable) {
            Log.e(tag, "Failed to start HAP Television server", t)
            stopHapServer()
            BridgeState.recordCrash("HAP startup failed", t, persist = true)
            updateNotificationSafe(ServiceStatus.ERROR)
        }
    }

    private fun stopHapServer() {
        try {
            serverHandle?.stop()
        } catch (t: Throwable) {
            Log.w(tag, "Error stopping HAP server", t)
        }
        serverHandle = null

        try {
            nsdAdvertiser?.stop()
        } catch (t: Throwable) {
            Log.w(tag, "Error stopping NSD advertiser", t)
        }
        nsdAdvertiser = null
        activeAddress = null
    }

    @Suppress("DEPRECATION")
    private fun acquireLocksIfNeeded() {
        try {
            val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            if (wifiManager != null) {
                if (multicastLock == null) {
                    multicastLock = wifiManager.createMulticastLock("HomeKitTvBridge:mDNS").apply {
                        setReferenceCounted(false)
                    }
                }
                if (multicastLock?.isHeld != true) {
                    multicastLock?.acquire()
                }

                if (wifiLock == null) {
                    val wifiMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    } else {
                        WifiManager.WIFI_MODE_FULL_HIGH_PERF
                    }
                    wifiLock = wifiManager.createWifiLock(
                        wifiMode,
                        "HomeKitTvBridge:WifiLock"
                    ).apply {
                        setReferenceCounted(false)
                    }
                }
                if (wifiLock?.isHeld != true) {
                    wifiLock?.acquire()
                }
            }
        } catch (t: Throwable) {
            Log.w(tag, "Unable to acquire Wi-Fi / Multicast locks", t)
        }

        try {
            val powerManager = applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (powerManager != null) {
                if (wakeLock == null) {
                    wakeLock = powerManager.newWakeLock(
                        PowerManager.PARTIAL_WAKE_LOCK,
                        "HomeKitTvBridge:HAP"
                    ).apply {
                        setReferenceCounted(false)
                    }
                }
                if (wakeLock?.isHeld != true) {
                    wakeLock?.acquire()
                }
            }
        } catch (t: Throwable) {
            Log.w(tag, "Unable to acquire WakeLock", t)
        }
    }

    private fun releaseLocks() {
        try {
            if (multicastLock?.isHeld == true) multicastLock?.release()
        } catch (_: Throwable) {
        }
        multicastLock = null

        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (_: Throwable) {
        }
        wifiLock = null

        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Throwable) {
        }
        wakeLock = null
    }

    private fun registerNetworkCallbackIfNeeded() {
        if (networkCallbackRegistered) return
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            connectivityManager = cm
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
                .build()
            cm.registerNetworkCallback(request, networkCallback)
            networkCallbackRegistered = true
        } catch (t: Throwable) {
            Log.w(tag, "Failed to register NetworkCallback", t)
        }
    }

    private fun unregisterNetworkCallback() {
        if (!networkCallbackRegistered) return
        try {
            connectivityManager?.unregisterNetworkCallback(networkCallback)
        } catch (_: Throwable) {
        }
        networkCallbackRegistered = false
    }

    private fun findLocalIpv4Address(preferredNetwork: Network? = null): InetAddress? {
        return try {
            val cm = connectivityManager ?: (getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager)
            if (cm != null) {
                val targetNetwork = preferredNetwork ?: cm.activeNetwork
                if (targetNetwork != null) {
                    val lp = cm.getLinkProperties(targetNetwork)
                    val ifaceName = lp?.interfaceName.orEmpty()
                    if (ifaceName.startsWith("eth") || ifaceName.startsWith("wlan")) {
                        val ipv4 = lp?.linkAddresses
                            ?.mapNotNull { it.address as? Inet4Address }
                            ?.firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }
                        if (ipv4 != null) return ipv4
                    }
                }
            }

            val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            val candidates = mutableListOf<Pair<String, Inet4Address>>()

            for (iface in interfaces) {
                if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
                val name = iface.name ?: continue
                if (!name.startsWith("wlan") && !name.startsWith("eth")) continue
                for (addr in iface.inetAddresses.toList()) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        candidates.add(name to addr)
                    }
                }
            }

            candidates.firstOrNull { it.first.startsWith("eth") }?.second
                ?: candidates.firstOrNull { it.first.startsWith("wlan") }?.second
                ?: interfaces.asSequence()
                    .filter { it.isUp && !it.isLoopback && !it.isVirtual }
                    .flatMap { it.inetAddresses.toList().asSequence() }
                    .filterIsInstance<Inet4Address>()
                    .firstOrNull { !it.isLoopbackAddress && it.isSiteLocalAddress }
        } catch (t: Throwable) {
            Log.w(tag, "Failed to resolve local IPv4 address", t)
            null
        }
    }

    private fun startInForegroundSafe(status: ServiceStatus) {
        try {
            createNotificationChannel()
            startInForeground(status)
        } catch (t: Throwable) {
            BridgeState.recordCrash("startForeground failed", t)
        }
    }

    private fun startInForeground(status: ServiceStatus) {
        val notification = buildNotification(status, currentPin, currentPairedCount)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotificationSafe(status: ServiceStatus) {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            nm.notify(NOTIFICATION_ID, buildNotification(status, currentPin, currentPairedCount))
        } catch (t: Throwable) {
            Log.w(tag, "Failed updating notification", t)
        }
    }

    private fun buildNotification(
        status: ServiceStatus,
        pin: String,
        pairedCount: Int
    ): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val content = when (status) {
            ServiceStatus.RUNNING -> if (pairedCount > 0) {
                "Running • Paired ($pairedCount) • c#=$activeConfigIndex"
            } else {
                "Pairing Code: $pin"
            }

            ServiceStatus.STARTING -> "Starting HomeKit Television service…"
            ServiceStatus.ERROR -> "Error — open app for details"
            ServiceStatus.STOPPED -> "Stopped"
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(content)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(pendingIntent)
            .build()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_channel_desc)
            setShowBadge(false)
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        nm?.createNotificationChannel(channel)
    }

    companion object {
        private const val CHANNEL_ID = "homekit_tv_service"
        private const val NOTIFICATION_ID = 1001
        private const val HAP_PORT = 9123
        private const val MDNS_HOST_NAME = "AndroidTV-HomeKit"
        private const val PREFS_SETTINGS = "homekit_tv_settings"
        private const val KEY_CONFIG_INDEX = "hap_config_index"
        private const val KEY_ACCESSORY_SIG = "hap_accessory_signature"
        private const val INITIAL_CONFIG_FLOOR = 8

        const val ACTION_START = "com.homekit.tvbridge.action.START"
        const val ACTION_STOP = "com.homekit.tvbridge.action.STOP"
        const val ACTION_RESTART = "com.homekit.tvbridge.action.RESTART"
        const val ACTION_RESET_PAIRINGS = "com.homekit.tvbridge.action.RESET_PAIRINGS"
        const val ACTION_TEST_API = "com.homekit.tvbridge.action.TEST_API"
        const val ACTION_REFRESH_UI = "com.homekit.tvbridge.action.REFRESH_UI"

        fun start(context: Context) {
            dispatch(context, ACTION_START)
        }

        fun restart(context: Context) {
            dispatch(context, ACTION_RESTART)
        }

        fun resetPairings(context: Context) {
            dispatch(context, ACTION_RESET_PAIRINGS)
        }

        fun testApi(context: Context) {
            dispatch(context, ACTION_TEST_API)
        }

        fun refreshUi(context: Context) {
            dispatch(context, ACTION_REFRESH_UI)
        }

        private fun dispatch(context: Context, action: String) {
            try {
                val intent = Intent(context, HomekitTvService::class.java).apply {
                    this.action = action
                }
                ContextCompat.startForegroundService(context, intent)
            } catch (t: Throwable) {
                BridgeState.recordCrash("Failed dispatching $action", t)
            }
        }
    }
}
