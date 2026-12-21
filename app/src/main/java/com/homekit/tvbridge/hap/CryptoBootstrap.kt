package com.homekit.tvbridge.hap

import android.util.Log
import java.security.Provider
import java.security.Security

/**
 * Ensures the bundled BouncyCastle provider and HAP-Java crypto classes are usable
 * on Android 8.0+ without conflicting with the platform SSL/TLS providers.
 */
object CryptoBootstrap {
    private const val TAG = "CryptoBootstrap"

    @Volatile
    private var initialized = false

    private val requiredClasses = listOf(
        "org.bouncycastle.crypto.digests.SHA512Digest",
        "org.bouncycastle.crypto.engines.ChaChaEngine",
        "org.bouncycastle.crypto.generators.Poly1305KeyGenerator",
        "org.bouncycastle.crypto.tls.TlsFatalAlert",
        "net.i2p.crypto.eddsa.spec.EdDSANamedCurveTable",
        "djb.Curve25519",
        "com.nimbusds.srp6.SRP6Routines"
    )

    data class InitResult(
        val providerSummary: String,
        val missingClasses: List<String>
    )

    fun ensureInitialized(): InitResult {
        val missing = requiredClasses.filterNot { className ->
            try {
                Class.forName(className, false, CryptoBootstrap::class.java.classLoader)
                true
            } catch (t: Throwable) {
                Log.e(TAG, "Missing crypto class: $className", t)
                false
            }
        }

        val providerSummary = if (!initialized) {
            synchronized(this) {
                val summary = if (!initialized) registerBouncyCastleSafely() else describeBcProvider()
                initialized = true
                summary
            }
        } else {
            describeBcProvider()
        }

        Log.i(TAG, "Crypto init complete: $providerSummary, missing=${missing.size}")
        return InitResult(providerSummary = providerSummary, missingClasses = missing)
    }

    private fun registerBouncyCastleSafely(): String {
        return try {
            val bcClass = Class.forName("org.bouncycastle.jce.provider.BouncyCastleProvider")
            val existing = Security.getProvider("BC")
            if (existing != null && existing.javaClass.name == bcClass.name) {
                "BC=${existing.javaClass.simpleName} ${existing.version}"
            } else {
                val newProvider = bcClass.getDeclaredConstructor().newInstance() as Provider
                if (existing != null) {
                    Security.removeProvider("BC")
                }
                Security.insertProviderAt(newProvider, 1)
                "BC registered at #1 (${newProvider.version})"
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to register bundled BouncyCastleProvider", t)
            "BC fallback (${t.javaClass.simpleName}: ${t.message})"
        }
    }

    private fun describeBcProvider(): String {
        val provider = Security.getProvider("BC")
        return if (provider != null) {
            "BC=${provider.javaClass.name} ${provider.version}"
        } else {
            "BC=none"
        }
    }
}
