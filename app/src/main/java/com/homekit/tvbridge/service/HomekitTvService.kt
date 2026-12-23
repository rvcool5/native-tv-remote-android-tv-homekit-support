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
import com.homekit.tvbridge.control.TvControlBackend
import com.homekit.tvbridge.hap.CryptoBootstrap
import com.homekit.tvbridge.hap.SonyTelevisionAccessory
import com.homekit.tvbridge.state.BridgeState
import com.homekit.tvbridge.state.ServiceStatus
import com.homekit.tvbridge.ui.MainActivity
import io.github.hapjava.server.impl.StandaloneTvServerFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import javax.jmdns.JmDNS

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

    private var multicastLock: WifiManager.MulticastLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallbackRegistered = false

    @Volatile
    private var networkLostSinceStart = false

    @Volatile
    private var heartbeatJob: Job? = null

    @Volatile
    private var jmDns: JmDNS? = null

    @Volatile
    private var serverHandle: StandaloneTvServerFactory.Handle? = null

    @Volatile
    private var activeAddress: String? = null

    @Volatile
    private var currentPin: String = "--- -- ---"

    @Volatile
    private var currentPairedCount: Int = 0

    @Volatile
    private var lastLinkReannounceMs: Long = 0L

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
            networkLostSinceStart = true
            activeAddress = null
            Log.i(tag, "Network lost")
            BridgeState.recordEvent("Network lost — will re-announce JmDNS on reconnect")
        }
    }

    private fun handleNetworkEvent(reason: String, network: Network) {
        serviceScope.launch {
            try {
                acquireLocksIfNeeded()
                val nextAddress = findLocalIpv4Address(network)?.hostAddress
                    ?: findLocalIpv4Address()?.hostAddress
                    ?: return@launch
                val handle = serverHandle
                val needsRestart = networkLostSinceStart || nextAddress != activeAddress || handle == null || jmDns == null
                if (needsRestart) {
                    networkLostSinceStart = false
                    lastLinkReannounceMs = System.currentTimeMillis()
                    Log.i(tag, "Network $reason on $nextAddress; restarting JmDNS & HAP server")
                    BridgeState.recordEvent("Wi-Fi/LAN reconnected ($nextAddress) — refreshing Bonjour")
                    startHapServerOnIo()
                } else {
                    val now = System.currentTimeMillis()
                    if (now - lastLinkReannounceMs < 1_500L) return@launch
                    lastLinkReannounceMs = now
                    val activeHandle = handle ?: run {
                        startHapServerOnIo()
                        return@launch
                    }
                    Log.i(tag, "Network $reason on $nextAddress; purging stale HAP sessions & forcing mDNS TXT/c# refresh")
                    activeHandle.resetConnections()
                    val ok = activeHandle.reannounceMdns(true)
                    if (ok) {
                        BridgeState.recordEvent("Network refreshed ($nextAddress) — mDNS TXT & c# updated")
                    } else {
                        startHapServerOnIo()
                    }
                }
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
        // Call startForeground() immediately as the first action on Android 8.0+.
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
                        startHapServerOnIo()
                    }
                }

                ACTION_RESET_PAIRINGS -> {
                    BridgeState.clearSavedCrash()
                    serviceScope.launch {
                        try {
                            ensureComponentsOnIo().first.resetPairings()
                            currentPairedCount = 0
                            BridgeState.recordEvent("Pairings cleared — re-advertising as unpaired")
                            startHapServerOnIo()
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
                        if (serverHandle == null) {
                            startHapServerOnIo()
                        }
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
            stopHeartbeat()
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
        val newTv = SonyTelevisionAccessory(
            context = applicationContext,
            backend = newBackend,
            initialName = getString(R.string.tv_display_name)
        )

        authStore = newAuth
        controlBackend = newBackend
        tvAccessory = newTv
        currentPin = newAuth.pin
        currentPairedCount = newAuth.pairedCount()

        BridgeState.update {
            it.copy(
                pairingCode = newAuth.pin,
                macAddress = newAuth.mac,
                pairedCount = currentPairedCount
            )
        }

        return Triple(newAuth, newBackend, newTv)
    }

    private suspend fun startHapServerOnIo() = lifecycleMutex.withLock {
        stopHapServer()
        BridgeState.update {
            it.copy(
                status = ServiceStatus.STARTING,
                errorMessage = null
            )
        }
        updateNotificationSafe(ServiceStatus.STARTING)

        try {
            val (store, client, accessory) = ensureComponentsOnIo()

            BridgeState.update {
                it.copy(
                    status = ServiceStatus.STARTING,
                    pairingCode = store.pin,
                    macAddress = store.mac,
                    pairedCount = store.pairedCount(),
                    errorMessage = null
                )
            }
            updateNotificationSafe(ServiceStatus.STARTING)

            val address = findLocalIpv4Address()
                ?: throw IllegalStateException("No LAN IPv4 address found (check Wi-Fi/Ethernet)")

            activeAddress = address.hostAddress
            BridgeState.recordEvent("Binding JmDNS & HAP server on ${address.hostAddress}:$HAP_PORT…")

            val createdJmDns = JmDNS.create(address, MDNS_HOST_NAME)
            val createdHandle = StandaloneTvServerFactory.createAndStart(
                createdJmDns,
                HAP_PORT,
                store,
                accessory,
                StandaloneTvServerFactory.CATEGORY_TELEVISION
            )

            jmDns = createdJmDns
            serverHandle = createdHandle

            BridgeState.update {
                it.copy(
                    status = ServiceStatus.RUNNING,
                    hostAddress = address.hostAddress ?: "—",
                    port = HAP_PORT,
                    pairingCode = store.pin,
                    macAddress = store.mac,
                    pairedCount = store.pairedCount(),
                    errorMessage = null
                )
            }
            BridgeState.recordEvent("HAP Television ready at ${address.hostAddress}:$HAP_PORT")
            updateNotificationSafe(ServiceStatus.RUNNING)

            // Auto-detect TV mode (universal flavor), load Sony IRCC codes, and sync state off main thread.
            client.initializeAsync()
            accessory.syncFromDevice()

            startMdnsHeartbeat()
        } catch (t: Throwable) {
            Log.e(tag, "Failed to start HAP Television server", t)
            stopHapServer()
            BridgeState.recordCrash("HAP startup failed", t, persist = true)
            updateNotificationSafe(ServiceStatus.ERROR)
        }
    }

    private fun startMdnsHeartbeat() {
        heartbeatJob?.cancel()
        heartbeatJob = serviceScope.launch {
            while (isActive) {
                delay(MDNS_HEARTBEAT_INTERVAL_MS)
                try {
                    acquireLocksIfNeeded()
                    val currentIp = findLocalIpv4Address()?.hostAddress
                    val handle = serverHandle
                    val dns = jmDns

                    if (currentIp == null || networkLostSinceStart || currentIp != activeAddress || handle == null || dns == null) {
                        if (currentIp != null) {
                            networkLostSinceStart = false
                            Log.i(tag, "mDNS heartbeat detected IP/state change ($currentIp); recreating JmDNS & HAP server")
                            BridgeState.recordEvent("Heartbeat recovering JmDNS on $currentIp")
                            serviceScope.launch { startHapServerOnIo() }
                            return@launch
                        } else {
                            Log.w(tag, "mDNS heartbeat: no active LAN IPv4 address")
                        }
                        continue
                    }

                    val ok = handle.reannounceMdns(false)
                    if (ok) {
                        Log.d(tag, "mDNS heartbeat refreshed TXT & re-announced _hap._tcp.local on $currentIp")
                    } else {
                        Log.w(tag, "mDNS heartbeat send failed; recreating JmDNS & HAP server")
                        BridgeState.recordEvent("mDNS heartbeat failed — recreating JmDNS on $currentIp")
                        serviceScope.launch { startHapServerOnIo() }
                        return@launch
                    }
                } catch (t: Throwable) {
                    Log.w(tag, "mDNS heartbeat error", t)
                }
            }
        }
    }

    private fun stopHeartbeat() {
        heartbeatJob?.cancel()
        heartbeatJob = null
    }

    private fun stopHapServer() {
        stopHeartbeat()
        try {
            serverHandle?.stop()
        } catch (t: Throwable) {
            Log.w(tag, "Error stopping HAP server", t)
        }
        serverHandle = null

        try {
            jmDns?.unregisterAllServices()
            jmDns?.close()
        } catch (t: Throwable) {
            Log.w(tag, "Error closing JmDNS", t)
        }
        jmDns = null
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

            // Strictly prefer active IPv4 wlan0/eth0 addresses; ignore IPv6 link-local.
            candidates.firstOrNull { it.first.startsWith("eth") }?.second
                ?: candidates.firstOrNull { it.first.startsWith("wlan") }?.second
                ?: run {
                    // Fallback to any non-virtual site-local IPv4 if unusual interface name.
                    interfaces.asSequence()
                        .filter { it.isUp && !it.isLoopback && !it.isVirtual }
                        .flatMap { it.inetAddresses.toList().asSequence() }
                        .filterIsInstance<Inet4Address>()
                        .firstOrNull { !it.isLoopbackAddress && it.isSiteLocalAddress }
                }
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
                "Running • Paired ($pairedCount)"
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
        private const val MDNS_HOST_NAME = "sony-homekit-tv"
        private const val MDNS_HEARTBEAT_INTERVAL_MS = 10_000L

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
