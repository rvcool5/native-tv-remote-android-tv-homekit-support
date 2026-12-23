package com.homekit.tvbridge.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.homekit.tvbridge.BuildConfig
import com.homekit.tvbridge.R
import com.homekit.tvbridge.bravia.BraviaSettings
import com.homekit.tvbridge.control.FlavorControlFactory
import com.homekit.tvbridge.databinding.ActivityMainBinding
import com.homekit.tvbridge.hap.HomeKitQrGenerator
import com.homekit.tvbridge.service.HomekitTvService
import com.homekit.tvbridge.state.BridgeSnapshot
import com.homekit.tvbridge.state.BridgeState
import com.homekit.tvbridge.state.ServiceStatus
import com.homekit.tvbridge.update.GitHubUpdater
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private val tag = "MainActivity"
    private var binding: ActivityMainBinding? = null
    private var availableRelease: GitHubUpdater.ReleaseInfo? = null
    private var downloadedApk: File? = null
    private var isDownloadingUpdate = false
    private var isCheckingUpdates = false
    private var lastRenderedSetupUri: String = ""

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        try {
            HomekitTvService.start(this)
        } catch (t: Throwable) {
            BridgeState.recordCrash("Service start after permission failed", t)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableFullscreenTvMode()
        try {
            BridgeState.attachContext(this)
            val inflated = ActivityMainBinding.inflate(layoutInflater)
            binding = inflated
            setContentView(inflated.root)

            setupVersionBadge(inflated)
            setupPskInput(inflated)
            setupButtons(inflated)
            observeBridgeState()
            ensureStarted()
            checkForUpdates(manual = false)
        } catch (t: Throwable) {
            Log.e(tag, "MainActivity onCreate failed", t)
            BridgeState.recordCrash("MainActivity init error", t)
            showFallbackErrorScreen(t)
        }
    }

    override fun onResume() {
        super.onResume()
        enableFullscreenTvMode()
        try {
            updateBatteryOptimizationButton()
            HomekitTvService.refreshUi(this)
        } catch (_: Throwable) {
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) enableFullscreenTvMode()
    }

    private fun enableFullscreenTvMode() {
        try {
            WindowCompat.setDecorFitsSystemWindows(window, false)
            val controller = WindowInsetsControllerCompat(window, window.decorView)
            controller.hide(WindowInsetsCompat.Type.systemBars())
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        } catch (_: Throwable) {
        }
    }

    private fun setupVersionBadge(b: ActivityMainBinding) {
        b.tvVersionBadge.text = "v${BuildConfig.VERSION_NAME}"
    }

    private fun setupPskInput(b: ActivityMainBinding) {
        val currentPsk = BraviaSettings.getPsk(this)
        b.etPsk.setText(currentPsk)
        BridgeState.update { it.copy(braviaPsk = currentPsk) }
        updatePskStatusLabel(b, currentPsk)

        b.btnSavePsk.setOnClickListener {
            savePskFromInput(b)
        }
        b.etPsk.setOnEditorActionListener { _, actionId, event ->
            val isDoneAction = actionId == EditorInfo.IME_ACTION_DONE
            val isConfirmKey = event != null &&
                event.action == KeyEvent.ACTION_DOWN &&
                (event.keyCode == KeyEvent.KEYCODE_ENTER ||
                    event.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER ||
                    event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER)
            if (isDoneAction || isConfirmKey) {
                savePskFromInput(b)
                true
            } else {
                false
            }
        }
        b.etPsk.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN &&
                (keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER)
            ) {
                savePskFromInput(b)
                true
            } else {
                false
            }
        }
    }

    private fun savePskFromInput(b: ActivityMainBinding) {
        val raw = b.etPsk.text?.toString().orEmpty()
        val effective = BraviaSettings.savePsk(this, raw)
        b.etPsk.setText(effective)
        b.etPsk.setSelection(effective.length)
        BridgeState.update { it.copy(braviaPsk = effective) }
        updatePskStatusLabel(b, effective)
        hideKeyboard(b.etPsk)
        b.etPsk.clearFocus()
        b.btnSavePsk.requestFocus()
        BridgeState.recordEvent("Sony PSK saved — applied immediately to X-Auth-PSK")
    }

    private fun updatePskStatusLabel(b: ActivityMainBinding, psk: String) {
        b.tvPskStatus.text = "Active Header: X-Auth-PSK: $psk (blank defaults to 1234)"
    }

    private fun hideKeyboard(view: View) {
        try {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(view.windowToken, 0)
        } catch (_: Throwable) {
        }
    }

    private fun setupButtons(b: ActivityMainBinding) {
        try {
            b.btnBatteryOpt.setOnClickListener {
                requestBatteryOptimizationExemption()
            }

            b.btnAccessibility.setOnClickListener {
                FlavorControlFactory.openAccessibilitySettings(this)
            }

            b.btnUpdateAvailable.setOnClickListener {
                onUpdateAvailableClicked()
            }

            b.btnCheckUpdates.setOnClickListener {
                checkForUpdates(manual = true)
            }

            b.btnRestart.setOnClickListener {
                try {
                    HomekitTvService.restart(this)
                } catch (t: Throwable) {
                    BridgeState.recordCrash("Restart button error", t)
                }
            }

            b.btnTestApi.setOnClickListener {
                try {
                    HomekitTvService.testApi(this)
                } catch (t: Throwable) {
                    BridgeState.recordCrash("Test API button error", t)
                }
            }

            b.btnResetPairings.setOnClickListener {
                try {
                    AlertDialog.Builder(this)
                        .setTitle(R.string.confirm_reset_title)
                        .setMessage(R.string.confirm_reset_message)
                        .setNegativeButton(R.string.cancel, null)
                        .setPositiveButton(R.string.reset) { _, _ ->
                            HomekitTvService.resetPairings(this)
                        }
                        .show()
                } catch (t: Throwable) {
                    BridgeState.recordCrash("Reset dialog error", t)
                }
            }

            b.btnRestart.requestFocus()
            updateBatteryOptimizationButton()
        } catch (t: Throwable) {
            BridgeState.recordCrash("Button setup error", t)
        }
    }

    private fun checkForUpdates(manual: Boolean) {
        if (isCheckingUpdates || isDownloadingUpdate) return
        isCheckingUpdates = true
        val b = binding
        if (manual && b != null) {
            b.btnCheckUpdates.isEnabled = false
            BridgeState.recordEvent("Checking GitHub Releases (${GitHubUpdater.owner}/${GitHubUpdater.repo})…")
        }

        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                GitHubUpdater.checkForUpdate()
            }
            isCheckingUpdates = false
            val currentBinding = binding ?: return@launch
            currentBinding.btnCheckUpdates.isEnabled = true

            when (result) {
                is GitHubUpdater.CheckResult.UpdateAvailable -> {
                    availableRelease = result.release
                    downloadedApk = null
                    currentBinding.btnUpdateAvailable.text =
                        getString(R.string.btn_update_available, result.release.tagName)
                    currentBinding.btnUpdateAvailable.visibility = View.VISIBLE
                    BridgeState.recordEvent(
                        "Update available: ${result.release.tagName} (${result.release.assetName})"
                    )
                }

                is GitHubUpdater.CheckResult.UpToDate -> {
                    availableRelease = null
                    currentBinding.btnUpdateAvailable.visibility = View.GONE
                    if (manual) {
                        BridgeState.recordEvent(
                            "App is up to date (v${result.currentVersion}, latest ${result.latestTag}) — OK"
                        )
                    }
                }

                is GitHubUpdater.CheckResult.Error -> {
                    if (manual) {
                        BridgeState.recordEvent("Update check failed: ${result.message}")
                    } else {
                        Log.w(tag, "Silent update check failed: ${result.message}")
                    }
                }
            }
        }
    }

    private fun onUpdateAvailableClicked() {
        val release = availableRelease ?: return
        if (isDownloadingUpdate) return

        val existing = downloadedApk
        if (existing != null && existing.exists() && existing.length() > 0L) {
            installDownloadedApk(existing)
            return
        }

        isDownloadingUpdate = true
        val b = binding ?: return
        b.btnUpdateAvailable.isEnabled = false
        b.btnCheckUpdates.isEnabled = false
        b.layoutUpdateProgress.visibility = View.VISIBLE
        b.progressUpdate.isIndeterminate = release.assetSizeBytes <= 0L
        b.progressUpdate.progress = 0
        b.tvUpdateProgress.text = "Downloading ${release.assetName}…"
        b.btnUpdateAvailable.text = getString(R.string.btn_downloading_update, 0)

        lifecycleScope.launch {
            try {
                val apkFile = withContext(Dispatchers.IO) {
                    GitHubUpdater.downloadApk(applicationContext, release) { percent, downloaded, total ->
                        runOnUiThread {
                            val ui = binding ?: return@runOnUiThread
                            if (percent >= 0) {
                                ui.progressUpdate.isIndeterminate = false
                                ui.progressUpdate.progress = percent
                                val dlMb = downloaded / (1024f * 1024f)
                                val totMb = total / (1024f * 1024f)
                                ui.tvUpdateProgress.text =
                                    "Downloading ${release.assetName}: $percent% (${String.format(Locale.US, "%.1f", dlMb)} / ${String.format(Locale.US, "%.1f", totMb)} MB)"
                                ui.btnUpdateAvailable.text =
                                    getString(R.string.btn_downloading_update, percent)
                            } else {
                                ui.progressUpdate.isIndeterminate = true
                                val dlMb = downloaded / (1024f * 1024f)
                                ui.tvUpdateProgress.text =
                                    "Downloading ${release.assetName}: ${String.format(Locale.US, "%.1f", dlMb)} MB…"
                            }
                        }
                    }
                }

                downloadedApk = apkFile
                isDownloadingUpdate = false
                val ui = binding ?: return@launch
                ui.progressUpdate.isIndeterminate = false
                ui.progressUpdate.progress = 100
                ui.tvUpdateProgress.text = "Download complete — launching installer…"
                ui.btnUpdateAvailable.isEnabled = true
                ui.btnCheckUpdates.isEnabled = true
                ui.btnUpdateAvailable.text = "Install ${release.tagName}"
                BridgeState.recordEvent("Update ${release.tagName} downloaded -> HTTP 200 OK")

                installDownloadedApk(apkFile)
            } catch (t: Throwable) {
                isDownloadingUpdate = false
                val ui = binding ?: return@launch
                ui.btnUpdateAvailable.isEnabled = true
                ui.btnCheckUpdates.isEnabled = true
                ui.layoutUpdateProgress.visibility = View.GONE
                ui.btnUpdateAvailable.text =
                    getString(R.string.btn_update_available, release.tagName)
                BridgeState.recordEvent("Update download error: ${t.message ?: t.javaClass.simpleName}")
            }
        }
    }

    private fun installDownloadedApk(apkFile: File) {
        if (!GitHubUpdater.canInstallPackages(this)) {
            AlertDialog.Builder(this)
                .setTitle(R.string.install_permission_title)
                .setMessage(R.string.install_permission_message)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.open_settings) { _, _ ->
                    try {
                        startActivity(GitHubUpdater.createUnknownSourcesIntent(this))
                    } catch (t: Throwable) {
                        BridgeState.recordEvent("Failed opening install settings: ${t.message}")
                    }
                }
                .show()
            return
        }

        try {
            GitHubUpdater.launchInstaller(this, apkFile)
        } catch (t: Throwable) {
            Log.e(tag, "Failed launching APK installer", t)
            BridgeState.recordEvent("Installer launch error: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    private fun updateBatteryOptimizationButton() {
        val b = binding ?: return
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        val ignoring = pm.isIgnoringBatteryOptimizations(packageName)
        b.btnBatteryOpt.visibility = if (ignoring) View.GONE else View.VISIBLE
    }

    @SuppressLint("BatteryLife")
    private fun requestBatteryOptimizationExemption() {
        try {
            val directIntent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            if (directIntent.resolveActivity(packageManager) != null) {
                startActivity(directIntent)
            } else {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        } catch (t: Throwable) {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (fallbackErr: Throwable) {
                BridgeState.recordCrash("Battery optimization settings error", fallbackErr, persist = false)
            }
        }
    }

    private fun ensureStarted() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val granted = ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.POST_NOTIFICATIONS
                ) == PackageManager.PERMISSION_GRANTED
                if (!granted) {
                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    return
                }
            }
            HomekitTvService.start(this)
        } catch (t: Throwable) {
            BridgeState.recordCrash("ensureStarted error", t)
        }
    }

    private fun observeBridgeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                BridgeState.state.collect { snapshot ->
                    try {
                        render(snapshot)
                    } catch (t: Throwable) {
                        Log.e(tag, "Render error", t)
                        binding?.tvLastEvent?.text =
                            "UI render error:\n${BridgeState.formatThrowable(t)}"
                    }
                }
            }
        }
    }

    private fun render(snapshot: BridgeSnapshot) {
        val b = binding ?: return
        b.tvPairingCode.text = snapshot.pairingCode
        if (snapshot.setupUri.isNotBlank() && snapshot.setupUri != lastRenderedSetupUri) {
            HomeKitQrGenerator.generate(snapshot.setupUri, 512)?.let { bmp ->
                b.ivPairingQr.setImageBitmap(bmp)
                lastRenderedSetupUri = snapshot.setupUri
            }
        }
        b.tvStatusPill.text = snapshot.status.label

        val pillColor = when (snapshot.status) {
            ServiceStatus.RUNNING -> R.color.status_running
            ServiceStatus.STARTING -> R.color.status_starting
            ServiceStatus.ERROR -> R.color.status_error
            ServiceStatus.STOPPED -> R.color.status_stopped
        }
        (b.tvStatusPill.background?.mutate() as? GradientDrawable)?.setColor(
            ContextCompat.getColor(this, pillColor)
        )

        b.tvMode.text = "Mode: ${snapshot.controlMode}"
        b.btnAccessibility.visibility = if (snapshot.showAccessibilityButton) View.VISIBLE else View.GONE
        if (snapshot.showAccessibilityButton) {
            b.btnAccessibility.text = if (snapshot.accessibilityEnabled) {
                "${getString(R.string.btn_accessibility_enabled)} ✓"
            } else {
                getString(R.string.btn_accessibility)
            }
        }

        b.tvEndpoint.text = if (snapshot.port > 0) {
            "HAP Endpoint: ${snapshot.hostAddress}:${snapshot.port} • c#=${snapshot.configIndex}"
        } else {
            "HAP Endpoint: ${snapshot.hostAddress}"
        }
        b.tvMac.text = "Accessory ID: ${snapshot.macAddress}"
        updatePskStatusLabel(b, snapshot.braviaPsk)

        b.tvPairedState.text = when {
            snapshot.errorMessage != null -> snapshot.errorMessage
            snapshot.pairedCount > 0 -> "Paired with ${snapshot.pairedCount} Apple Home controller(s)"
            snapshot.status == ServiceStatus.RUNNING -> "Unpaired — ready to add in Apple Home"
            else -> "Waiting to advertise via JmDNS…"
        }
        b.tvPairedState.setTextColor(
            ContextCompat.getColor(
                this,
                when {
                    snapshot.errorMessage != null -> R.color.status_error
                    snapshot.pairedCount > 0 -> R.color.status_running
                    else -> R.color.text_secondary
                }
            )
        )

        // Render high-contrast, color-coded LAST EVENT card
        val headline = snapshot.latestEvent.ifBlank { snapshot.lastEvent.lineSequence().lastOrNull().orEmpty() }
        val eventLevel = classifyEvent(headline)
        b.tvLastEventHeadline.text = headline
        // Show the last 8 log entries right beneath the headline with no gap (newest first).
        val tailLines = snapshot.lastEvent
            .lineSequence()
            .filter { it.isNotBlank() }
            .toList()
            .takeLast(8)
            .reversed()
            .joinToString("\n")
        b.tvLastEvent.text = tailLines

        val cardBg = b.cardLastEvent.background?.mutate() as? GradientDrawable
        val density = resources.displayMetrics.density
        val strokePx = (2f * density).toInt().coerceAtLeast(2)
        when (eventLevel) {
            EventLevel.SUCCESS -> {
                val color = ContextCompat.getColor(this, R.color.status_running)
                b.tvLastEventHeadline.setTextColor(color)
                b.tvEventStatusTag.setTextColor(color)
                b.tvEventStatusTag.text = "OK"
                cardBg?.setColor(ContextCompat.getColor(this, R.color.status_ok_bg))
                cardBg?.setStroke(strokePx, color)
            }
            EventLevel.ERROR -> {
                val color = ContextCompat.getColor(this, R.color.status_error)
                b.tvLastEventHeadline.setTextColor(color)
                b.tvEventStatusTag.setTextColor(color)
                b.tvEventStatusTag.text = "ERROR"
                cardBg?.setColor(ContextCompat.getColor(this, R.color.status_err_bg))
                cardBg?.setStroke(strokePx, color)
            }
            EventLevel.INFO -> {
                val accent = ContextCompat.getColor(this, R.color.accent_blue)
                b.tvLastEventHeadline.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
                b.tvEventStatusTag.setTextColor(accent)
                b.tvEventStatusTag.text = "INFO"
                cardBg?.setColor(ContextCompat.getColor(this, R.color.status_info_bg))
                cardBg?.setStroke(strokePx, accent)
            }
        }
    }

    private enum class EventLevel { SUCCESS, ERROR, INFO }

    private fun classifyEvent(text: String): EventLevel {
        val lower = text.lowercase()
        val isError = lower.contains("err") ||
            lower.contains("fail") ||
            lower.contains("exception") ||
            lower.contains("crash") ||
            lower.contains("timeout") ||
            lower.contains("http 4") ||
            lower.contains("http 5") ||
            lower.contains("no ircc code") ||
            lower.contains("network lost")
        if (isError) return EventLevel.ERROR

        val isSuccess = lower.contains("http 200") ||
            lower.contains("http 201") ||
            lower.contains("http 204") ||
            lower.contains("-> ok") ||
            lower.contains(" ok)") ||
            lower.contains("— ok") ||
            lower.contains("ready at") ||
            lower.contains("loaded ") ||
            lower.contains("power=on") ||
            lower.contains("power=standby") ||
            lower.contains("applied immediately") ||
            lower.contains("updated")
        if (isSuccess) return EventLevel.SUCCESS

        return EventLevel.INFO
    }

    private fun showFallbackErrorScreen(throwable: Throwable) {
        try {
            val scroll = ScrollView(this).apply {
                setBackgroundColor(Color.parseColor("#0B0F17"))
                setPadding(48, 32, 48, 32)
            }
            val text = TextView(this).apply {
                setTextColor(Color.parseColor("#FCA5A5"))
                textSize = 13f
                typeface = android.graphics.Typeface.MONOSPACE
                text = "HomeKit TV Bridge Startup Error:\n\n${BridgeState.formatThrowable(throwable)}"
            }
            scroll.addView(text)
            setContentView(scroll)
        } catch (_: Throwable) {
        }
    }
}
