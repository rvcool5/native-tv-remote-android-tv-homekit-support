package com.homekit.tvbridge.control

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import com.homekit.tvbridge.state.BridgeState
import java.util.concurrent.Executors

/**
 * Handles Apple Home TV app launchers (YouTube, Netflix, Prime Video, JioHotstar, Apple TV,
 * Sony LIV, Zee5), Android TV Settings, Network & Wi-Fi Settings, and the upgraded
 * "Kill All Apps & Free Memory" RAM cleanup with visible on-screen Toast feedback.
 */
object TvAppLauncher {
    private const val TAG = "TvAppLauncher"

    const val INPUT_ID_HOME = 1
    const val INPUT_ID_HDMI_1 = 2
    const val INPUT_ID_HDMI_2 = 3
    const val INPUT_ID_HDMI_3 = 4
    const val INPUT_ID_HDMI_4 = 5
    const val INPUT_ID_FREE_MEMORY = 99
    const val INPUT_ID_TV_SETTINGS = 98
    const val INPUT_ID_WIFI_SETTINGS = 97

    /**
     * Resolves the TV's real user-facing device name (e.g. "Sony BRAVIA 4K") from
     * Settings.Global.DEVICE_NAME -> Settings.Secure "bluetooth_name" -> Build.MODEL.
     */
    fun resolveTvDeviceName(context: Context): String {
        val resolver = context.applicationContext.contentResolver
        val candidates = listOf(
            runCatching { Settings.Global.getString(resolver, Settings.Global.DEVICE_NAME) }.getOrNull(),
            runCatching { Settings.Secure.getString(resolver, "bluetooth_name") }.getOrNull(),
            Build.MODEL,
            "Smart TV"
        )
        val picked = candidates
            .mapNotNull { it?.trim() }
            .firstOrNull {
                it.isNotEmpty() &&
                    !it.equals("NativeTV Remote", ignoreCase = true) &&
                    !it.equals("Android TV HomeKit Bridge", ignoreCase = true) &&
                    !it.equals("HomeKit TV Bridge", ignoreCase = true)
            }
            ?: "Smart TV"
        // Keep DNS-SD / HomeKit service label within 63-byte UTF-8 limit.
        return if (picked.toByteArray(Charsets.UTF_8).size <= 63) picked else picked.take(40).trim()
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "TvAppLauncherWorker").apply { isDaemon = true }
    }

    data class AppInputSpec(
        val identifier: Int,
        val displayName: String,
        val candidatePackages: List<String>
    )

    val SUPPORTED_APPS: List<AppInputSpec> = listOf(
        AppInputSpec(
            identifier = 10,
            displayName = "YouTube",
            candidatePackages = listOf("com.google.android.youtube.tv", "com.google.android.youtube")
        ),
        AppInputSpec(
            identifier = 11,
            displayName = "Netflix",
            candidatePackages = listOf("com.netflix.ninja", "com.netflix.mediaclient")
        ),
        AppInputSpec(
            identifier = 12,
            displayName = "Prime Video",
            candidatePackages = listOf("com.amazon.amazonvideo.livingroom", "com.amazon.avod.thirdpartyclient")
        ),
        AppInputSpec(
            identifier = 13,
            displayName = "JioHotstar",
            candidatePackages = listOf("in.startv.hotstar", "in.startv.hotstar.dplus")
        ),
        AppInputSpec(
            identifier = 14,
            displayName = "Apple TV",
            candidatePackages = listOf("com.apple.atve.androidtv.appletv", "com.apple.atve.sony.appletv")
        ),
        AppInputSpec(
            identifier = 15,
            displayName = "Sony LIV",
            candidatePackages = listOf("com.sonyliv", "com.sony.liv")
        ),
        AppInputSpec(
            identifier = 16,
            displayName = "Zee5",
            candidatePackages = listOf("com.graymatrix.did")
        )
    )

    fun findAppByIdentifier(identifier: Int): AppInputSpec? =
        SUPPORTED_APPS.firstOrNull { it.identifier == identifier }

    fun getInstalledApps(context: Context): List<AppInputSpec> {
        return SUPPORTED_APPS.filter { resolveLaunchIntent(context, it) != null }
    }

    private fun resolveLaunchIntent(context: Context, spec: AppInputSpec): Pair<String, Intent>? {
        val pm = context.packageManager
        for (pkg in spec.candidatePackages) {
            val intent = pm.getLeanbackLaunchIntentForPackage(pkg)
                ?: pm.getLaunchIntentForPackage(pkg)
            if (intent != null) {
                intent.addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
                )
                return pkg to intent
            }
        }
        return null
    }

    fun launchApp(context: Context, spec: AppInputSpec): Boolean {
        return try {
            val match = resolveLaunchIntent(context, spec)
            if (match == null) {
                val msg = "App not installed: ${spec.displayName}"
                Log.w(TAG, msg)
                BridgeState.recordEvent(msg)
                false
            } else {
                context.startActivity(match.second)
                val msg = "Launched ${spec.displayName} (${match.first}) — OK"
                Log.i(TAG, msg)
                BridgeState.recordEvent(msg)
                true
            }
        } catch (t: Throwable) {
            val msg = "Failed launching ${spec.displayName}: ${t.javaClass.simpleName}: ${t.message}"
            Log.w(TAG, msg, t)
            BridgeState.recordEvent(msg)
            false
        }
    }

    fun openTvSettings(context: Context, fallbackAction: (() -> Unit)? = null) {
        try {
            val intent = Intent(Settings.ACTION_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            val msg = "Opened Android TV Settings — OK"
            Log.i(TAG, msg)
            BridgeState.recordEvent(msg)
        } catch (t: Throwable) {
            Log.w(TAG, "ACTION_SETTINGS failed, trying fallback", t)
            if (fallbackAction != null) {
                BridgeState.recordEvent("Opening TV Settings via IRCC fallback…")
                fallbackAction.invoke()
            } else {
                BridgeState.recordEvent("Failed opening TV Settings: ${t.javaClass.simpleName}")
            }
        }
    }

    fun openWifiSettings(context: Context) {
        try {
            val intent = Intent(Settings.ACTION_WIFI_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            val msg = "Opened Network & Wi-Fi Settings — OK"
            Log.i(TAG, msg)
            BridgeState.recordEvent(msg)
        } catch (t: Throwable) {
            val msg = "Failed opening Wi-Fi Settings: ${t.javaClass.simpleName}: ${t.message}"
            Log.w(TAG, msg, t)
            BridgeState.recordEvent(msg)
        }
    }

    fun freeTvMemoryAsync(context: Context) {
        val appContext = context.applicationContext
        worker.execute {
            freeTvMemorySync(appContext)
        }
    }

    fun freeTvMemorySync(context: Context) {
        try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                ?: run {
                    BridgeState.recordEvent("Kill All Apps failed: ActivityManager unavailable")
                    return
                }

            val before = ActivityManager.MemoryInfo()
            am.getMemoryInfo(before)

            val selfPkg = context.packageName
            val killedPackages = mutableSetOf<String>()

            // Loop through all installed non-system user apps (excluding ourselves).
            val installedApps = try {
                context.packageManager.getInstalledApplications(0)
            } catch (t: Throwable) {
                Log.w(TAG, "getInstalledApplications failed", t)
                emptyList()
            }
            for (appInfo in installedApps) {
                val isSystem = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                val pkg = appInfo.packageName
                if (!isSystem && pkg != null && pkg != selfPkg) {
                    try {
                        am.killBackgroundProcesses(pkg)
                        killedPackages.add(pkg)
                    } catch (_: Throwable) {
                    }
                }
            }

            try {
                Thread.sleep(250L)
            } catch (_: InterruptedException) {
            }

            val after = ActivityManager.MemoryInfo()
            am.getMemoryInfo(after)

            val freedBytes = (after.availMem - before.availMem).coerceAtLeast(0L)
            val freedMb = freedBytes / (1024L * 1024L)
            val freeMb = after.availMem / (1024L * 1024L)
            val killedCount = killedPackages.size

            val summary = "Killed $killedCount apps • Freed $freedMb MB RAM (Free: $freeMb MB)"
            Log.i(TAG, summary)
            BridgeState.recordEvent("$summary — OK")

            val appContext = context.applicationContext
            mainHandler.post {
                try {
                    Toast.makeText(appContext, summary, Toast.LENGTH_LONG).show()
                } catch (t: Throwable) {
                    Log.w(TAG, "Toast failed", t)
                }
            }
        } catch (t: Throwable) {
            val msg = "Kill All Apps failed: ${t.javaClass.simpleName}: ${t.message}"
            Log.w(TAG, msg, t)
            BridgeState.recordEvent(msg)
        }
    }
}
