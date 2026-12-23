package com.homekit.tvbridge.bravia

import android.util.Log
import com.homekit.tvbridge.state.BridgeState
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Translates HomeKit TV actions into local Sony Bravia IP Control HTTP POST requests.
 *
 * Uses a persistent OkHttpClient connection pool with a 3-second timeout for zero-latency
 * remote key execution (D-pad, Home, Back, Volume, Play/Pause).
 *
 * Reads the active X-Auth-PSK dynamically from [pskProvider] so UI updates take effect immediately.
 */
class BraviaClient(
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val pskProvider: () -> String = { DEFAULT_PSK }
) {
    constructor(baseUrl: String, psk: String) : this(baseUrl, { psk })

    private val tag = "BraviaClient"
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "BraviaHttpWorker").apply { isDaemon = true }
    }
    private val rpcId = AtomicInteger(1)

    private val connectionPool = ConnectionPool(5, 5, TimeUnit.MINUTES)

    private val client = OkHttpClient.Builder()
        .connectionPool(connectionPool)
        .connectTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .writeTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .callTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    // Exact IRCC codes fetched dynamically from /sony/system getRemoteControllerInfo.
    private val serverIrccCodes = ConcurrentHashMap<String, String>()

    // Fallback Sony Bravia Android TV IRCC Base64 codes used only if absent from serverIrccCodes.
    private val fallbackIrccCodes = mapOf(
        "Up" to "AAAAAQAAAAEAAAB0Aw==",
        "Down" to "AAAAAQAAAAEAAAB1Aw==",
        "Left" to "AAAAAQAAAAEAAAA0Aw==",
        "Right" to "AAAAAQAAAAEAAAAzAw==",
        "Confirm" to "AAAAAQAAAAEAAABlAw==",
        "Return" to "AAAAAgAAAJcAAAAjAw==",
        "Display" to "AAAAAQAAAAEAAAA6Aw==",
        "Home" to "AAAAAQAAAAEAAABgAw==",
        "PlayPause" to "AAAAAgAAAJcAAAAaAw==",
        "Play" to "AAAAAgAAAJcAAAAaAw==",
        "Pause" to "AAAAAgAAAJcAAAAZAw==",
        "PowerOff" to "AAAAAQAAAAEAAAAvAw==",
        "TvPower" to "AAAAAQAAAAEAAAAVAw==",
        "VolumeUp" to "AAAAAQAAAAEAAAASAw==",
        "VolumeDown" to "AAAAAQAAAAEAAAATAw==",
        "Mute" to "AAAAAQAAAAEAAAAUAw=="
    )

    private val jsonMediaType = "application/json; charset=UTF-8".toMediaType()
    private val xmlMediaType = "text/xml; charset=UTF-8".toMediaType()

    private val irccUrl = "$baseUrl/sony/IRCC"
    private val audioUrl = "$baseUrl/sony/audio"
    private val systemUrl = "$baseUrl/sony/system"
    private val avContentUrl = "$baseUrl/sony/avContent"

    fun currentPsk(): String = pskProvider().trim().ifEmpty { DEFAULT_PSK }

    fun refreshIrccCodesAsync() {
        executor.execute {
            val loaded = refreshIrccCodes()
            BridgeState.update { it.copy(irccLoaded = loaded) }
        }
    }

    fun refreshIrccCodes(): Boolean {
        val response = postJsonRpc(
            url = systemUrl,
            method = "getRemoteControllerInfo",
            params = JSONArray()
        ) ?: return false

        return try {
            val result = response.optJSONArray("result") ?: return false
            val commands = if (result.length() >= 2) result.optJSONArray(1) else null
            if (commands == null || commands.length() == 0) return false

            var count = 0
            for (i in 0 until commands.length()) {
                val item = commands.optJSONObject(i) ?: continue
                val name = item.optString("name", "")
                val value = item.optString("value", "")
                if (name.isNotBlank() && value.isNotBlank()) {
                    serverIrccCodes[name] = value
                    count++
                }
            }
            val mediaKeys = listOf("PlayPause", "Pause", "Play").filter { serverIrccCodes.containsKey(it) }
            val msg = "Loaded $count IRCC codes (media keys: ${mediaKeys.ifEmpty { listOf("none") }})"
            Log.i(tag, msg)
            BridgeState.recordEvent(msg)
            count > 0
        } catch (e: Exception) {
            Log.w(tag, "Failed parsing getRemoteControllerInfo", e)
            false
        }
    }

    private fun resolveIrcc(vararg candidateNames: String): Pair<String, String>? {
        for (name in candidateNames) {
            serverIrccCodes[name]?.let { return name to it }
        }
        for (name in candidateNames) {
            fallbackIrccCodes[name]?.let { return "$name (fallback)" to it }
        }
        return null
    }

    fun sendRemoteKey(
        label: String,
        vararg candidateNames: String,
        onFailure: (() -> Unit)? = null
    ) {
        executor.execute {
            val match = resolveIrcc(*candidateNames)
            if (match == null) {
                val msg = "No IRCC code found for $label (${candidateNames.joinToString()})"
                Log.w(tag, msg)
                BridgeState.recordEvent(msg)
                onFailure?.invoke()
                return@execute
            }
            val ok = sendIrcc(label, match.first, match.second)
            if (!ok) {
                onFailure?.invoke()
            }
        }
    }

    fun sendPlayPause(onFailure: (() -> Unit)? = null) {
        executor.execute {
            val match = when {
                serverIrccCodes.containsKey("PlayPause") -> "PlayPause" to serverIrccCodes["PlayPause"]!!
                serverIrccCodes.containsKey("Pause") -> "Pause" to serverIrccCodes["Pause"]!!
                serverIrccCodes.containsKey("Play") -> "Play" to serverIrccCodes["Play"]!!
                else -> "PlayPause (fallback)" to PLAY_PAUSE_FALLBACK_CODE
            }
            val ok = sendIrcc("Play/Pause", match.first, match.second)
            if (!ok) {
                onFailure?.invoke()
            }
        }
    }

    fun probeSonyApiSync(): Boolean {
        val result = postJsonRpc(systemUrl, "getPowerStatus", JSONArray(), logHttpError = false) ?: return false
        return result.optJSONArray("result") != null
    }

    fun goHome() {
        sendRemoteKey("Home", "Home")
    }

    fun setHdmiInput(port: Int) {
        val validPort = port.coerceIn(1, 4)
        val uri = "extInput:hdmi?port=$validPort"
        executor.execute {
            val params = JSONArray().put(JSONObject().put("uri", uri))
            val result = postJsonRpc(avContentUrl, "setPlayContent", params)
            val rpcError = result?.optJSONArray("error")
            if (result != null && rpcError == null) {
                val msg = "Input HDMI $validPort ($uri) -> HTTP 200 OK"
                Log.i(tag, msg)
                BridgeState.recordEvent(msg)
                return@execute
            }

            val fallback = resolveIrcc("Hdmi$validPort", "HDMI$validPort")
            if (fallback != null) {
                sendIrcc("HDMI $validPort", fallback.first, fallback.second)
            } else {
                val errText = rpcError?.toString() ?: "HTTP/network error"
                val msg = "Input HDMI $validPort ($uri) failed ($errText)"
                Log.w(tag, msg)
                BridgeState.recordEvent(msg)
            }
        }
    }

    fun setPower(on: Boolean) {
        executor.execute {
            val params = JSONArray().put(JSONObject().put("status", on))
            val result = postJsonRpc(systemUrl, "setPowerStatus", params)
            val rpcError = result?.optJSONArray("error")
            if (result != null && rpcError == null) {
                val msg = "Power ${if (on) "ON" else "OFF"} -> HTTP 200 OK"
                Log.i(tag, msg)
                BridgeState.recordEvent(msg)
                return@execute
            }

            if (!on) {
                val fallback = resolveIrcc("PowerOff", "TvPower")
                if (fallback != null && sendIrcc("PowerOff", fallback.first, fallback.second)) {
                    return@execute
                }
            }

            val errText = rpcError?.toString() ?: "HTTP/network error"
            val msg = "Power ${if (on) "ON" else "OFF"} failed ($errText)"
            Log.w(tag, msg)
            BridgeState.recordEvent(msg)
        }
    }

    fun setVolume(volume: Int) {
        val clamped = volume.coerceIn(0, 100)
        executor.execute {
            val params = JSONArray().put(
                JSONObject()
                    .put("target", "speaker")
                    .put("volume", clamped.toString())
            )
            val result = postJsonRpc(audioUrl, "setAudioVolume", params)
            if (result != null && result.optJSONArray("error") == null) {
                BridgeState.recordEvent("Volume -> $clamped (HTTP 200 OK)")
            } else {
                BridgeState.recordEvent("Volume -> $clamped failed")
            }
        }
    }

    fun stepVolume(increment: Boolean) {
        executor.execute {
            val delta = if (increment) "+1" else "-1"
            val params = JSONArray().put(
                JSONObject()
                    .put("target", "speaker")
                    .put("volume", delta)
            )
            val result = postJsonRpc(audioUrl, "setAudioVolume", params)
            if (result != null && result.optJSONArray("error") == null) {
                BridgeState.recordEvent("Volume $delta -> HTTP 200 OK")
                return@execute
            }

            val irccKey = if (increment) "VolumeUp" else "VolumeDown"
            val match = resolveIrcc(irccKey)
            if (match != null) {
                sendIrcc(irccKey, match.first, match.second)
            } else {
                BridgeState.recordEvent("Volume $delta failed")
            }
        }
    }

    fun setMute(muted: Boolean) {
        executor.execute {
            val params = JSONArray().put(JSONObject().put("status", muted))
            val result = postJsonRpc(audioUrl, "setAudioMute", params)
            if (result != null && result.optJSONArray("error") == null) {
                BridgeState.recordEvent("Mute -> $muted (HTTP 200 OK)")
                return@execute
            }

            val match = resolveIrcc("Mute")
            if (match != null) {
                sendIrcc("Mute", match.first, match.second)
            } else {
                BridgeState.recordEvent("Mute -> $muted failed")
            }
        }
    }

    fun getPowerStatusSync(): Boolean? {
        val result = postJsonRpc(systemUrl, "getPowerStatus", JSONArray()) ?: return null
        val arr = result.optJSONArray("result") ?: return null
        val obj = arr.optJSONObject(0) ?: return null
        return when (obj.optString("status")) {
            "active" -> true
            "standby" -> false
            else -> null
        }
    }

    fun getVolumeInfoSync(): Pair<Int, Boolean>? {
        val result = postJsonRpc(audioUrl, "getVolumeInformation", JSONArray()) ?: return null
        val outer = result.optJSONArray("result") ?: return null
        val targets = outer.optJSONArray(0) ?: return null
        for (i in 0 until targets.length()) {
            val target = targets.optJSONObject(i) ?: continue
            if (target.optString("target") == "speaker" || targets.length() == 1) {
                val vol = target.optInt("volume", -1)
                val mute = target.optBoolean("mute", false)
                if (vol in 0..100) return vol to mute
            }
        }
        return null
    }

    fun testLocalApiAsync() {
        executor.execute {
            val power = getPowerStatusSync()
            val volumeInfo = getVolumeInfoSync()
            val loaded = refreshIrccCodes()
            BridgeState.update { it.copy(irccLoaded = loaded || it.irccLoaded) }

            val summary = buildString {
                append("API Test (PSK active): ")
                append(
                    when (power) {
                        true -> "Power=ON"
                        false -> "Power=STANDBY"
                        null -> "Power=ERR"
                    }
                )
                append(", ")
                if (volumeInfo != null) {
                    append("Vol=${volumeInfo.first}, Mute=${volumeInfo.second}")
                } else {
                    append("Vol=ERR")
                }
            }
            Log.i(tag, summary)
            BridgeState.recordEvent(summary)
        }
    }

    private fun sendIrcc(label: String, irccName: String, irccCode: String): Boolean {
        val xml = """<?xml version="1.0"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
  <s:Body>
    <u:X_SendIRCC xmlns:u="urn:schemas-sony-com:service:IRCC:1">
      <IRCCCode>$irccCode</IRCCCode>
    </u:X_SendIRCC>
  </s:Body>
</s:Envelope>"""

        val request = Request.Builder()
            .url(irccUrl)
            .header(AUTH_HEADER, currentPsk())
            .header("Connection", "keep-alive")
            .header("SOAPACTION", "\"urn:schemas-sony-com:service:IRCC:1#X_SendIRCC\"")
            .post(xml.toRequestBody(xmlMediaType))
            .build()

        return try {
            client.newCall(request).execute().use { response ->
                val ok = response.isSuccessful
                val msg = "IRCC $label [$irccName] -> HTTP ${response.code}"
                if (ok) Log.i(tag, msg) else Log.w(tag, msg)
                BridgeState.recordEvent(msg)
                ok
            }
        } catch (e: Exception) {
            val msg = "IRCC $label [$irccName] -> ${e.javaClass.simpleName}: ${e.message}"
            Log.w(tag, msg)
            BridgeState.recordEvent(msg)
            false
        }
    }

    private fun postJsonRpc(
        url: String,
        method: String,
        params: JSONArray,
        logHttpError: Boolean = true
    ): JSONObject? {
        val payload = JSONObject()
            .put("method", method)
            .put("id", rpcId.getAndIncrement())
            .put("params", params)
            .put("version", "1.0")
            .toString()

        val request = Request.Builder()
            .url(url)
            .header(AUTH_HEADER, currentPsk())
            .header("Connection", "keep-alive")
            .post(payload.toRequestBody(jsonMediaType))
            .build()

        return try {
            client.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    val msg = "JSON-RPC $method -> HTTP ${response.code}"
                    Log.w(tag, "$msg ($url): $body")
                    if (logHttpError) BridgeState.recordEvent(msg)
                    return null
                }
                if (body.isBlank()) JSONObject() else JSONObject(body)
            }
        } catch (e: Exception) {
            Log.w(tag, "JSON-RPC $method ($url) failed: ${e.message}")
            null
        }
    }

    fun shutdown() {
        executor.shutdownNow()
        client.dispatcher.executorService.shutdown()
        connectionPool.evictAll()
    }

    companion object {
        const val DEFAULT_BASE_URL = "http://127.0.0.1"
        const val DEFAULT_PSK = "1234"
        const val AUTH_HEADER = "X-Auth-PSK"
        const val PLAY_PAUSE_FALLBACK_CODE = "AAAAAgAAAJcAAAAaAw=="
        private const val TIMEOUT_SECONDS = 3L
    }
}
