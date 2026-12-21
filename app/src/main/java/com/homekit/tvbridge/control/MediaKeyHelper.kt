package com.homekit.tvbridge.control

import android.content.Context
import android.media.AudioManager
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import com.homekit.tvbridge.state.BridgeState

/**
 * Shared global media-key dispatcher using AudioManager.dispatchMediaKeyEvent.
 * Used directly in Universal Android TV mode and as a fallback for Play/Pause on Sony TVs.
 */
object MediaKeyHelper {
    private const val TAG = "MediaKeyHelper"

    fun dispatchMediaKey(context: Context, keyCode: Int, label: String): Boolean {
        return try {
            val audioManager = context.applicationContext
                .getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                ?: return false
            val eventTime = SystemClock.uptimeMillis()
            val down = KeyEvent(eventTime, eventTime, KeyEvent.ACTION_DOWN, keyCode, 0)
            val up = KeyEvent(eventTime, eventTime, KeyEvent.ACTION_UP, keyCode, 0)
            audioManager.dispatchMediaKeyEvent(down)
            audioManager.dispatchMediaKeyEvent(up)
            val msg = "MediaKey $label dispatched via AudioManager"
            Log.i(TAG, msg)
            BridgeState.recordEvent(msg)
            true
        } catch (t: Throwable) {
            val msg = "MediaKey $label failed: ${t.javaClass.simpleName}: ${t.message}"
            Log.w(TAG, msg, t)
            BridgeState.recordEvent(msg)
            false
        }
    }

    fun dispatchPlayPause(context: Context): Boolean =
        dispatchMediaKey(context, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, "KEYCODE_MEDIA_PLAY_PAUSE")
}
