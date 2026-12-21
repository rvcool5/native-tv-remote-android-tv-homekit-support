package com.homekit.tvbridge

import android.app.Application
import android.os.Looper
import android.util.Log
import com.homekit.tvbridge.state.BridgeState

/**
 * Installs a process-wide uncaught exception handler so background errors
 * (e.g., from Netty/JmDNS/HAP-Java) are logged into LAST EVENT instead of
 * silently closing the app with a black screen.
 */
class HomekitTvApp : Application() {

    override fun onCreate() {
        super.onCreate()
        try {
            BridgeState.attachContext(this)
            val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
                val isMainThread = try {
                    thread === Looper.getMainLooper().thread
                } catch (_: Throwable) {
                    false
                }
                Log.e(TAG, "Uncaught exception on thread '${thread.name}' (main=$isMainThread)", throwable)
                BridgeState.recordCrash(
                    label = "UNCAUGHT [${thread.name}]",
                    throwable = throwable,
                    persist = true
                )
                if (isMainThread) {
                    previousHandler?.uncaughtException(thread, throwable)
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Application initialization error", t)
        }
    }

    companion object {
        private const val TAG = "HomekitTvApp"
    }
}
