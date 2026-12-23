package com.homekit.tvbridge.hap

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import com.homekit.tvbridge.state.BridgeState
import io.github.hapjava.server.impl.crypto.HAPSetupCodeUtils
import io.github.hapjava.server.impl.jmdns.JmdnsHomekitAdvertiser
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.jmdns.JmDNS

/**
 * Native Android OS `NsdManager` (`mdnsd`) advertiser for `_hap._tcp` (no trailing dot),
 * using the exact same OS multicast responder path as `_googlecast._tcp.` and
 * `_androidtvremote2._tcp.`. Replaces JmDNS completely so there is only ONE advertiser
 * and zero JmDNS socket conflict.
 */
class NsdHomekitAdvertiser(
    context: Context,
    private val onStateChanged: (cNum: Int, discoverable: Boolean, registered: Boolean) -> Unit = { _, _, _ -> }
) : JmdnsHomekitAdvertiser(null as JmDNS?) {

    private val tag = "NsdHomekitAdvertiser"
    private val nsdManager: NsdManager =
        context.applicationContext.getSystemService(Context.NSD_SERVICE) as NsdManager

    private val lock = Any()
    private var activeListener: NsdManager.RegistrationListener? = null
    private var isAdvertising = false
    private var discoverable = true
    private var label = "Smart TV"
    private var mac = ""
    private var setupId = ""
    private var port = 0
    private var category = 31
    private var configurationIndex = 1

    @Synchronized
    override fun advertise(
        name: String,
        category: Int,
        mac: String,
        port: Int,
        configurationIndex: Int,
        setupId: String
    ) {
        val nextMac = mac.uppercase(Locale.US)
        val nextSetupId = setupId.uppercase(Locale.US)
        val nextC = configurationIndex.coerceIn(1, 65535)

        val alreadySame = synchronized(lock) {
            isAdvertising &&
                activeListener != null &&
                this.label == name &&
                this.category == category &&
                this.mac == nextMac &&
                this.port == port &&
                this.configurationIndex == nextC &&
                this.setupId == nextSetupId
        }
        if (alreadySame) {
            Log.d(tag, "NSD service already registered with identical records — skipping re-register")
            return
        }

        synchronized(lock) {
            this.label = name
            this.category = category
            this.mac = nextMac
            this.port = port
            this.configurationIndex = nextC
            this.setupId = nextSetupId
            this.isAdvertising = true
        }
        registerLocked()
    }

    @Synchronized
    override fun stop() {
        val listenerToUnregister: NsdManager.RegistrationListener?
        synchronized(lock) {
            isAdvertising = false
            listenerToUnregister = activeListener
            activeListener = null
        }
        unregisterSafe(listenerToUnregister)
        onStateChanged(configurationIndex, discoverable, false)
    }

    @Synchronized
    override fun setDiscoverable(discoverable: Boolean) {
        val shouldReRegister = synchronized(lock) {
            if (this.discoverable == discoverable) {
                false
            } else {
                this.discoverable = discoverable
                isAdvertising
            }
        }
        if (shouldReRegister) {
            Log.i(tag, "NSD discoverable changed to $discoverable (sf=${if (discoverable) 1 else 0}) — re-registering")
            registerLocked()
        }
    }

    @Synchronized
    override fun setMac(mac: String) {
        val upper = mac.uppercase(Locale.US)
        val shouldReRegister = synchronized(lock) {
            if (this.mac == upper) {
                false
            } else {
                this.mac = upper
                isAdvertising
            }
        }
        if (shouldReRegister) {
            Log.i(tag, "NSD id changed to $upper — re-registering")
            registerLocked()
        }
    }

    @Synchronized
    override fun setConfigurationIndex(revision: Int) {
        val next = revision.coerceIn(1, 65535)
        val shouldReRegister = synchronized(lock) {
            if (this.configurationIndex == next) {
                false
            } else {
                this.configurationIndex = next
                isAdvertising
            }
        }
        if (shouldReRegister) {
            Log.i(tag, "NSD c# changed to $next — re-registering")
            registerLocked()
        }
    }

    private fun unregisterSafe(listener: NsdManager.RegistrationListener?) {
        if (listener == null) return
        try {
            nsdManager.unregisterService(listener)
        } catch (t: Throwable) {
            Log.w(tag, "NSD unregisterService ignored: ${t.message}")
        }
    }

    private fun registerLocked() {
        val old = synchronized(lock) {
            val prev = activeListener
            activeListener = null
            prev
        }
        if (old != null) {
            unregisterSafe(old)
            try {
                Thread.sleep(200L)
            } catch (_: InterruptedException) {
            }
        }

        val currentLabel: String
        val currentMac: String
        val currentSetupId: String
        val currentPort: Int
        val currentCategory: Int
        val currentC: Int
        val currentDiscoverable: Boolean

        synchronized(lock) {
            currentLabel = label
            currentMac = mac
            currentSetupId = setupId
            currentPort = port
            currentCategory = category
            currentC = configurationIndex
            currentDiscoverable = discoverable
        }

        val setupHash = HAPSetupCodeUtils.generateSHA512Hash(currentSetupId + currentMac)
        val sf = if (currentDiscoverable) "1" else "0"

        val serviceInfo = NsdServiceInfo().apply {
            serviceName = currentLabel
            serviceType = SERVICE_TYPE // "_hap._tcp" (no trailing dot)
            port = currentPort
            setAttribute("md", currentLabel)
            setAttribute("pv", "1.1")
            setAttribute("id", currentMac)
            setAttribute("c#", currentC.toString())
            setAttribute("s#", "1")
            setAttribute("ff", "0")
            setAttribute("ci", currentCategory.toString())
            setAttribute("sf", sf)
            setAttribute("sh", setupHash)
        }

        val doneLatch = CountDownLatch(1)
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                val msg = "NSD onServiceRegistered: ${info.serviceName} ($SERVICE_TYPE:$currentPort) • " +
                    "id=$currentMac • c#=$currentC • sf=$sf • sh=$setupHash — OK"
                Log.i(tag, msg)
                BridgeState.recordEvent(msg)
                onStateChanged(currentC, currentDiscoverable, true)
                doneLatch.countDown()
            }

            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                val msg = "NSD onRegistrationFailed (errorCode=$errorCode, type=$SERVICE_TYPE)"
                Log.e(tag, msg)
                BridgeState.recordEvent(msg)
                synchronized(lock) {
                    if (activeListener === this) activeListener = null
                }
                onStateChanged(currentC, currentDiscoverable, false)
                doneLatch.countDown()
            }

            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {
                Log.i(tag, "NSD onServiceUnregistered: ${serviceInfo.serviceName}")
            }

            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                Log.w(tag, "NSD onUnregistrationFailed (errorCode=$errorCode)")
            }
        }

        synchronized(lock) {
            activeListener = listener
        }

        try {
            nsdManager.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener)
            doneLatch.await(3, TimeUnit.SECONDS)
        } catch (t: Throwable) {
            synchronized(lock) {
                if (activeListener === listener) activeListener = null
            }
            val msg = "NSD registerService exception: ${t.javaClass.simpleName}: ${t.message}"
            Log.e(tag, msg, t)
            BridgeState.recordEvent(msg)
            onStateChanged(currentC, currentDiscoverable, false)
        }
    }

    companion object {
        // Android NsdManager expects "_hap._tcp" without a trailing dot.
        private const val SERVICE_TYPE = "_hap._tcp"
    }
}
