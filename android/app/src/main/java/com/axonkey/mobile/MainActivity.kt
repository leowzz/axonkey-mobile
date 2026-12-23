package com.axonkey.mobile

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Matrix
import android.hardware.display.DisplayManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Parcel
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.util.Base64
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.webkit.WebViewAssetLoader
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.net.Socket
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

class MainActivity : ComponentActivity() {
    private lateinit var rootContainer: FrameLayout
    private lateinit var webView: WebView

    private val arbiter = OutboundArbiter()
    private lateinit var gyroController: GyroController
    private lateinit var voiceController: VoiceCaptureController
    private lateinit var lanDiscoveryClient: LanDiscoveryClient
    private lateinit var appUpdateInstaller: AppUpdateInstaller
    private lateinit var tactileSoundPlayer: TactileSoundPlayer
    private lateinit var rearDisplayController: RearDisplayController
    private var displayManager: DisplayManager? = null
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallbackRegistered = false
    @Volatile
    private var lastNetworkHandle: Long? = null
    private val notifyNetworkChangedRunnable = Runnable {
        if (!isDestroyed && isActivityResumed) {
            emitJs("window.__axonkeyNativeOnNetworkChanged && window.__axonkeyNativeOnNetworkChanged();")
        }
    }
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val handle = network.networkHandle
            val prev = lastNetworkHandle
            lastNetworkHandle = handle
            if (prev != null && prev != handle) {
                mainHandler.removeCallbacks(notifyNetworkChangedRunnable)
                mainHandler.postDelayed(notifyNetworkChangedRunnable, 350L)
            }
        }
    }

    private val volumeLock = Any()
    private val pinnedClientLock = Any()
    private val baseWssClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()
    }
    private val pinnedWssClients = HashMap<String, OkHttpClient>()
    private var isActivityResumed: Boolean = false
    private var volumeCaptureActive: Boolean = false
    private var volumeCaptureMode: String = "off"
    private var heldVolUp: Boolean = false
    private var heldVolDown: Boolean = false
    private var preferredMainOrientationMode: String = "portrait"
    private var preferredMainKeepScreenOn: Boolean = false
    private var webViewCreatedDensity: Float = 1f
    private var wasOnRearDisplay: Boolean = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val revealWebViewAfterTransitionRunnable = Runnable {
        if (!isDestroyed && ::webView.isInitialized) {
            webView.alpha = 1f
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
            !isDestroyed &&
            isActivityResumed &&
            ::rearDisplayController.isInitialized &&
            rearDisplayController.isOnRearDisplay()
        ) {
            requestRearAudioFocusNow()
        }
    }
    @Volatile
    private var qrScannerOpen: Boolean = false
    @Volatile
    private var latestInsetsJs: String = ""

    private val webBackCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            emitJs("window.__axonkeyNativeOnBack && window.__axonkeyNativeOnBack();")
        }
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit

        override fun onDisplayRemoved(displayId: Int) = Unit

        override fun onDisplayChanged(displayId: Int) {
            if (::gyroController.isInitialized) {
                gyroController.setDisplayRotation(currentDisplayRotation())
            }
            if (::rearDisplayController.isInitialized) {
                rearDisplayController.syncCurrentDisplay()
            }
        }
    }

    private val qrScanLauncher = registerForActivityResult(ScanContract()) { result ->
        qrScannerOpen = false
        RearFlipRuntime.qrScannerOpen = false
        val raw = result.contents
        if (!raw.isNullOrBlank()) {
            val quoted = JSONObject.quote(raw)
            emitJs("window.__axonkeyNativeOnQrScanned && window.__axonkeyNativeOnQrScanned($quoted);")
        }
    }

    private val audioPermLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (!granted) {
                performHaptic("error")
                emitJs("window.__axonkeyNativeOnError && window.__axonkeyNativeOnError('需要麦克风权限才能发送语音');")
            }
        }

    private val unknownSourcesLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || packageManager.canRequestPackageInstalls()) {
                if (::appUpdateInstaller.isInitialized) {
                    appUpdateInstaller.installPendingApk()
                }
            }
        }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        gyroController = GyroController(
            context = this,
            arbiter = arbiter,
            onGyroStateChanged = { state ->
                val quoted = JSONObject.quote(state)
                emitJs("window.__axonkeyNativeOnGyroState && window.__axonkeyNativeOnGyroState($quoted);")
            },
            onRecenterHaptic = {
                performHaptic("recenter")
            }
        )
        gyroController.setDisplayRotation(currentDisplayRotation())

        displayManager = (getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager)?.also { dm ->
            dm.registerDisplayListener(displayListener, null)
        }
        connectivityManager = (getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager)?.also { cm ->
            runCatching {
                cm.registerDefaultNetworkCallback(networkCallback)
                networkCallbackRegistered = true
            }
        }

        voiceController = VoiceCaptureController(
            context = this,
            arbiter = arbiter,
            onRequestRecordPermission = {
                runOnUiThread {
                    if (!isDestroyed) {
                        audioPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    }
                }
            },
            onVoiceLevel = { level ->
                RearFlipRuntime.isVoiceCapturing = voiceController.isCapturing()
                val formatted = String.format(Locale.US, "%.4f", level.coerceIn(0.0, 1.0))
                emitJs("window.__axonkeyNativeOnVoiceLevel && window.__axonkeyNativeOnVoiceLevel($formatted);")
            },
            onVoiceAborted = { reason ->
                RearFlipRuntime.isVoiceCapturing = false
                val quoted = JSONObject.quote(reason)
                emitJs("window.__axonkeyNativeOnVoiceAborted && window.__axonkeyNativeOnVoiceAborted($quoted);")
            }
        )

        lanDiscoveryClient = LanDiscoveryClient(
            context = this,
            onHostsDiscovered = { jsonArrayString ->
                val quoted = JSONObject.quote(jsonArrayString)
                emitJs("window.__axonkeyNativeOnHostsDiscovered && window.__axonkeyNativeOnHostsDiscovered($quoted);")
            }
        )

        tactileSoundPlayer = TactileSoundPlayer(this)

        rearDisplayController = RearDisplayController(
            activity = this,
            onDisplayModeChanged = { isRear, displayId ->
                runOnUiThread {
                    if (!isDestroyed) {
                        applyDisplayModeWindowConfig(isRear)
                        emitJs("window.__axonkeyNativeOnDisplayModeChanged && window.__axonkeyNativeOnDisplayModeChanged($isRear, $displayId);")
                    }
                }
            },
            onMoveFeedback = { ok, _, errorMessage ->
                if (ok) {
                    performHaptic("tap")
                } else if (!errorMessage.isNullOrBlank()) {
                    performHaptic("error")
                    val quoted = JSONObject.quote(errorMessage)
                    emitJs("window.__axonkeyNativeOnError && window.__axonkeyNativeOnError($quoted);")
                }
            },
            onRootAccessChanged = { hasRoot ->
                runOnUiThread {
                    if (!isDestroyed) {
                        emitJs("window.__axonkeyNativeOnRootAccessChanged && window.__axonkeyNativeOnRootAccessChanged($hasRoot);")
                    }
                }
            },
            onRearFlipTriggered = { eventId ->
                runOnUiThread {
                    if (!isDestroyed) {
                        emitJs("window.__axonkeyNativeOnRearFlipTriggered && window.__axonkeyNativeOnRearFlipTriggered($eventId);")
                    }
                }
            }
        )
        RearFlipRuntime.onPreparingMoveToMain = {
            runOnUiThread {
                if (!isDestroyed && ::webView.isInitialized) {
                    maskWebViewForMainTransition(180L)
                    dispatchRearDisplayMetricsToWeb(false)
                    emitJs("window.__axonkeyNativeOnDisplayModeChanged && window.__axonkeyNativeOnDisplayModeChanged(false, 0);")
                }
            }
        }

        appUpdateInstaller = AppUpdateInstaller(
            context = this,
            onUpdateRelease = { jsonString ->
                val quoted = JSONObject.quote(jsonString)
                emitJs("window.__axonkeyNativeOnUpdateRelease && window.__axonkeyNativeOnUpdateRelease($quoted);")
            },
            onUpdateProgress = { jsonString ->
                val quoted = JSONObject.quote(jsonString)
                emitJs("window.__axonkeyNativeOnUpdateProgress && window.__axonkeyNativeOnUpdateProgress($quoted);")
            },
            onRequestInstallPermission = {
                runOnUiThread {
                    if (!isDestroyed) {
                        try {
                            val settingsIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                Intent(
                                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                    Uri.parse("package:$packageName")
                                )
                            } else {
                                Intent(Settings.ACTION_SECURITY_SETTINGS)
                            }
                            unknownSourcesLauncher.launch(settingsIntent)
                        } catch (_: Exception) {
                            try {
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                    unknownSourcesLauncher.launch(
                                        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
                                    )
                                }
                            } catch (_: Exception) {
                            }
                        }
                    }
                }
            }
        )

        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        webViewCreatedDensity = resources.displayMetrics.density.coerceAtLeast(1f)
        webView = object : WebView(this) {
            private val touchScaleMatrix = Matrix()

            override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
                // Chromium WebView keeps its creation-display raster density (e.g. 3.25x on 520dpi)
                // when moved to a lower-DPI rear display (e.g. 2.8125x on 450dpi), while its touch
                // hit-tester divides raw pointer coords by the current display density. Scale touch
                // coordinates by (currentDensity / createdDensity) so touch hits match painted pixels 1:1.
                val isRear =
                    ::rearDisplayController.isInitialized && rearDisplayController.isOnRearDisplay()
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
        }.apply {
            importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_YES
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            overScrollMode = WebView.OVER_SCROLL_NEVER
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView,
                    request: WebResourceRequest
                ): WebResourceResponse? = assetLoader.shouldInterceptRequest(request.url)

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    val script = latestInsetsJs
                    if (script.isNotEmpty()) {
                        emitJs(script)
                    }
                    if (::rearDisplayController.isInitialized) {
                        val isRear = rearDisplayController.isOnRearDisplay()
                        val displayId = rearDisplayController.currentDisplayId()
                        dispatchRearDisplayMetricsToWeb(isRear)
                        emitJs("window.__axonkeyNativeOnDisplayModeChanged && window.__axonkeyNativeOnDisplayModeChanged($isRear, $displayId);")
                    }
                }
            }
            addJavascriptInterface(AxonkeyNativeBridge(), "AxonkeyNative")
        }

        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        rootContainer = FrameLayout(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            addView(
                webView,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
        }
        setContentView(rootContainer)
        webView.addOnLayoutChangeListener { view, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            val w = right - left
            val h = bottom - top
            val sizeChanged = w != (oldRight - oldLeft) || h != (oldBottom - oldTop)
            val isRear = ::rearDisplayController.isInitialized && rearDisplayController.isOnRearDisplay()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                view.systemGestureExclusionRects = if (isRear && w > 0 && h > 0) {
                    listOf(android.graphics.Rect(0, 0, w, h))
                } else {
                    emptyList()
                }
            }
            if (sizeChanged && isRear) {
                dispatchRearDisplayMetricsToWeb(true)
            }
        }
        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { view, windowInsets ->
            val isRear = ::rearDisplayController.isInitialized && rearDisplayController.isOnRearDisplay()
            // Edge-to-edge (decorFitsSystemWindows=false / targetSdk 35) disables legacy adjustResize
            // on the content view, so apply IME bottom inset on the WebView container explicitly.
            val imeBottomPx = if (isRear) {
                0
            } else {
                windowInsets.getInsets(WindowInsetsCompat.Type.ime()).bottom.coerceAtLeast(0)
            }
            if (view.paddingBottom != imeBottomPx) {
                view.setPadding(0, 0, 0, imeBottomPx)
            }
            dispatchSafeInsetsToWeb(windowInsets, imeBottomPx)
            WindowInsetsCompat.CONSUMED
        }
        onBackPressedDispatcher.addCallback(this, webBackCallback)
        applyWindowSystemBarTheme(resolveSystemNightMode(resources.configuration))
        applyMiuiDisableSubscreenDoubleTapFlag()
        applyDisplayModeWindowConfig(rearDisplayController.isOnRearDisplay())
        webView.loadUrl("https://appassets.androidplatform.net/assets/web/index.html")
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::rearDisplayController.isInitialized) {
            rearDisplayController.syncCurrentDisplay()
        }
        applyOrientationSystemBars(newConfig)
        if (::rootContainer.isInitialized) {
            ViewCompat.requestApplyInsets(rootContainer)
        }
        if (::gyroController.isInitialized) {
            gyroController.setDisplayRotation(currentDisplayRotation())
        }
        val isDark = resolveSystemNightMode(newConfig)
        emitJs("window.__axonkeyNativeOnSystemDarkChanged && window.__axonkeyNativeOnSystemDarkChanged($isDark);")
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            if (::rearDisplayController.isInitialized) {
                rearDisplayController.syncCurrentDisplay()
            }
            applyOrientationSystemBars(resources.configuration)
            if (::webView.isInitialized) {
                ViewCompat.requestApplyInsets(webView)
            }
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val keyCode = event.keyCode
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            val isUpKey = keyCode == KeyEvent.KEYCODE_VOLUME_UP
            val keyName = if (isUpKey) "up" else "down"

            var intercepted = false
            var emitAction: String? = null
            var triggerClickPulse = false

            synchronized(volumeLock) {
                if (isActivityResumed && volumeCaptureActive && volumeCaptureMode != "off") {
                    intercepted = true
                    when (volumeCaptureMode) {
                        "lr", "rl" -> {
                            when (event.action) {
                                KeyEvent.ACTION_DOWN -> {
                                    val alreadyHeld = if (isUpKey) heldVolUp else heldVolDown
                                    if (event.repeatCount == 0 && !alreadyHeld) {
                                        if (isUpKey) heldVolUp = true else heldVolDown = true
                                        triggerClickPulse = true
                                        emitAction = "down"
                                    }
                                }
                                KeyEvent.ACTION_UP -> {
                                    val wasHeld = if (isUpKey) heldVolUp else heldVolDown
                                    if (isUpKey) heldVolUp = false else heldVolDown = false
                                    if (wasHeld) {
                                        emitAction = "up"
                                    }
                                }
                            }
                        }
                        "scroll" -> {
                            when (event.action) {
                                KeyEvent.ACTION_DOWN -> {
                                    if (event.repeatCount == 0) {
                                        if (isUpKey) heldVolUp = true else heldVolDown = true
                                        emitAction = "down"
                                    } else {
                                        emitAction = "repeat"
                                    }
                                }
                                KeyEvent.ACTION_UP -> {
                                    val wasHeld = if (isUpKey) heldVolUp else heldVolDown
                                    if (isUpKey) heldVolUp = false else heldVolDown = false
                                    if (wasHeld) {
                                        emitAction = "up"
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (intercepted) {
                if (triggerClickPulse && ::gyroController.isInitialized) {
                    gyroController.notifyClickPulse()
                }
                emitAction?.let { action ->
                    emitVolumeKeyEvent(keyName, action)
                }
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun emitVolumeKeyEvent(keyName: String, action: String) {
        val quotedKey = JSONObject.quote(keyName)
        val quotedAction = JSONObject.quote(action)
        emitJs("window.__axonkeyNativeOnVolumeKey && window.__axonkeyNativeOnVolumeKey($quotedKey, $quotedAction);")
    }

    private fun currentDisplayRotation(): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                display?.rotation?.let { return it }
            } catch (_: Exception) {
            }
        }
        return try {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay?.rotation ?: Surface.ROTATION_0
        } catch (_: Exception) {
            Surface.ROTATION_0
        }
    }

    private fun resolveSystemNightMode(config: Configuration): Boolean {
        return (config.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    }

    @Suppress("DEPRECATION")
    private fun applyWindowSystemBarTheme(isDark: Boolean) {
        val seamlessBg = if (isDark) Color.parseColor("#141518") else Color.parseColor("#f2f2f6")

        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isStatusBarContrastEnforced = false
            window.isNavigationBarContrastEnforced = false
        }
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !isDark
            isAppearanceLightNavigationBars = !isDark
        }
        window.decorView.setBackgroundColor(seamlessBg)
        if (::rootContainer.isInitialized) {
            rootContainer.setBackgroundColor(seamlessBg)
        }
        if (::webView.isInitialized) {
            webView.setBackgroundColor(seamlessBg)
        }
    }

    private fun maskWebViewForMainTransition(revealDelayMs: Long) {
        if (!::webView.isInitialized) return
        mainHandler.removeCallbacks(revealWebViewAfterTransitionRunnable)
        webView.alpha = 0f
        mainHandler.postDelayed(revealWebViewAfterTransitionRunnable, revealDelayMs)
    }

    private fun applyDisplayModeWindowConfig(isRear: Boolean) {
        val leavingRearToMain = wasOnRearDisplay && !isRear
        wasOnRearDisplay = isRear

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(false)
            setTurnScreenOn(isRear)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // Prevent WindowManager from caching a 904x572 rear-display TaskSnapshot that would
            // flash as a small rear window when the task returns to display 0.
            setRecentsScreenshotEnabled(!isRear)
        }
        if (isRear) {
            mainHandler.removeCallbacks(revealWebViewAfterTransitionRunnable)
            if (::rootContainer.isInitialized && rootContainer.paddingBottom != 0) {
                rootContainer.setPadding(0, 0, 0, 0)
            }
            if (::webView.isInitialized) {
                webView.alpha = 1f
            }
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            window.attributes = window.attributes.apply { preferredRefreshRate = 60f }
        } else {
            if (leavingRearToMain) {
                maskWebViewForMainTransition(110L)
            }
            requestedOrientation = resolveRequestedOrientation(preferredMainOrientationMode)
            window.attributes = window.attributes.apply { preferredRefreshRate = 0f }
            if (preferredMainKeepScreenOn) {
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
        applyMiuiDisableSubscreenDoubleTapFlag()
        syncRearAudioFocus(isRear && isActivityResumed)
        applyOrientationSystemBars(resources.configuration)
        dispatchRearDisplayMetricsToWeb(isRear)
        if (::webView.isInitialized) {
            webView.post {
                if (!isDestroyed) {
                    applyOrientationSystemBars(resources.configuration)
                    dispatchRearDisplayMetricsToWeb(isRear)
                    if (::rootContainer.isInitialized) {
                        ViewCompat.requestApplyInsets(rootContainer)
                    }
                    webView.requestLayout()
                }
            }
        }
    }

    private fun dispatchRearDisplayMetricsToWeb(isRear: Boolean) {
        if (!isRear) {
            emitJs(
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
            runCatching { display }.getOrNull()
        } else {
            @Suppress("DEPRECATION")
            runCatching { windowManager.defaultDisplay }.getOrNull()
        }
        val mode = currentDisplay?.mode
        val viewW = if (::webView.isInitialized && webView.width > 0) webView.width else 0
        val viewH = if (::webView.isInitialized && webView.height > 0) webView.height else 0
        val widthPx = viewW.takeIf { it > 0 }
            ?: (mode?.physicalWidth ?: 0).takeIf { it > 0 }
            ?: resources.displayMetrics.widthPixels.coerceAtLeast(1)
        val heightPx = viewH.takeIf { it > 0 }
            ?: (mode?.physicalHeight ?: 0).takeIf { it > 0 }
            ?: resources.displayMetrics.heightPixels.coerceAtLeast(1)
        val currentDensity = resources.displayMetrics.density.coerceAtLeast(1f)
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
        val isXiaomiRear = Build.MANUFACTURER.equals("Xiaomi", ignoreCase = true) &&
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

        emitJs(
            "(function(){window.__axonkeyRearPhysicalMetrics=$payload;" +
                "window.dispatchEvent(new Event('axonkey-rear-metrics'));})();"
        )
    }

    /**
     * Disables Xiaomi HyperOS `MiuiSubscreenDoubleTapGesture` (double-tap rear display to sleep)
     * for this Activity window by setting `WindowManager.LayoutParams.miuiFlags |= 0x100`
     * (`MIUI_FLAG_DISABLE_SUBSCREEN_DOUBLE_TAP`). Uses a self-verifying Parcel round-trip so no
     * hidden-API reflection is needed and non-Xiaomi devices cleanly no-op.
     */
    private fun applyMiuiDisableSubscreenDoubleTapFlag() {
        val attrs = window.attributes ?: return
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
            window.attributes = updated
        } catch (_: Exception) {
            // Non-Xiaomi or changed ROM layout: safely ignore.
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
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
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
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val req = rearAudioFocusRequest ?: return
        runCatching { am.abandonAudioFocusRequest(req) }
    }

    private fun resolveRequestedOrientation(mode: String): Int {
        return when (mode) {
            "landscape" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            "system" -> ActivityInfo.SCREEN_ORIENTATION_FULL_USER
            else -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
    }

    private fun applyOrientationSystemBars(config: Configuration = resources.configuration) {
        val isRear = ::rearDisplayController.isInitialized && rearDisplayController.isOnRearDisplay()
        val isLandscape = config.orientation == Configuration.ORIENTATION_LANDSCAPE
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            if (isRear) {
                hide(WindowInsetsCompat.Type.systemBars())
            } else if (isLandscape) {
                hide(WindowInsetsCompat.Type.statusBars())
                show(WindowInsetsCompat.Type.navigationBars())
            } else {
                show(WindowInsetsCompat.Type.systemBars())
            }
        }
    }

    private fun dispatchSafeInsetsToWeb(windowInsets: WindowInsetsCompat, imeBottomPx: Int) {
        val isRear = ::rearDisplayController.isInitialized && rearDisplayController.isOnRearDisplay()
        if (isRear) {
            // On the rear display, ignore stale primary-screen status/nav bar insets and
            // deliver exact physical display + cutout metrics instead.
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
            latestInsetsJs = script
            emitJs(script)
            return
        }

        val density = resources.displayMetrics.density.coerceAtLeast(1f)
        val mask = WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
        val vis = windowInsets.getInsets(mask)
        val effectiveBottomPx = (vis.bottom - imeBottomPx).coerceAtLeast(0)
        val topCss = String.format(Locale.US, "%.1fpx", vis.top / density)
        val rightCss = String.format(Locale.US, "%.1fpx", vis.right / density)
        val bottomCss = String.format(Locale.US, "%.1fpx", effectiveBottomPx / density)
        val leftCss = String.format(Locale.US, "%.1fpx", vis.left / density)
        val imeCssNum = String.format(Locale.US, "%.1f", imeBottomPx / density)
        val script = buildString {
            append("(function(){var r=document.documentElement.style;")
            append("r.setProperty('--ak-inset-top','$topCss');")
            append("r.setProperty('--ak-inset-right','$rightCss');")
            append("r.setProperty('--ak-inset-bottom','$bottomCss');")
            append("r.setProperty('--ak-inset-left','$leftCss');")
            append("r.setProperty('--ak-ime-bottom','${imeCssNum}px');")
            append("window.__axonkeyNativeImeHeightCss=$imeCssNum;")
            append("window.dispatchEvent(new Event('axonkey-ime-change'));")
            append("})();")
        }
        latestInsetsJs = script
        emitJs(script)
    }

    override fun onPause() {
        var releaseUp = false
        var releaseDown = false
        synchronized(volumeLock) {
            isActivityResumed = false
            releaseUp = heldVolUp
            releaseDown = heldVolDown
            heldVolUp = false
            heldVolDown = false
        }
        if (releaseUp) emitVolumeKeyEvent("up", "up")
        if (releaseDown) emitVolumeKeyEvent("down", "up")

        super.onPause()
        arbiter.discardPendingPointerDelta()
        gyroController.onPause()
        val transferring =
            ::rearDisplayController.isInitialized && rearDisplayController.isDisplayTransferring()
        if (::rearDisplayController.isInitialized) {
            rearDisplayController.onPause()
        }
        // Always release rear audio focus on pause so dismissing behind SubScreenLauncher never
        // leaks focus; moving onto the rear display immediately re-acquires it in onResume().
        syncRearAudioFocus(false)
        if (!transferring) {
            voiceController.onPause()
            emitJs("window.__axonkeyNativeOnLifecycle && window.__axonkeyNativeOnLifecycle('paused');")
        }
    }

    override fun onResume() {
        super.onResume()
        synchronized(volumeLock) {
            isActivityResumed = true
        }
        if (::rearDisplayController.isInitialized) {
            rearDisplayController.onResume()
            syncRearAudioFocus(rearDisplayController.isOnRearDisplay())
        }
        applyOrientationSystemBars(resources.configuration)
        if (::rootContainer.isInitialized) {
            ViewCompat.requestApplyInsets(rootContainer)
        }
        gyroController.setDisplayRotation(currentDisplayRotation())
        gyroController.onResume()
        emitJs("window.__axonkeyNativeOnLifecycle && window.__axonkeyNativeOnLifecycle('resumed');")
    }

    override fun onDestroy() {
        syncRearAudioFocus(false)
        mainHandler.removeCallbacks(reassertRearAudioFocusRunnable)
        mainHandler.removeCallbacks(revealWebViewAfterTransitionRunnable)
        mainHandler.removeCallbacks(notifyNetworkChangedRunnable)
        RearFlipRuntime.onPreparingMoveToMain = null
        if (networkCallbackRegistered) {
            networkCallbackRegistered = false
            runCatching { connectivityManager?.unregisterNetworkCallback(networkCallback) }
        }
        connectivityManager = null
        displayManager?.unregisterDisplayListener(displayListener)
        displayManager = null
        if (::rearDisplayController.isInitialized) {
            rearDisplayController.destroy()
        }
        voiceController.onSocketClosedOrFailed()
        gyroController.destroy()
        lanDiscoveryClient.shutdown()
        if (::appUpdateInstaller.isInitialized) {
            appUpdateInstaller.shutdown()
        }
        if (::tactileSoundPlayer.isInitialized) {
            tactileSoundPlayer.release()
        }
        arbiter.shutdown()
        synchronized(pinnedClientLock) {
            if (pinnedWssClients.isNotEmpty()) {
                pinnedWssClients.clear()
                baseWssClient.connectionPool.evictAll()
                baseWssClient.dispatcher.executorService.shutdown()
            }
        }
        super.onDestroy()
    }

    private fun emitJs(script: String) {
        runOnUiThread {
            if (!isDestroyed && ::webView.isInitialized) {
                webView.evaluateJavascript(script, null)
            }
        }
    }

    private fun resolveVibrator(): Vibrator? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun performHaptic(kind: String) {
        val vibrator = resolveVibrator() ?: return
        if (!vibrator.hasVibrator()) return

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val composed = buildPrimitiveEffectApi30(vibrator, kind)
                if (composed != null) {
                    vibrator.vibrate(composed)
                    return
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                when (kind) {
                    "tap", "detent" -> {
                        vibrator.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK))
                        return
                    }
                    "confirm" -> {
                        vibrator.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK))
                        return
                    }
                    "heavy" -> {
                        vibrator.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_HEAVY_CLICK))
                        return
                    }
                    "recenter" -> {
                        vibrator.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_DOUBLE_CLICK))
                        return
                    }
                }
            }

            val effect = when (kind) {
                "tap" -> VibrationEffect.createOneShot(9L, 120)
                "confirm" -> VibrationEffect.createOneShot(14L, 190)
                "heavy" -> VibrationEffect.createOneShot(22L, 255)
                "voiceStart" -> VibrationEffect.createWaveform(
                    longArrayOf(0L, 10L, 20L, 16L),
                    intArrayOf(0, 130, 0, 235),
                    -1
                )
                "voiceStop" -> VibrationEffect.createWaveform(
                    longArrayOf(0L, 13L, 16L, 8L),
                    intArrayOf(0, 195, 0, 110),
                    -1
                )
                "recenter" -> VibrationEffect.createWaveform(
                    longArrayOf(0L, 11L, 32L, 15L),
                    intArrayOf(0, 180, 0, 255),
                    -1
                )
                "error" -> VibrationEffect.createWaveform(
                    longArrayOf(0L, 24L, 38L, 28L),
                    intArrayOf(0, 255, 0, 225),
                    -1
                )
                else -> VibrationEffect.createOneShot(10L, VibrationEffect.DEFAULT_AMPLITUDE)
            }
            vibrator.vibrate(effect)
        } catch (_: Exception) {
        }
    }

    private fun buildPrimitiveEffectApi30(vibrator: Vibrator, kind: String): VibrationEffect? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val canClick = vibrator.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_CLICK)
        val canTick = vibrator.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_TICK)
        if (!canClick && !canTick) return null

        val comp = VibrationEffect.startComposition()
        return when (kind) {
            "detent" -> if (canTick) {
                comp.addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, 0.42f).compose()
            } else null
            "tap" -> if (canTick) {
                comp.addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, 0.65f).compose()
            } else null
            "confirm" -> if (canClick) {
                comp.addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 0.85f).compose()
            } else null
            "heavy" -> if (canClick) {
                comp.addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 1.0f).compose()
            } else null
            "voiceStart" -> if (canTick && canClick) {
                comp.addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, 0.50f)
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 0.92f, 18)
                    .compose()
            } else null
            "voiceStop" -> if (canTick && canClick) {
                comp.addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 0.75f)
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, 0.45f, 16)
                    .compose()
            } else null
            "recenter" -> if (canClick) {
                comp.addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 0.70f)
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 1.0f, 34)
                    .compose()
            } else null
            else -> null
        }
    }

    private fun buildPinnedClient(hostId: String, caCertDerB64: String): OkHttpClient {
        val cacheKey = "$hostId:$caCertDerB64"
        synchronized(pinnedClientLock) {
            pinnedWssClients[cacheKey]?.let { return it }
        }

        val derBytes = Base64.decode(caCertDerB64, Base64.DEFAULT)
        val cf = CertificateFactory.getInstance("X.509")
        val caCert = cf.generateCertificate(ByteArrayInputStream(derBytes))

        val keyStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setCertificateEntry("axonkey-ca-$hostId", caCert)
        }
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(keyStore)
        }
        val trustManager = tmf.trustManagers.first { it is X509TrustManager } as X509TrustManager
        val sslContext = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf(trustManager), null)
        }

        val lowLatencySslFactory = TcpNoDelaySslSocketFactory(sslContext.socketFactory)

        val built = baseWssClient.newBuilder()
            .sslSocketFactory(lowLatencySslFactory, trustManager)
            .hostnameVerifier { _, session ->
                session.peerCertificates.isNotEmpty()
            }
            .build()

        synchronized(pinnedClientLock) {
            if (pinnedWssClients.size >= 8) {
                pinnedWssClients.clear()
            }
            return pinnedWssClients.getOrPut(cacheKey) { built }
        }
    }

    inner class AxonkeyNativeBridge {
        private val prefs = getSharedPreferences("axonkey_mobile_creds", Context.MODE_PRIVATE)

        @JavascriptInterface
        fun haptic(kind: String) {
            performHaptic(kind)
        }

        @JavascriptInterface
        fun playClickSound(kind: String) {
            if (!isActivityResumed) return
            if (::voiceController.isInitialized && voiceController.isCapturing()) return
            if (::tactileSoundPlayer.isInitialized) {
                tactileSoundPlayer.play(kind)
            }
        }

        @JavascriptInterface
        fun getDefaultDeviceName(): String {
            val manufacturer = (Build.MANUFACTURER ?: "").trim()
            val model = (Build.MODEL ?: "").trim()
            val combined = when {
                model.isEmpty() -> "Android 遥控器"
                manufacturer.isEmpty() || model.startsWith(manufacturer, ignoreCase = true) -> model
                else -> "${manufacturer.replaceFirstChar { it.uppercase() }} $model"
            }
            return combined.take(48)
        }

        @JavascriptInterface
        fun setKeepScreenOn(enabled: Boolean) {
            runOnUiThread {
                preferredMainKeepScreenOn = enabled
                val isRear =
                    ::rearDisplayController.isInitialized && rearDisplayController.isOnRearDisplay()
                if (enabled || isRear) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }
        }

        @JavascriptInterface
        fun isSystemDarkMode(): Boolean = resolveSystemNightMode(resources.configuration)

        @JavascriptInterface
        fun setSystemBarTheme(isDark: Boolean) {
            runOnUiThread {
                if (!isDestroyed) {
                    applyWindowSystemBarTheme(isDark)
                }
            }
        }

        @JavascriptInterface
        fun setBackInterceptEnabled(enabled: Boolean) {
            runOnUiThread {
                if (!isDestroyed) {
                    webBackCallback.isEnabled = enabled
                }
            }
        }

        @JavascriptInterface
        fun openQrScanner() {
            runOnUiThread {
                qrScannerOpen = true
                RearFlipRuntime.qrScannerOpen = true
                val options = ScanOptions().apply {
                    setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                    setPrompt("扫描桌面端 Axonkey 配对二维码")
                    setBeepEnabled(false)
                    setOrientationLocked(true)
                    setBarcodeImageEnabled(false)
                }
                qrScanLauncher.launch(options)
            }
        }

        @JavascriptInterface
        fun startAudioCapture(): Boolean = voiceController.startLegacyCapture()

        @JavascriptInterface
        fun stopAudioCapture() {
            voiceController.stopLegacyCapture()
        }

        @JavascriptInterface
        fun connectWss(url: String, hostId: String, caCertDerB64: String, subprotocol: String) {
            voiceController.onSocketClosedOrFailed()
            gyroController.onAuthChanged(false)
            val prevSocket = arbiter.prepareNewConnection()
            prevSocket?.close(1000, "reconnect")

            try {
                val client = buildPinnedClient(hostId, caCertDerB64)
                val req = Request.Builder()
                    .url(url)
                    .header("Sec-WebSocket-Protocol", subprotocol)
                    .build()
                val listener = object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        if (!arbiter.isCurrentSocket(webSocket)) return
                        emitJs("window.__axonkeyNativeOnOpen && window.__axonkeyNativeOnOpen();")
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        if (!arbiter.isCurrentSocket(webSocket)) return
                        val quoted = JSONObject.quote(text)
                        emitJs("window.__axonkeyNativeOnMessage && window.__axonkeyNativeOnMessage($quoted);")
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        if (!arbiter.detachSocketIfCurrent(webSocket)) return
                        voiceController.onSocketClosedOrFailed()
                        gyroController.onAuthChanged(false)
                        webSocket.close(code, reason)
                        val quoted = JSONObject.quote(reason)
                        emitJs("window.__axonkeyNativeOnClose && window.__axonkeyNativeOnClose($code, $quoted);")
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        if (!arbiter.detachSocketIfCurrent(webSocket)) return
                        voiceController.onSocketClosedOrFailed()
                        gyroController.onAuthChanged(false)
                        val quoted = JSONObject.quote(reason)
                        emitJs("window.__axonkeyNativeOnClose && window.__axonkeyNativeOnClose($code, $quoted);")
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        if (!arbiter.detachSocketIfCurrent(webSocket)) return
                        voiceController.onSocketClosedOrFailed()
                        gyroController.onAuthChanged(false)
                        val quoted = JSONObject.quote(t.message ?: "TLS/WSS 连接失败")
                        emitJs("window.__axonkeyNativeOnError && window.__axonkeyNativeOnError($quoted);")
                        emitJs("window.__axonkeyNativeOnClose && window.__axonkeyNativeOnClose(1006, $quoted);")
                    }
                }
                arbiter.openSocket { client.newWebSocket(req, listener) }
            } catch (e: Exception) {
                val quoted = JSONObject.quote(e.message ?: "无法建立安全连接")
                emitJs("window.__axonkeyNativeOnError && window.__axonkeyNativeOnError($quoted);")
            }
        }

        @JavascriptInterface
        fun sendWssText(payload: String): Boolean = arbiter.sendRawText(payload)

        @JavascriptInterface
        fun closeWss(reason: String) {
            voiceController.onSocketClosedOrFailed()
            gyroController.onAuthChanged(false)
            arbiter.detachAndClose(1000, reason)
        }

        @JavascriptInterface
        fun syncSessionAuth(
            sessionId: String,
            inputEpoch: Double,
            inputGeneration: Double,
            leaseId: Double
        ) {
            val epochLong = if (inputEpoch.isFinite()) inputEpoch.toLong() else 0L
            val genLong = if (inputGeneration.isFinite()) inputGeneration.toLong() else 0L
            val leaseLong = if (leaseId.isFinite()) leaseId.toLong() else 0L

            val (prev, next) = arbiter.updateSessionAuth(
                newSessionId = sessionId,
                newInputEpoch = epochLong,
                newInputGeneration = genLong,
                newLeaseId = leaseLong
            )
            if (!next.isAuthorized) {
                voiceController.onAuthInvalidated()
                gyroController.onAuthChanged(false)
            } else {
                if (
                    prev.isAuthorized &&
                    (prev.sessionId != next.sessionId || prev.inputGeneration != next.inputGeneration)
                ) {
                    voiceController.onAuthInvalidated()
                }
                gyroController.onAuthChanged(true)
            }
        }

        @JavascriptInterface
        fun sendControlFrame(jsonPayload: String): Boolean = arbiter.sendControlFrame(jsonPayload)

        @JavascriptInterface
        fun sendPointerDelta(dx: Double, dy: Double) {
            arbiter.sendPointerDelta(dx, dy)
        }

        @JavascriptInterface
        fun flushPointerDelta() {
            arbiter.flushPointerDelta()
        }

        @JavascriptInterface
        fun setGyroConfig(mode: String, sensitivity: Double) {
            gyroController.setConfig(mode, sensitivity)
        }

        @JavascriptInterface
        fun setGyroClutch(engaged: Boolean) {
            gyroController.setClutch(engaged)
        }

        @JavascriptInterface
        fun recenterGyro() {
            gyroController.recenter()
        }

        @JavascriptInterface
        fun recenterCursor(): Boolean {
            gyroController.recenter()
            return arbiter.sendPointerRecenter()
        }

        @JavascriptInterface
        fun notifyPointerClickPulse() {
            gyroController.notifyClickPulse()
        }

        @JavascriptInterface
        fun setVolumeKeyMouseConfig(active: Boolean, mode: String) {
            val normalizedMode = when (val clean = mode.trim().lowercase(Locale.US)) {
                "lr", "rl", "scroll" -> clean
                else -> "off"
            }
            val effectiveActive = active && normalizedMode != "off"
            var releaseUp = false
            var releaseDown = false

            synchronized(volumeLock) {
                val shouldRelease = !effectiveActive || normalizedMode != volumeCaptureMode
                if (shouldRelease) {
                    releaseUp = heldVolUp
                    releaseDown = heldVolDown
                    heldVolUp = false
                    heldVolDown = false
                }
                volumeCaptureActive = effectiveActive
                volumeCaptureMode = normalizedMode
            }

            if (releaseUp) emitVolumeKeyEvent("up", "up")
            if (releaseDown) emitVolumeKeyEvent("down", "up")
        }

        @JavascriptInterface
        fun setScreenOrientationMode(mode: String) {
            val normalized = mode.trim().lowercase(Locale.US)
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                preferredMainOrientationMode = normalized
                val isRear =
                    ::rearDisplayController.isInitialized && rearDisplayController.isOnRearDisplay()
                requestedOrientation = if (isRear) {
                    ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                } else {
                    resolveRequestedOrientation(normalized)
                }
                applyOrientationSystemBars(resources.configuration)
                if (::webView.isInitialized) {
                    webView.post {
                        if (!isDestroyed) {
                            applyOrientationSystemBars(resources.configuration)
                            if (::rootContainer.isInitialized) {
                                ViewCompat.requestApplyInsets(rootContainer)
                            }
                        }
                    }
                }
                gyroController.setDisplayRotation(currentDisplayRotation())
            }
        }

        @JavascriptInterface
        fun hasRearDisplay(): Boolean =
            ::rearDisplayController.isInitialized && rearDisplayController.hasRearDisplay()

        @JavascriptInterface
        fun hasRootAccess(): Boolean =
            ::rearDisplayController.isInitialized && rearDisplayController.hasRootAccess()

        @JavascriptInterface
        fun consumePendingRearFlipEventId(): Long =
            if (::rearDisplayController.isInitialized) {
                rearDisplayController.consumePendingRearFlipEventId()
            } else {
                0L
            }

        @JavascriptInterface
        fun isOnRearDisplay(): Boolean =
            ::rearDisplayController.isInitialized && rearDisplayController.isOnRearDisplay()

        @JavascriptInterface
        fun moveToRearDisplay(): Boolean =
            ::rearDisplayController.isInitialized && rearDisplayController.moveToRearDisplay(automatic = false)

        @JavascriptInterface
        fun moveToMainDisplay(): Boolean =
            ::rearDisplayController.isInitialized && rearDisplayController.moveToMainDisplay(automatic = false)

        @JavascriptInterface
        fun setFlipToRearEnabled(enabled: Boolean) {
            if (::rearDisplayController.isInitialized) {
                rearDisplayController.setFlipToRearEnabled(enabled)
            }
        }

        @JavascriptInterface
        fun getAppVersionInfo(): String = appUpdateInstaller.getAppVersionInfoJson()

        @JavascriptInterface
        fun openExternalUrl(url: String): Boolean {
            val trimmed = url.trim()
            val uri = runCatching { Uri.parse(trimmed) }.getOrNull() ?: return false
            if (uri.scheme?.lowercase(Locale.US) != "https" || uri.host.isNullOrBlank()) {
                return false
            }
            return try {
                val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(intent)
                true
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun checkGithubRelease(repoSlug: String) {
            appUpdateInstaller.checkLatestGithubRelease(repoSlug)
        }

        @JavascriptInterface
        fun downloadAndInstallApk(url: String, expectedSha256: String, version: String) {
            appUpdateInstaller.downloadAndInstallApk(url, expectedSha256, version)
        }

        @JavascriptInterface
        fun installDownloadedApk(): Boolean = appUpdateInstaller.installPendingApk()

        @JavascriptInterface
        fun startVoiceStream(requestId: String): Double {
            val streamId = voiceController.startVoiceStream(requestId)
            RearFlipRuntime.isVoiceCapturing = streamId > 0.0 || voiceController.isCapturing()
            return streamId
        }

        @JavascriptInterface
        fun stopVoiceStream(streamId: Double, requestId: String) {
            voiceController.stopVoiceStream(streamId, requestId)
            RearFlipRuntime.isVoiceCapturing = false
        }

        @JavascriptInterface
        fun cancelVoiceStream(streamId: Double, reason: String) {
            voiceController.cancelVoiceStream(streamId, reason)
            RearFlipRuntime.isVoiceCapturing = false
        }

        @JavascriptInterface
        fun discoverLanHosts(timeoutMs: Int) {
            lanDiscoveryClient.discover(timeoutMs)
        }

        @JavascriptInterface
        fun saveHostCredentials(json: String) {
            prefs.edit().putString("hosts", json).apply()
        }

        @JavascriptInterface
        fun loadHostCredentials(): String = prefs.getString("hosts", "[]") ?: "[]"

        @JavascriptInterface
        fun deleteHostCredentials(hostId: String) {
            try {
                val arr = JSONArray(loadHostCredentials())
                val next = JSONArray()
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i)
                    if (item != null && item.optString("hostId") != hostId) {
                        next.put(item)
                    }
                }
                prefs.edit().putString("hosts", next.toString()).apply()
            } catch (_: Exception) {
                prefs.edit().putString("hosts", "[]").apply()
            }
        }
    }

    companion object {
        private const val MIUI_FLAG_DISABLE_SUBSCREEN_DOUBLE_TAP = 0x100
    }
}

/**
 * Enables TCP_NODELAY on every TLS WebSocket socket so 40-byte AKP1 pointer frames
 * and 10ms AKA1 voice frames are never delayed by Nagle's algorithm.
 */
private class TcpNoDelaySslSocketFactory(
    private val delegate: SSLSocketFactory
) : SSLSocketFactory() {
    override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites

    override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites

    override fun createSocket(s: Socket?, host: String?, port: Int, autoClose: Boolean): Socket =
        configure(delegate.createSocket(s, host, port, autoClose))

    override fun createSocket(host: String?, port: Int): Socket =
        configure(delegate.createSocket(host, port))

    override fun createSocket(
        host: String?,
        port: Int,
        localHost: InetAddress?,
        localPort: Int
    ): Socket = configure(delegate.createSocket(host, port, localHost, localPort))

    override fun createSocket(host: InetAddress?, port: Int): Socket =
        configure(delegate.createSocket(host, port))

    override fun createSocket(
        address: InetAddress?,
        port: Int,
        localAddress: InetAddress?,
        localPort: Int
    ): Socket = configure(delegate.createSocket(address, port, localAddress, localPort))

    override fun createSocket(): Socket = configure(delegate.createSocket())

    private fun configure(socket: Socket): Socket {
        try {
            socket.tcpNoDelay = true
        } catch (_: Exception) {
        }
        return socket
    }
}
