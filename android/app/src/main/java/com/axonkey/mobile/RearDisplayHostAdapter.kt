package com.axonkey.mobile

import android.content.Context
import android.content.res.Configuration
import android.webkit.WebView
import androidx.core.view.WindowInsetsCompat

/**
 * Edition-isolated boundary between [MainActivity] and optional vendor rear-display support.
 *
 * - `standard` edition supplies a zero-overhead no-op implementation with no foreground service,
 *   no root shell probing, and no vendor window hooks.
 * - `xiaomiRear` edition supplies full Xiaomi rear-display integration (flip service, cutout &
 *   DPI calibration, MIUI subscreen flags, rear audio focus, and back-mic routing).
 */
interface RearDisplayHostAdapter {
    fun createWebView(context: Context): WebView = WebView(context)
    fun attachWebView(webView: WebView) = Unit
    fun onCreateComplete() = Unit
    fun onPageFinished() = Unit
    fun onDisplayChanged() = Unit
    fun onConfigurationChanged(newConfig: Configuration) = Unit
    fun onWindowFocusChanged(hasFocus: Boolean) = Unit
    fun onResume() = Unit

    /**
     * Called during [MainActivity.onPause].
     * Returns `true` when the Activity is actively transferring across displays so voice capture
     * and JS paused lifecycle notifications are preserved across the display move.
     */
    fun onPause(): Boolean = false
    fun onDestroy() = Unit

    fun onQrScannerOpenChanged(open: Boolean) = Unit
    fun onVoiceCapturingChanged(capturing: Boolean) = Unit

    fun isOnRearDisplay(): Boolean = false
    fun hasRearDisplay(): Boolean = false
    fun hasRootAccess(): Boolean = false
    fun consumePendingRearFlipEventId(): Long = 0L
    fun moveToRearDisplay(): Boolean = false
    fun moveToMainDisplay(): Boolean = false
    fun isFlipToRearEnabled(): Boolean = false
    fun setFlipToRearEnabled(enabled: Boolean) = Unit

    fun resolveKeepScreenOn(preferredMainKeepScreenOn: Boolean): Boolean = preferredMainKeepScreenOn
    fun resolveScreenOrientation(preferredMainOrientation: Int): Int = preferredMainOrientation

    /** Returns `true` if the adapter handled system bar visibility for the current display. */
    fun handleOrientationSystemBars(config: Configuration): Boolean = false

    /** Returns `true` if the adapter handled safe insets for the current display. */
    fun handleSafeInsets(windowInsets: WindowInsetsCompat): Boolean = false

    fun shouldPreferRearMic(): Boolean = false
}

interface RearDisplayHostCallbacks {
    fun emitJs(script: String)
    fun performHaptic(kind: String)
    fun isActivityResumed(): Boolean
    fun applyOrientationSystemBars(config: Configuration)
    fun resolvePreferredMainOrientation(): Int
    fun getPreferredMainKeepScreenOn(): Boolean
    fun updateLatestInsetsJs(script: String)
    fun requestApplyInsets()
    fun clearRootBottomPadding()
}
