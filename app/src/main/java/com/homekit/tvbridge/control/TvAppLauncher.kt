package com.homekit.tvbridge.control

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.util.Log
import com.homekit.tvbridge.state.BridgeState
import java.util.concurrent.Executors

/**
 * Handles Apple Home TV InputSource app launchers (YouTube, Netflix, Prime Video, JioHotstar),
 * the "Free TV Memory" cleanup action, and opening Android TV Settings from PowerModeSelection.
 */
object TvAppLauncher {
    private const val TAG = "TvAppLauncher"

    const val INPUT_ID_HOME = 1
    const val INPUT_ID_HDMI_1 = 2
    const val INPUT_ID_HDMI_2 = 3
    const val INPUT_ID_HDMI_3 = 4
    const val INPUT_ID_HDMI_4 = 5
    const val INPUT_ID_FREE_MEMORY = 10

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
            identifier = 6,
            displayName = "YouTube",
            candidatePackages = listOf("com.google.android.youtube.tv", "com.google.android.youtube")
        ),
        AppInputSpec(
            identifier = 7,
            displayName = "Netflix",
            candidatePackages = listOf("com.netflix.ninja", "com.netflix.mediaclient")
        ),
        AppInputSpec(
            identifier = 8,
            displayName = "Prime Video",
            candidatePackages = listOf("com.amazon.amazonvideo.livingroom", "com.amazon.avod.thirdpartyclient")
        ),
        AppInputSpec(
            identifier = 9,
            displayName = "JioHotstar",
            candidatePackages = listOf("in.startv.hotstar", "in.startv.hotstar.dplus")
        )
    )

    fun findAppByIdentifier(identifier: Int): AppInputSpec? =
        SUPPORTED_APPS.firstOrNull { it.identifier == identifier }

    fun getInstalledApps(context: Context): List<AppInputSpec> {
        return SUPPORTED_APPS.filter { resolveLaunchIntent(context, it) != null }
    }

    fun resolveInstalledPackage(context: Context, spec: AppInputSpec): String? {
        val pm = context.packageManager
        for (pkg in spec.candidatePackages) {
            if (pm.getLeanbackLaunchIntentForPackage(pkg) != null ||
                pm.getLaunchIntentForPackage(pkg) != null
            ) {
                return pkg
            }
        }
        return null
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
                    BridgeState.recordEvent("Free TV Memory failed: ActivityManager unavailable")
                    return
                }

            val before = ActivityManager.MemoryInfo()
            am.getMemoryInfo(before)

            val selfPkg = context.packageName
            val killedPackages = mutableSetOf<String>()

            // Clear background processes reported as running
            val running = am.runningAppProcesses.orEmpty()
            for (proc in running) {
                val importance = proc.importance
                if (importance >= ActivityManager.RunningAppProcessInfo.IMPORTANCE_BACKGROUND) {
                    for (pkg in proc.pkgList.orEmpty()) {
                        if (pkg != selfPkg && pkg != "android" && !pkg.startsWith("com.android.systemui")) {
                            try {
                                am.killBackgroundProcesses(pkg)
                                killedPackages.add(pkg)
                            } catch (_: Throwable) {
                            }
                        }
                    }
                }
            }

            // Also request cleanup of known streaming/media apps that may linger in cache
            for (spec in SUPPORTED_APPS) {
                for (pkg in spec.candidatePackages) {
                    if (pkg != selfPkg) {
                        try {
                            am.killBackgroundProcesses(pkg)
                            killedPackages.add(pkg)
                        } catch (_: Throwable) {
                        }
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
            val availMb = after.availMem / (1024L * 1024L)
            val totalMb = after.totalMem / (1024L * 1024L)

            val msg = "Free TV Memory: freed $freedMb MB across ${killedPackages.size} app(s) " +
                "($availMb / $totalMb MB free) — OK"
            Log.i(TAG, msg)
            BridgeState.recordEvent(msg)
        } catch (t: Throwable) {
            val msg = "Free TV Memory failed: ${t.javaClass.simpleName}: ${t.message}"
            Log.w(TAG, msg, t)
            BridgeState.recordEvent(msg)
        }
    }
}
