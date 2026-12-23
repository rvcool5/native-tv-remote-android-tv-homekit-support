package com.homekit.tvbridge.auth

import android.content.Context
import android.util.Base64
import android.util.Log
import io.github.hapjava.server.HomekitAuthInfo
import io.github.hapjava.server.impl.HomekitServer
import org.json.JSONObject
import java.math.BigInteger
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Persistent HomeKit authentication store backed by SharedPreferences.
 * Stores the 8-digit pairing PIN, setup ID, accessory MAC, SRP salt, Ed25519 private key,
 * and paired iOS/macOS controller public keys across reboots.
 */
class HapAuthStore(
    context: Context,
    private val onPairingsChanged: (Int) -> Unit = {}
) : HomekitAuthInfo {

    private val tag = "HapAuthStore"
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val users = ConcurrentHashMap<String, PairedUser>()

    private val pin: String
    private val setupId: String
    private val mac: String
    private val salt: BigInteger
    private val privateKey: ByteArray

    data class PairedUser(val publicKey: ByteArray, val isAdmin: Boolean)

    init {
        val storedPin = prefs.getString(KEY_PIN, null)
        pin = if (storedPin != null && PIN_REGEX.matches(storedPin)) {
            storedPin
        } else {
            generateValidPin().also { prefs.edit().putString(KEY_PIN, it).commit() }
        }

        val storedSetupId = prefs.getString(KEY_SETUP_ID, null)?.uppercase(Locale.US)
        setupId = if (storedSetupId != null && SETUP_ID_REGEX.matches(storedSetupId)) {
            storedSetupId
        } else {
            generateSetupId().also { prefs.edit().putString(KEY_SETUP_ID, it).commit() }
        }

        // HAP requires strictly 2-digit uppercase hex pairs (XX:XX:XX:XX:XX:XX).
        // Regenerate any malformed ID previously produced by HomekitServer.generateMac()
        // (e.g. "36:e:35:18:a0:ce" with single-digit or lowercase hex).
        val storedMac = prefs.getString(KEY_MAC, null)
        mac = if (storedMac != null && MAC_REGEX.matches(storedMac)) {
            storedMac
        } else {
            val freshMac = generateValidMac()
            Log.i(tag, "Regenerated valid uppercase Accessory ID: $freshMac (was: $storedMac)")
            prefs.edit().putString(KEY_MAC, freshMac).commit()
            freshMac
        }

        val storedSalt = prefs.getString(KEY_SALT, null)
        salt = if (storedSalt != null) {
            BigInteger(storedSalt)
        } else {
            HomekitServer.generateSalt().also {
                prefs.edit().putString(KEY_SALT, it.toString()).commit()
            }
        }

        val storedKey = prefs.getString(KEY_PRIVATE_KEY, null)
        privateKey = if (storedKey != null) {
            Base64.decode(storedKey, Base64.NO_WRAP)
        } else {
            HomekitServer.generateKey().also {
                prefs.edit()
                    .putString(KEY_PRIVATE_KEY, Base64.encodeToString(it, Base64.NO_WRAP))
                    .commit()
            }
        }

        loadUsers()
    }

    override fun getPin(): String = pin

    override fun getSetupId(): String = setupId

    override fun getMac(): String = mac

    override fun getSalt(): BigInteger = salt

    override fun getPrivateKey(): ByteArray = privateKey

    override fun createUser(username: String, publicKey: ByteArray, isAdmin: Boolean) {
        users[username] = PairedUser(publicKey.copyOf(), isAdmin)
        persistUsers()
        Log.i(tag, "Paired controller added: $username (admin=$isAdmin, total=${users.size})")
        onPairingsChanged(users.size)
    }

    override fun createUser(username: String, publicKey: ByteArray) {
        createUser(username, publicKey, true)
    }

    override fun removeUser(username: String) {
        if (users.remove(username) != null) {
            persistUsers()
            Log.i(tag, "Paired controller removed: $username (total=${users.size})")
            onPairingsChanged(users.size)
        }
    }

    override fun listUsers(): Collection<String> = users.keys.toList()

    override fun getUserPublicKey(username: String): ByteArray? =
        users[username]?.publicKey?.copyOf()

    override fun userIsAdmin(username: String): Boolean = users[username]?.isAdmin ?: false

    override fun hasUser(): Boolean = users.isNotEmpty()

    fun pairedCount(): Int = users.size

    fun buildSetupUri(category: Int): String = buildHomeKitSetupUri(pin, setupId, category)

    fun resetPairings() {
        users.clear()
        persistUsers()
        Log.i(tag, "Cleared all paired HomeKit controllers")
        onPairingsChanged(0)
    }

    private fun loadUsers() {
        val raw = prefs.getString(KEY_USERS, null) ?: return
        try {
            val json = JSONObject(raw)
            val keys = json.keys()
            while (keys.hasNext()) {
                val username = keys.next()
                val obj = json.optJSONObject(username) ?: continue
                val keyB64 = obj.optString("key", "")
                if (keyB64.isBlank()) continue
                val publicKey = Base64.decode(keyB64, Base64.NO_WRAP)
                val isAdmin = obj.optBoolean("admin", true)
                users[username] = PairedUser(publicKey, isAdmin)
            }
            Log.i(tag, "Loaded ${users.size} paired controller(s)")
        } catch (e: Exception) {
            Log.w(tag, "Failed to parse stored HomeKit users", e)
        }
    }

    private fun persistUsers() {
        val json = JSONObject()
        for ((username, user) in users) {
            json.put(
                username,
                JSONObject()
                    .put("key", Base64.encodeToString(user.publicKey, Base64.NO_WRAP))
                    .put("admin", user.isAdmin)
            )
        }
        prefs.edit().putString(KEY_USERS, json.toString()).commit()
    }

    private fun generateValidPin(): String {
        val random = SecureRandom()
        while (true) {
            val digits = IntArray(8) { random.nextInt(10) }
            val raw = digits.joinToString("")
            if (raw !in FORBIDDEN_PINS) {
                return "${raw.substring(0, 3)}-${raw.substring(3, 5)}-${raw.substring(5, 8)}"
            }
        }
    }

    private fun generateSetupId(): String {
        val random = SecureRandom()
        return buildString(4) {
            repeat(4) { append(SETUP_ID_CHARS[random.nextInt(SETUP_ID_CHARS.length)]) }
        }
    }

    private fun generateValidMac(): String {
        val random = SecureRandom()
        val bytes = ByteArray(6)
        random.nextBytes(bytes)
        // Locally administered unicast MAC (bit 1 = 1, bit 0 = 0) formatted as XX:XX:XX:XX:XX:XX.
        bytes[0] = ((bytes[0].toInt() and 0xFE) or 0x02).toByte()
        return bytes.joinToString(":") { b -> String.format(Locale.US, "%02X", b.toInt() and 0xFF) }
    }

    companion object {
        private const val PREFS_NAME = "homekit_tv_auth"
        private const val KEY_PIN = "pin"
        private const val KEY_SETUP_ID = "setup_id"
        private const val KEY_MAC = "mac"
        private const val KEY_SALT = "salt"
        private const val KEY_PRIVATE_KEY = "private_key"
        private const val KEY_USERS = "users"
        private const val SETUP_ID_CHARS = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ"
        private val PIN_REGEX = Regex("^\\d{3}-\\d{2}-\\d{3}$")
        private val SETUP_ID_REGEX = Regex("^[0-9A-Z]{4}$")
        private val MAC_REGEX = Regex("^([0-9A-F]{2}:){5}[0-9A-F]{2}$")

        /**
         * Generates a spec-compliant HomeKit X-HM:// setup URI using BigInteger (zero 32-bit
         * overflow risk): (cat << 31) | (flags=2 << 27) | pin, Base36 uppercase padded to 9 chars
         * plus the 4-char uppercase setupId.
         */
        fun buildHomeKitSetupUri(setupCode: String, setupId: String, category: Int = 31): String {
            val pinVal = BigInteger.valueOf(setupCode.replace("-", "").trim().toLong())
            val flagsVal = BigInteger.valueOf(2L).shiftLeft(27) // 2 = IP / Wi-Fi accessory
            val catVal = BigInteger.valueOf(category.toLong()).shiftLeft(31) // 31 = Television
            val payload = catVal.or(flagsVal).or(pinVal)
            val base36 = payload.toString(36).uppercase(Locale.US).padStart(9, '0')
            // Self-check that the IP/Wi-Fi flag bit (bit 28) is definitely set in the encoded URI.
            val checkFlags = payload.shiftRight(27).and(BigInteger.valueOf(0xFL)).toLong()
            check(checkFlags == 2L) { "Invalid HomeKit X-HM transport flags=$checkFlags (expected 2)" }
            return "X-HM://$base36${setupId.uppercase(Locale.US)}"
        }

        fun buildSetupUri(pin: String, setupId: String, category: Int): String =
            buildHomeKitSetupUri(pin, setupId, category)

        private val FORBIDDEN_PINS = setOf(
            "00000000", "11111111", "22222222", "33333333", "44444444",
            "55555555", "66666666", "77777777", "88888888", "99999999",
            "12345678", "87654321"
        )
    }
}
