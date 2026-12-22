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
import android.view.View
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.homekit.tvbridge.R
import com.homekit.tvbridge.control.FlavorControlFactory
import com.homekit.tvbridge.databinding.ActivityMainBinding
import com.homekit.tvbridge.service.HomekitTvService
import com.homekit.tvbridge.state.BridgeSnapshot
import com.homekit.tvbridge.state.BridgeState
import com.homekit.tvbridge.state.ServiceStatus
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private val tag = "MainActivity"
    private var binding: ActivityMainBinding? = null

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
        try {
            BridgeState.attachContext(this)
            val inflated = ActivityMainBinding.inflate(layoutInflater)
            binding = inflated
            setContentView(inflated.root)

            setupButtons(inflated)
            observeBridgeState()
            ensureStarted()
        } catch (t: Throwable) {
            Log.e(tag, "MainActivity onCreate failed", t)
            BridgeState.recordCrash("MainActivity init error", t)
            showFallbackErrorScreen(t)
        }
    }

    override fun onResume() {
        super.onResume()
        try {
            updateBatteryOptimizationButton()
            HomekitTvService.refreshUi(this)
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
            "HAP Endpoint: ${snapshot.hostAddress}:${snapshot.port}"
        } else {
            "HAP Endpoint: ${snapshot.hostAddress}"
        }
        b.tvMac.text = "Accessory ID: ${snapshot.macAddress}"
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
        b.tvLastEvent.text = snapshot.lastEvent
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
