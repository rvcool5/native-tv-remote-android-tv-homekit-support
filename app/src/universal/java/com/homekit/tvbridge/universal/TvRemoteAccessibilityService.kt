package com.homekit.tvbridge.universal

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.homekit.tvbridge.state.BridgeState

/**
 * AccessibilityService providing universal Android TV D-pad focus movement,
 * Select (ACTION_CLICK), Back (GLOBAL_ACTION_BACK), and Home (GLOBAL_ACTION_HOME)
 * for TVs without Sony Bravia IP Control.
 */
class TvRemoteAccessibilityService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "TvRemoteAccessibilityService connected")
        BridgeState.recordEvent("Accessibility Service connected (universal remote ready)")
        BridgeState.update { it.copy(accessibilityEnabled = true) }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Events keep rootInActiveWindow fresh; no tracking/logging of screen text is performed.
    }

    override fun onInterrupt() {
        Log.w(TAG, "TvRemoteAccessibilityService interrupted")
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        if (instance === this) {
            instance = null
        }
        BridgeState.update { it.copy(accessibilityEnabled = false) }
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
        }
        BridgeState.update { it.copy(accessibilityEnabled = false) }
        super.onDestroy()
    }

    fun moveFocus(direction: Int, label: String) {
        mainHandler.post {
            try {
                val root = rootInActiveWindow
                if (root == null) {
                    BridgeState.recordEvent("Accessibility $label: no active window")
                    return@post
                }

                val current = findCurrentFocus(root)
                val target = current?.focusSearch(direction) ?: findFirstFocusable(root)
                if (target != null) {
                    val focused = target.performAction(AccessibilityNodeInfo.ACTION_FOCUS) ||
                        target.performAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS)
                    BridgeState.recordEvent("Accessibility $label -> ${if (focused) "OK" else "ignored"}")
                } else {
                    BridgeState.recordEvent("Accessibility $label -> no target in direction")
                }
            } catch (t: Throwable) {
                Log.w(TAG, "moveFocus($label) failed", t)
                BridgeState.recordEvent("Accessibility $label error: ${t.javaClass.simpleName}")
            }
        }
    }

    fun select() {
        mainHandler.post {
            try {
                val root = rootInActiveWindow
                if (root == null) {
                    BridgeState.recordEvent("Accessibility Select: no active window")
                    return@post
                }
                val current = findCurrentFocus(root) ?: findFirstFocusable(root)
                if (current == null) {
                    BridgeState.recordEvent("Accessibility Select -> no focused view")
                    return@post
                }

                var node: AccessibilityNodeInfo? = current
                var clicked = false
                while (node != null) {
                    if (node.isClickable && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                        clicked = true
                        break
                    }
                    node = node.parent
                }
                if (!clicked) {
                    clicked = current.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                }
                BridgeState.recordEvent("Accessibility Select -> ${if (clicked) "OK" else "not clickable"}")
            } catch (t: Throwable) {
                Log.w(TAG, "select() failed", t)
                BridgeState.recordEvent("Accessibility Select error: ${t.javaClass.simpleName}")
            }
        }
    }

    fun back() {
        mainHandler.post {
            val ok = performGlobalAction(GLOBAL_ACTION_BACK)
            BridgeState.recordEvent("Accessibility Back -> ${if (ok) "OK" else "failed"}")
        }
    }

    fun home() {
        mainHandler.post {
            val ok = performGlobalAction(GLOBAL_ACTION_HOME)
            BridgeState.recordEvent("Accessibility Home -> ${if (ok) "OK" else "failed"}")
        }
    }

    fun sleepIfSupported() {
        mainHandler.post {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val ok = performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
                BridgeState.recordEvent("Accessibility Sleep -> ${if (ok) "OK" else "unsupported"}")
            } else {
                BridgeState.recordEvent("Power Off requires Android 9+ or Sony IP Control")
            }
        }
    }

    private fun findCurrentFocus(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        return root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: root.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)
    }

    private fun findFirstFocusable(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < MAX_NODE_SCAN) {
            val node = queue.removeFirst()
            visited++
            if (node.isVisibleToUser && node.isFocusable && node.isEnabled) {
                return node
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }
        return null
    }

    companion object {
        private const val TAG = "TvRemoteA11yService"
        private const val MAX_NODE_SCAN = 200

        @Volatile
        var instance: TvRemoteAccessibilityService? = null
            private set

        fun isConnected(): Boolean = instance != null

        fun isEnabledInSettings(context: Context): Boolean {
            return try {
                val expected = ComponentName(context, TvRemoteAccessibilityService::class.java)
                    .flattenToString()
                val enabled = Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                ).orEmpty()
                enabled.split(':').any { it.equals(expected, ignoreCase = true) }
            } catch (_: Throwable) {
                false
            }
        }
    }
}
