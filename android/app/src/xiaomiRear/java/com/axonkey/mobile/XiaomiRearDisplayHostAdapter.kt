package com.axonkey.mobile

import android.content.Context
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Matrix
import android.graphics.Rect
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Parcel
import android.os.SystemClock
import android.view.MotionEvent
import android.view.WindowManager
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONObject

/**
 * Xiaomi HyperOS rear-display host implementation for the `xiaomiRear` edition.
 *
 * Isolates cross-DPI WebView touch calibration, rear cutout & gesture-strip safe metrics,
 * HyperOS `MIUI_FLAG_DISABLE_SUBSCREEN_DOUBLE_TAP`, transient exclusive rear audio focus,
 * and [RearDisplayController] lifecycle coordination away from [MainActivity].
 */
internal class XiaomiRearDisplayHostAdapter(
    private val activity: ComponentActivity,
    private val callbacks: RearDisplayHostCallbacks,
) : RearDisplayHostAdapter {

    private var webView: WebView? = null
    private var webViewCreatedDensity: Float = 1f
    private var wasOnRearDisplay: Boolean = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private val revealWebViewAfterTransitionRunnable = Runnable {
        if (!activity.isDestroyed) {
            webView?.alpha = 1f
        }
    }

    private var rearAudioFocusHeld: Boolean = false
    private var rearAudioFocusRequest: AudioFocusRequest? = null
    private var rearFocusEnteredAtMs: Long = 0L
    private var rearFocusReassertCount: Int = 0
    private val rearAudioFocusListener = AudioManager.OnAudioFocusChangeListener { change ->
        if (
            rearAudioFocusHeld &&
            (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) &&
            rearFocusReassertCount < 2 &&
            SystemClock.elapsedRealtime() - rearFocusEnteredAtMs < 800L
        ) {
            rearFocusReassertCount += 1
            mainHandler.removeCallbacks(reassertRearAudioFocusRunnable)
            mainHandler.postDelayed(reassertRearAudioFocusRunnable, 140L)
        }
    }
    private val reassertRearAudioFocusRunnable = Runnable {
        if (
            !activity.isDestroyed &&
            callbacks.isActivityResumed() &&
            rearDisplayController.isOnRearDisplay()
        ) {
            requestRearAudioFocusNow()
        }
    }

    private val rearDisplayController = RearDisplayController(
        activity = activity,
        onDisplayModeChanged = { isRear, displayId ->
            activity.runOnUiThread {
                if (!activity.isDestroyed) {
                    applyDisplayModeWindowConfig(isRear)
                    callbacks.emitJs(
                        "window.__axonkeyNativeOnDisplayModeChanged && window.__axonkeyNativeOnDisplayModeChanged($isRear, $displayId);"
                    )
                }
            }
        },
        onMoveFeedback = { ok, _, errorMessage ->
            if (ok) {
                callbacks.performHaptic("tap")
            } else if (!errorMessage.isNullOrBlank()) {
                callbacks.performHaptic("error")
                val quoted = JSONObject.quote(errorMessage)
                callbacks.emitJs("window.__axonkeyNativeOnError && window.__axonkeyNativeOnError($quoted);")
            }
        },
        onRootAccessChanged = { hasRoot ->
            activity.runOnUiThread {
                if (!activity.isDestroyed) {
                    callbacks.emitJs(
                        "window.__axonkeyNativeOnRootAccessChanged && window.__axonkeyNativeOnRootAccessChanged($hasRoot);"
                    )
                }
            }
        },
        onRearFlipTriggered = { eventId ->
            activity.runOnUiThread {
                if (!activity.isDestroyed) {
                    callbacks.emitJs(
                        "window.__axonkeyNativeOnRearFlipTriggered && window.__axonkeyNativeOnRearFlipTriggered($eventId);"
                    )
                }
            }
        },
        onFlipToRearEnabledChanged = { enabled ->
            activity.runOnUiThread {
                if (!activity.isDestroyed) {
                    callbacks.emitJs(
                        "window.__axonkeyNativeOnFlipToRearEnabledChanged && window.__axonkeyNativeOnFlipToRearEnabledChanged($enabled);"
                    )
                }
            }
        },
    )

    private val preparingMoveToMainCb: () -> Unit = {
        activity.runOnUiThread {
            if (!activity.isDestroyed && webView != null) {
                maskWebViewForMainTransition(180L)
                dispatchRearDisplayMetricsToWeb(false)
                callbacks.emitJs(
                    "window.__axonkeyNativeOnDisplayModeChanged && window.__axonkeyNativeOnDisplayModeChanged(false, 0);"
                )
            }
        }
    }

    init {
        RearFlipRuntime.onPreparingMoveToMain = preparingMoveToMainCb
    }

    override fun createWebView(context: Context): WebView {
        webViewCreatedDensity = activity.resources.displayMetrics.density.coerceAtLeast(1f)
        return object : WebView(context) {
            private val touchScaleMatrix = Matrix()

            override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
                // Chromium WebView keeps its creation-display raster density (e.g. 3.25x on 520dpi)
                // when moved to a lower-DPI rear display (e.g. 2.8125x on 450dpi), while its touch
                // hit-tester divides raw pointer coords by the current display density. Scale touch
                // coordinates by (currentDensity / createdDensity) so touch hits match painted pixels 1:1.
                val isRear = rearDisplayController.isOnRearDisplay()
                val curDensity = resources.displayMetrics.density.coerceAtLeast(1f)
                if (isRear && webViewCreatedDensity > curDensity + 0.01f) {
                    val ratio = curDensity / webViewCreatedDensity
                    val scaled = MotionEvent.obtain(ev)
                    return try {
                        touchScaleMatrix.setScale(ratio, ratio)
                        scaled.transform(touchScaleMatrix)
                        super.dispatchTouchEvent(scaled)
                    } finally {
                        scaled.recycle()
                    }
                }
                return super.dispatchTouchEvent(ev)
            }
        }
    }

    override fun attachWebView(webView: WebView) {
        this.webView = webView
        webView.addOnLayoutChangeListener { view, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            val w = right - left
            val h = bottom - top
            val sizeChanged = w != (oldRight - oldLeft) || h != (oldBottom - oldTop)
            val isRear = rearDisplayController.isOnRearDisplay()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                view.systemGestureExclusionRects = if (isRear && w > 0 && h > 0) {
                    listOf(Rect(0, 0, w, h))
                } else {
                    emptyList()
                }
            }
            if (sizeChanged && isRear) {
                dispatchRearDisplayMetricsToWeb(true)
            }
        }
    }

    override fun onCreateComplete() {
        applyMiuiDisableSubscreenDoubleTapFlag()
        applyDisplayModeWindowConfig(rearDisplayController.isOnRearDisplay())
    }

    override fun onPageFinished() {
        val isRear = rearDisplayController.isOnRearDisplay()
        val displayId = rearDisplayController.currentDisplayId()
        val flipEnabled = rearDisplayController.isFlipToRearEnabled()
        dispatchRearDisplayMetricsToWeb(isRear)
        callbacks.emitJs(
            "window.__axonkeyNativeOnDisplayModeChanged && window.__axonkeyNativeOnDisplayModeChanged($isRear, $displayId);"
        )
        callbacks.emitJs(
            "window.__axonkeyNativeOnFlipToRearEnabledChanged && window.__axonkeyNativeOnFlipToRearEnabledChanged($flipEnabled);"
        )
    }

    override fun onDisplayChanged() {
        rearDisplayController.syncCurrentDisplay()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        rearDisplayController.syncCurrentDisplay()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        if (hasFocus) {
            rearDisplayController.syncCurrentDisplay()
        }
    }

    override fun onResume() {
        rearDisplayController.onResume()
        syncRearAudioFocus(rearDisplayController.isOnRearDisplay())
    }

    override fun onPause(): Boolean {
        val transferring = rearDisplayController.isDisplayTransferring()
        rearDisplayController.onPause()
        // Always release rear audio focus on pause so dismissing behind SubScreenLauncher never
        // leaks focus; moving onto the rear display immediately re-acquires it in onResume().
        syncRearAudioFocus(false)
        return transferring
    }

    override fun onDestroy() {
        syncRearAudioFocus(false)
        mainHandler.removeCallbacks(reassertRearAudioFocusRunnable)
        mainHandler.removeCallbacks(revealWebViewAfterTransitionRunnable)
        if (RearFlipRuntime.onPreparingMoveToMain === preparingMoveToMainCb) {
            RearFlipRuntime.onPreparingMoveToMain = null
        }
        rearDisplayController.destroy()
        webView = null
    }

    override fun onQrScannerOpenChanged(open: Boolean) {
        RearFlipRuntime.qrScannerOpen = open
    }

    override fun onVoiceCapturingChanged(capturing: Boolean) {
        RearFlipRuntime.isVoiceCapturing = capturing
    }

    override fun isOnRearDisplay(): Boolean = rearDisplayController.isOnRearDisplay()

    override fun hasRearDisplay(): Boolean = rearDisplayController.hasRearDisplay()

    override fun hasRootAccess(): Boolean = rearDisplayController.hasRootAccess()

    override fun consumePendingRearFlipEventId(): Long =
        rearDisplayController.consumePendingRearFlipEventId()

    override fun moveToRearDisplay(): Boolean =
        rearDisplayController.moveToRearDisplay(automatic = false)

    override fun moveToMainDisplay(): Boolean =
        rearDisplayController.moveToMainDisplay(automatic = false)

    override fun isFlipToRearEnabled(): Boolean = rearDisplayController.isFlipToRearEnabled()

    override fun setFlipToRearEnabled(enabled: Boolean) {
        rearDisplayController.setFlipToRearEnabled(enabled)
    }

    override fun resolveKeepScreenOn(preferredMainKeepScreenOn: Boolean): Boolean =
        preferredMainKeepScreenOn || rearDisplayController.isOnRearDisplay()

    override fun resolveScreenOrientation(preferredMainOrientation: Int): Int =
        if (rearDisplayController.isOnRearDisplay()) {
            ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        } else {
            preferredMainOrientation
        }

    override fun handleOrientationSystemBars(config: Configuration): Boolean {
        if (!rearDisplayController.isOnRearDisplay()) return false
        WindowCompat.getInsetsController(activity.window, activity.window.decorView).apply {
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
        return true
    }

    override fun handleSafeInsets(windowInsets: WindowInsetsCompat): Boolean {
        if (!rearDisplayController.isOnRearDisplay()) return false
        dispatchRearDisplayMetricsToWeb(true)
        val script =
            "(function(){var r=document.documentElement.style;" +
                "r.setProperty('--ak-inset-top','0px');" +
                "r.setProperty('--ak-inset-right','0px');" +
                "r.setProperty('--ak-inset-bottom','0px');" +
                "r.setProperty('--ak-inset-left','0px');" +
                "r.setProperty('--ak-ime-bottom','0px');" +
                "window.__axonkeyNativeImeHeightCss=0;" +
                "window.dispatchEvent(new Event('axonkey-ime-change'));})();"
        callbacks.updateLatestInsetsJs(script)
        callbacks.emitJs(script)
        return true
    }

    override fun shouldPreferRearMic(): Boolean = RearFlipRuntime.isMainActivityOnRear

    private fun maskWebViewForMainTransition(revealDelayMs: Long) {
        val currentWebView = webView ?: return
        mainHandler.removeCallbacks(revealWebViewAfterTransitionRunnable)
        currentWebView.alpha = 0f
        mainHandler.postDelayed(revealWebViewAfterTransitionRunnable, revealDelayMs)
    }

    private fun applyDisplayModeWindowConfig(isRear: Boolean) {
        val leavingRearToMain = wasOnRearDisplay && !isRear
        wasOnRearDisplay = isRear

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            activity.setShowWhenLocked(false)
            activity.setTurnScreenOn(isRear)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // Prevent WindowManager from caching a 904x572 rear-display TaskSnapshot that would
            // flash as a small rear window when the task returns to display 0.
            activity.setRecentsScreenshotEnabled(!isRear)
        }
        if (isRear) {
            mainHandler.removeCallbacks(revealWebViewAfterTransitionRunnable)
            callbacks.clearRootBottomPadding()
            webView?.alpha = 1f
            activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            activity.window.attributes = activity.window.attributes.apply { preferredRefreshRate = 60f }
        } else {
            if (leavingRearToMain) {
                maskWebViewForMainTransition(110L)
            }
            activity.requestedOrientation = callbacks.resolvePreferredMainOrientation()
            activity.window.attributes = activity.window.attributes.apply { preferredRefreshRate = 0f }
            if (callbacks.getPreferredMainKeepScreenOn()) {
                activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } else {
                activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
        applyMiuiDisableSubscreenDoubleTapFlag()
        syncRearAudioFocus(isRear && callbacks.isActivityResumed())
        callbacks.applyOrientationSystemBars(activity.resources.configuration)
        dispatchRearDisplayMetricsToWeb(isRear)
        webView?.post {
            if (!activity.isDestroyed) {
                callbacks.applyOrientationSystemBars(activity.resources.configuration)
                dispatchRearDisplayMetricsToWeb(isRear)
                callbacks.requestApplyInsets()
                webView?.requestLayout()
            }
        }
    }

    private fun dispatchRearDisplayMetricsToWeb(isRear: Boolean) {
        if (!isRear) {
            callbacks.emitJs(
                "(function(){var r=document.documentElement.style;" +
                    "r.removeProperty('--ak-rear-w-px');r.removeProperty('--ak-rear-h-px');" +
                    "r.removeProperty('--ak-rear-cutout-left-px');r.removeProperty('--ak-rear-cutout-top-px');" +
                    "r.removeProperty('--ak-rear-cutout-right-px');r.removeProperty('--ak-rear-cutout-bottom-px');" +
                    "window.__axonkeyRearPhysicalMetrics=null;" +
                    "window.dispatchEvent(new Event('axonkey-rear-metrics'));" +
                    "})();"
            )
            return
        }

        val currentDisplay = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { activity.display }.getOrNull()
        } else {
            @Suppress("DEPRECATION")
            runCatching { activity.windowManager.defaultDisplay }.getOrNull()
        }
        val mode = currentDisplay?.mode
        val viewW = webView?.width?.takeIf { it > 0 } ?: 0
        val viewH = webView?.height?.takeIf { it > 0 } ?: 0
        val widthPx = viewW.takeIf { it > 0 }
            ?: (mode?.physicalWidth ?: 0).takeIf { it > 0 }
            ?: activity.resources.displayMetrics.widthPixels.coerceAtLeast(1)
        val heightPx = viewH.takeIf { it > 0 }
            ?: (mode?.physicalHeight ?: 0).takeIf { it > 0 }
            ?: activity.resources.displayMetrics.heightPixels.coerceAtLeast(1)
        val currentDensity = activity.resources.displayMetrics.density.coerceAtLeast(1f)
        // Chromium WebView retains its creation-display raster density when reparented across
        // different-DPI displays without recreating the Activity.
        val renderScale = maxOf(webViewCreatedDensity, currentDensity)
        var cutoutLeft = 0
        var cutoutTop = 0
        var cutoutRight = 0
        var cutoutBottom = 0
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val cutout = runCatching { currentDisplay?.cutout }.getOrNull()
            if (cutout != null) {
                cutoutLeft = cutout.safeInsetLeft
                cutoutTop = cutout.safeInsetTop
                cutoutRight = cutout.safeInsetRight
                cutoutBottom = cutout.safeInsetBottom
            }
        }

        // Keep modest safe margins on Xiaomi HyperOS subscreen so buttons stay clear of edge
        // swipe strips without creating oversized dead black zones around Delete / Send.
        val isXiaomiRear = XiaomiRearDisplayDetector.isXiaomiManufacturer() &&
            widthPx > heightPx && heightPx <= 720
        val gestureBottomPx = if (isXiaomiRear) 56 else 0
        val gestureRightPx = if (isXiaomiRear) 38 else 0

        val payload = JSONObject()
            .put("widthPx", widthPx)
            .put("heightPx", heightPx)
            .put("renderScale", renderScale.toDouble())
            .put("cutoutLeftPx", cutoutLeft)
            .put("cutoutTopPx", cutoutTop)
            .put("cutoutRightPx", cutoutRight)
            .put("cutoutBottomPx", cutoutBottom)
            .put("gestureBottomPx", gestureBottomPx)
            .put("gestureRightPx", gestureRightPx)
            .toString()

        callbacks.emitJs(
            "(function(){window.__axonkeyRearPhysicalMetrics=$payload;" +
                "window.dispatchEvent(new Event('axonkey-rear-metrics'));})();"
        )
    }

    /**
     * Disables Xiaomi HyperOS `MiuiSubscreenDoubleTapGesture` (double-tap rear display to sleep)
     * for this Activity window by setting `WindowManager.LayoutParams.miuiFlags |= 0x100`
     * (`MIUI_FLAG_DISABLE_SUBSCREEN_DOUBLE_TAP`). Strictly gated to Xiaomi devices while active
     * on the rear display, using a self-verifying Parcel round-trip.
     */
    private fun applyMiuiDisableSubscreenDoubleTapFlag() {
        if (!XiaomiRearDisplayDetector.isXiaomiManufacturer()) return
        val attrs = activity.window.attributes ?: return
        val parcel = Parcel.obtain()
        try {
            // Verify HyperOS LayoutParams parcel prefix first using sentinel values:
            // [0]=width [4]=height [8]=x [12]=y [16]=type [20]=flags
            // [24]=extraFlags [28]=miuiFlags [32]=miuiAlwaysDisplayInCutout
            // [36]=privateFlags [40]=softInputMode
            val probe = WindowManager.LayoutParams().apply {
                flags = 0x5A1B2C3D
                softInputMode = 0x4E5F6071
            }
            probe.writeToParcel(parcel, 0)
            val probeSize = parcel.dataSize()
            if (probeSize < 48) return
            parcel.setDataPosition(20)
            val probeFlags = parcel.readInt()
            parcel.setDataPosition(40)
            val probeSoftInput = parcel.readInt()
            if (probeFlags != 0x5A1B2C3D || probeSoftInput != 0x4E5F6071) return

            parcel.setDataSize(0)
            parcel.setDataPosition(0)
            attrs.writeToParcel(parcel, 0)
            val origSize = parcel.dataSize()
            if (origSize < 48) return
            parcel.setDataPosition(20)
            val actualFlags = parcel.readInt()
            parcel.setDataPosition(40)
            val actualSoftInput = parcel.readInt()
            if (actualFlags != attrs.flags || actualSoftInput != attrs.softInputMode) return

            parcel.setDataPosition(28)
            val currentMiuiFlags = parcel.readInt()
            val nextMiuiFlags = currentMiuiFlags or MIUI_FLAG_DISABLE_SUBSCREEN_DOUBLE_TAP
            if (nextMiuiFlags == currentMiuiFlags) return

            parcel.setDataPosition(28)
            parcel.writeInt(nextMiuiFlags)
            parcel.setDataSize(origSize)
            parcel.setDataPosition(0)
            val updated = WindowManager.LayoutParams.CREATOR.createFromParcel(parcel)
            activity.window.attributes = updated
        } catch (_: Exception) {
            // Changed ROM layout: safely ignore.
        } finally {
            parcel.recycle()
        }
    }

    private fun syncRearAudioFocus(active: Boolean) {
        if (active) {
            if (!rearAudioFocusHeld) {
                rearAudioFocusHeld = true
                rearFocusEnteredAtMs = SystemClock.elapsedRealtime()
                rearFocusReassertCount = 0
                requestRearAudioFocusNow()
                // Re-assert once after display transition settles in case the main-screen media
                // app briefly received onResume() and reclaimed audio focus.
                mainHandler.removeCallbacks(reassertRearAudioFocusRunnable)
                mainHandler.postDelayed(reassertRearAudioFocusRunnable, 180L)
            }
        } else {
            mainHandler.removeCallbacks(reassertRearAudioFocusRunnable)
            if (rearAudioFocusHeld) {
                rearAudioFocusHeld = false
                abandonRearAudioFocusNow()
            }
        }
    }

    private fun requestRearAudioFocusNow() {
        val am = activity.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        runCatching {
            val req = rearAudioFocusRequest ?: AudioFocusRequest.Builder(
                AudioManager.AUDIOFOCUS_GAIN
            )
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setOnAudioFocusChangeListener(rearAudioFocusListener, mainHandler)
                .build()
                .also { rearAudioFocusRequest = it }
            am.requestAudioFocus(req)
        }
    }

    private fun abandonRearAudioFocusNow() {
        val am = activity.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val req = rearAudioFocusRequest ?: return
        runCatching { am.abandonAudioFocusRequest(req) }
    }

    companion object {
        private const val MIUI_FLAG_DISABLE_SUBSCREEN_DOUBLE_TAP = 0x100
    }
}
