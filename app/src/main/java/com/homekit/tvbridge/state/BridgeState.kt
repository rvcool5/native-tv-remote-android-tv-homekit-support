package com.homekit.tvbridge.state

import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class ServiceStatus(val label: String) {
    STOPPED("STOPPED"),
    STARTING("STARTING"),
    RUNNING("RUNNING"),
    ERROR("ERROR")
}

data class BridgeSnapshot(
    val status: ServiceStatus = ServiceStatus.STOPPED,
    val controlMode: String = "Initializing…",
    val showAccessibilityButton: Boolean = false,
    val accessibilityEnabled: Boolean = false,
    val pairingCode: String = "--- -- ---",
    val setupUri: String = "",
    val macAddress: String = "—",
    val hostAddress: String = "—",
    val port: Int = 0,
    val configIndex: Int = 1,
    val pairedCount: Int = 0,
    val irccLoaded: Boolean = false,
    val braviaPsk: String = "1234",
    val latestEvent: String = "Waiting for HomeKit service…",
    val lastEvent: String = "Waiting for HomeKit service…",
    val errorMessage: String? = null
)

object BridgeState {
    private const val TAG = "BridgeState"
    private const val PREFS_NAME = "homekit_bridge_diag"
    private const val KEY_LAST_CRASH = "last_crash_trace"
    private const val MAX_TRACE_CHARS = 3500
    private const val MAX_LOG_LINES = 12

    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)
    private val recentLogs = ArrayDeque<String>(MAX_LOG_LINES)

    private val _state = MutableStateFlow(BridgeSnapshot())
    val state: StateFlow<BridgeSnapshot> = _state.asStateFlow()

    @Volatile
    private var appContext: Context? = null

    fun attachContext(context: Context) {
        appContext = context.applicationContext
        val savedCrash = try {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_LAST_CRASH, null)
        } catch (_: Throwable) {
            null
        }
        if (!savedCrash.isNullOrBlank()) {
            _state.update { current ->
                if (current.errorMessage == null && current.status == ServiceStatus.STOPPED) {
                    val headline = savedCrash.lineSequence().firstOrNull().orEmpty()
                        .ifBlank { "Previous crash captured" }
                    current.copy(
                        status = ServiceStatus.ERROR,
                        errorMessage = "Previous crash captured (see LAST EVENT)",
                        latestEvent = headline,
                        lastEvent = savedCrash
                    )
                } else {
                    current
                }
            }
        }
    }

    fun update(transform: (BridgeSnapshot) -> BridgeSnapshot) {
        _state.update(transform)
    }

    fun recordEvent(message: String) {
        val stamp = timeFormat.format(Date())
        val line = "[$stamp] $message"
        val combined = synchronized(recentLogs) {
            if (recentLogs.size >= MAX_LOG_LINES) recentLogs.removeFirst()
            recentLogs.addLast(line)
            recentLogs.joinToString("\n")
        }
        _state.update { it.copy(latestEvent = line, lastEvent = combined) }
    }

    fun recordHapLog(tag: String, level: String, message: String, throwable: Throwable?) {
        val stamp = timeFormat.format(Date())
        val headline = "[$stamp] [$level/$tag] $message"
        val line = if (throwable != null) {
            val trace = formatThrowable(throwable).take(MAX_TRACE_CHARS)
            "$headline\n$trace"
        } else {
            headline
        }
        val combined = synchronized(recentLogs) {
            if (recentLogs.size >= MAX_LOG_LINES) recentLogs.removeFirst()
            recentLogs.addLast(line)
            recentLogs.joinToString("\n")
        }
        _state.update { current ->
            if (throwable != null) {
                current.copy(
                    latestEvent = "$headline — ${throwable.javaClass.simpleName}: ${throwable.message ?: ""}".trim(),
                    lastEvent = combined,
                    errorMessage = "${throwable.javaClass.simpleName}: ${throwable.message ?: message}"
                )
            } else {
                current.copy(latestEvent = headline, lastEvent = combined)
            }
        }
    }

    fun recordCrash(label: String, throwable: Throwable, persist: Boolean = true) {
        val stamp = timeFormat.format(Date())
        val headline = "[$stamp] $label: ${throwable.javaClass.simpleName}: ${throwable.message ?: "no message"}"
        val trace = formatThrowable(throwable).take(MAX_TRACE_CHARS)
        val formatted = "[$stamp] $label\n$trace"
        Log.e(TAG, formatted)

        if (persist) {
            try {
                appContext
                    ?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    ?.edit()
                    ?.putString(KEY_LAST_CRASH, formatted)
                    ?.commit()
            } catch (_: Throwable) {
            }
        }

        synchronized(recentLogs) {
            recentLogs.clear()
            recentLogs.addLast(formatted)
        }

        _state.update {
            it.copy(
                status = ServiceStatus.ERROR,
                errorMessage = "${throwable.javaClass.simpleName}: ${throwable.message ?: "no message"}",
                latestEvent = headline,
                lastEvent = formatted
            )
        }
    }

    fun clearSavedCrash() {
        try {
            appContext
                ?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                ?.edit()
                ?.remove(KEY_LAST_CRASH)
                ?.apply()
        } catch (_: Throwable) {
        }
    }

    fun formatThrowable(throwable: Throwable): String {
        val sw = StringWriter()
        val pw = PrintWriter(sw)
        throwable.printStackTrace(pw)
        pw.flush()
        return sw.toString()
    }
}
