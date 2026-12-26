package com.axonkey.mobile

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import androidx.core.app.NotificationCompat
import org.json.JSONArray
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

/**
 * Shared in-process state bridging MainActivity and RearFlipService without tight coupling.
 */
object RearFlipRuntime {
    @Volatile
    var isVoiceCapturing: Boolean = false

    @Volatile
    var isMainActivityResumed: Boolean = false

    @Volatile
    var isMainActivityOnRear: Boolean = false

    @Volatile
    var mainActivityTaskId: Int = -1

    @Volatile
    var qrScannerOpen: Boolean = false

    @Volatile
    var transferringUntilMs: Long = 0L

    @Volatile
    var suppressedPostureCode: Int = 0 // 0=none, 1=face_up, 2=face_down

    @Volatile
    var cooldownUntilMs: Long = 0L

    @Volatile
    var hasRootAccess: Boolean = false

    @Volatile
    var flipMonitoringEnabled: Boolean = false

    @Volatile
    var isMoveInFlight: Boolean = false

    @Volatile
    var onDisplayTransitionDone: ((ok: Boolean, toRear: Boolean, error: String?) -> Unit)? = null

    @Volatile
    var onPreparingMoveToMain: (() -> Unit)? = null

    @Volatile
    var onRootAccessChanged: ((hasRoot: Boolean) -> Unit)? = null

    @Volatile
    var onRearFlipTriggered: ((eventId: Long) -> Unit)? = null

    private val flipEventSeq = AtomicLong(0L)
    private val pendingFlipLock = Any()
    private var pendingRearFlipEventId: Long = 0L
    private var pendingRearFlipAtMs: Long = 0L

    private const val PREFS_NAME = "axonkey_rear_flip_prefs"
    private const val PREF_FLIP_ENABLED = "flip_to_rear_enabled"

    fun readPersistedFlipEnabled(context: Context): Boolean =
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(PREF_FLIP_ENABLED, true)

    fun writePersistedFlipEnabled(context: Context, enabled: Boolean) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(PREF_FLIP_ENABLED, enabled)
            .apply()
    }

    fun updateRootAccess(granted: Boolean) {
        val changed = hasRootAccess != granted
        hasRootAccess = granted
        if (changed) {
            onRootAccessChanged?.invoke(granted)
        }
    }

    fun recordRearFlipTrigger(): Long {
        val id = flipEventSeq.incrementAndGet()
        synchronized(pendingFlipLock) {
            pendingRearFlipEventId = id
            pendingRearFlipAtMs = SystemClock.elapsedRealtime()
        }
        return id
    }

    fun consumePendingRearFlipEventId(maxAgeMs: Long = 6_000L): Long {
        synchronized(pendingFlipLock) {
            val id = pendingRearFlipEventId
            val atMs = pendingRearFlipAtMs
            pendingRearFlipEventId = 0L
            pendingRearFlipAtMs = 0L
            if (id <= 0L) return 0L
            return if (SystemClock.elapsedRealtime() - atMs <= maxAgeMs) id else 0L
        }
    }

    fun markTransferring(durationMs: Long = 1400L) {
        transferringUntilMs = SystemClock.elapsedRealtime() + durationMs
    }

    fun isTransferring(): Boolean = SystemClock.elapsedRealtime() < transferringUntilMs
}

/**
 * Lightweight background foreground service that listens to the gravity sensor even while
 * the user is using other apps on the main screen. Flipping the phone face-down immediately
 * brings Axonkey Mobile onto the Xiaomi rear display (`displayId = 1`) without disturbing
 * the current main-screen app; flipping back face-up cleanly dismisses the rear deck back
 * to SubScreenLauncher (if entered from background) or returns Axonkey to the main screen.
 */
class RearFlipService : Service(), SensorEventListener {

    private enum class FlipPosture(val code: Int) {
        NEUTRAL(0),
        FACE_UP(1),
        FACE_DOWN(2),
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val shellExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "axonkey-rear-flip").apply { isDaemon = true }
    }

    private var sensorManager: SensorManager? = null
    private var displayManager: DisplayManager? = null
    private var keyguardManager: KeyguardManager? = null
    private var lanDiscoveryClient: LanDiscoveryClient? = null
    private var gravitySensor: Sensor? = null
    private var usesRawAccel = false
    private var sensorRegistered = false

    @Volatile
    private var flipPaused = false

    private var filteredX = 0f
    private var filteredY = 0f
    private var filteredZ = 9.8f
    private var filterInitialized = false

    private var candidatePosture = FlipPosture.NEUTRAL
    private var candidateSinceMs = 0L
    private var lastStablePosture = FlipPosture.NEUTRAL

    @Volatile
    private var livePosture = FlipPosture.NEUTRAL

    @Volatile
    private var sawFaceUpDuringMove = false

    @Volatile
    private var rearSessionActive = false

    @Volatile
    private var moveInFlight = false

    @Volatile
    private var enteredRearFromBackground = false

    @Volatile
    private var suspendedMainComponent: String? = null

    @Volatile
    private var cachedFocusTaskTxCode: Int? = null

    @Volatile
    private var focusTaskTxProbed = false

    @Volatile
    private var lastFocusTxProbeFailAtMs = 0L

    private var screenReceiverRegistered = false

    private val pauseSensorIfSleepingRunnable = Runnable {
        if (!shouldMonitorFlip()) {
            unregisterGravityListener()
        }
    }

    private val rapidFlipBackReconcileRunnable = Runnable {
        if (
            !moveInFlight &&
            rearSessionActive &&
            livePosture == FlipPosture.FACE_UP &&
            !RearFlipRuntime.isVoiceCapturing
        ) {
            triggerMoveToMain(
                automatic = true,
                forceMoveToMain = false,
                ensureMainHomeIfUnrestored = true,
            )
        }
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = syncSensorPowerState()
        override fun onDisplayRemoved(displayId: Int) = syncSensorPowerState()
        override fun onDisplayChanged(displayId: Int) {
            syncSensorPowerState()
            dismissRearIfLockedAndIdle()
        }
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            syncSensorPowerState()
            dismissRearIfLockedAndIdle()
        }
    }

    override fun onCreate() {
        super.onCreate()
        RearFlipRuntime.flipMonitoringEnabled =
            RearFlipRuntime.readPersistedFlipEnabled(applicationContext)
        displayManager = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        keyguardManager = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        lanDiscoveryClient = LanDiscoveryClient(this) {}
        flipPaused = isFlipPaused(this)
        val gSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_GRAVITY)
        if (gSensor != null) {
            gravitySensor = gSensor
            usesRawAccel = false
        } else {
            gravitySensor = sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            usesRawAccel = gravitySensor != null
        }

        ensureNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification())
        RearFlipTileService.requestTileSync(this)
        displayManager?.registerDisplayListener(displayListener, mainHandler)
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(screenReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(screenReceiver, filter)
        }
        screenReceiverRegistered = true
        syncSensorPowerState()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_MOVE_TO_REAR -> {
                val automatic = intent.getBooleanExtra(EXTRA_AUTOMATIC, false)
                triggerMoveToRear(automatic = automatic)
            }
            ACTION_MOVE_TO_MAIN -> {
                val automatic = intent.getBooleanExtra(EXTRA_AUTOMATIC, false)
                triggerMoveToMain(automatic = automatic, forceMoveToMain = !automatic)
            }
            ACTION_TOGGLE_PAUSE -> {
                if (!RearFlipRuntime.flipMonitoringEnabled || !hasRearDisplay()) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                applyPausedState(!flipPaused)
            }
            ACTION_SET_PAUSED -> {
                if (!RearFlipRuntime.flipMonitoringEnabled || !hasRearDisplay()) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                val paused = intent.getBooleanExtra(EXTRA_PAUSED, false)
                applyPausedState(paused)
            }
            else -> {
                if (!RearFlipRuntime.flipMonitoringEnabled || !hasRearDisplay()) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                flipPaused = isFlipPaused(this)
                refreshNotification()
                syncSensorPowerState()
            }
        }
        return if (RearFlipRuntime.flipMonitoringEnabled && hasRearDisplay()) {
            START_STICKY
        } else {
            START_NOT_STICKY
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        setMoveInFlight(false)
        rearSessionActive = false
        sawFaceUpDuringMove = false
        mainHandler.removeCallbacks(pauseSensorIfSleepingRunnable)
        mainHandler.removeCallbacks(rapidFlipBackReconcileRunnable)
        displayManager?.unregisterDisplayListener(displayListener)
        if (screenReceiverRegistered) {
            screenReceiverRegistered = false
            runCatching { unregisterReceiver(screenReceiver) }
        }
        unregisterGravityListener()
        lanDiscoveryClient?.shutdown()
        lanDiscoveryClient = null
        shellExecutor.shutdownNow()
        RearFlipTileService.requestTileSync(this)
        super.onDestroy()
    }

    private fun isKeyguardLocked(): Boolean {
        val km = keyguardManager ?: return false
        return km.isKeyguardLocked || km.isDeviceLocked
    }

    private fun isMainScreenLockedOrOff(): Boolean {
        if (isKeyguardLocked()) return true
        val mainDisplay = displayManager?.getDisplay(Display.DEFAULT_DISPLAY)
        return mainDisplay != null && mainDisplay.state != Display.STATE_ON
    }

    private fun isRearDisplayOn(): Boolean {
        val rearId = findRearDisplayId()
        if (rearId == INVALID_DISPLAY_ID) return false
        val rearDisplay = displayManager?.getDisplay(rearId) ?: return false
        return rearDisplay.state == Display.STATE_ON
    }

    private fun shouldMonitorFlip(): Boolean {
        if (!RearFlipRuntime.flipMonitoringEnabled) return false
        if (moveInFlight || RearFlipRuntime.isTransferring()) return true
        if (RearFlipRuntime.isMainActivityOnRear && RearFlipRuntime.isMainActivityResumed) {
            return isRearDisplayOn()
        }
        if (flipPaused) return false
        return !isMainScreenLockedOrOff()
    }

    private fun applyPausedState(paused: Boolean) {
        flipPaused = paused
        setFlipPaused(this, paused)
        refreshNotification()
        syncSensorPowerState()
        RearFlipTileService.requestTileSync(this)
    }

    private fun refreshNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        runCatching { nm.notify(NOTIFICATION_ID, buildNotification()) }
    }

    private fun dismissRearIfLockedAndIdle() {
        if (moveInFlight || RearFlipRuntime.isTransferring()) return
        if (!isKeyguardLocked()) return
        if (RearFlipRuntime.isVoiceCapturing) return
        if (!RearFlipRuntime.isMainActivityOnRear || !RearFlipRuntime.isMainActivityResumed) return
        if (!isRearDisplayOn()) return
        // If the front screen is locked and Axonkey is still sitting on top of the rear display,
        // hand the rear display back to Xiaomi's native SubScreenLauncher.
        setMoveInFlight(true)
        RearFlipRuntime.markTransferring(TRANSFER_GRACE_MS)
        runCatching {
            shellExecutor.execute {
                dismissRearToSubScreenLauncher()
                mainHandler.post {
                    setMoveInFlight(false)
                    rearSessionActive = false
                    enteredRearFromBackground = false
                    stopIfMonitoringDisabled()
                }
            }
        }.onFailure {
            setMoveInFlight(false)
            RearFlipRuntime.transferringUntilMs = 0L
            stopIfMonitoringDisabled()
        }
    }

    private fun syncSensorPowerState() {
        mainHandler.removeCallbacks(pauseSensorIfSleepingRunnable)
        if (shouldMonitorFlip()) {
            registerGravityListener()
        } else {
            // Brief grace window before pausing sensor when locked or all displays turn off.
            mainHandler.postDelayed(pauseSensorIfSleepingRunnable, SLEEP_SENSOR_GRACE_MS)
        }
    }

    private fun hasRearDisplay(): Boolean =
        findRearDisplayId() != XiaomiRearDisplayDetector.INVALID_DISPLAY_ID

    private fun findRearDisplayId(): Int =
        XiaomiRearDisplayDetector.findRearDisplayId(applicationContext, displayManager)

    private fun registerGravityListener() {
        if (sensorRegistered) return
        val sensor = gravitySensor ?: return
        filterInitialized = false
        candidatePosture = FlipPosture.NEUTRAL
        candidateSinceMs = 0L
        sensorRegistered = sensorManager?.registerListener(
            this,
            sensor,
            SENSOR_SAMPLING_PERIOD_US,
            SENSOR_BATCH_LATENCY_US,
        ) == true
    }

    private fun unregisterGravityListener() {
        if (!sensorRegistered) return
        sensorRegistered = false
        candidatePosture = FlipPosture.NEUTRAL
        candidateSinceMs = 0L
        lastStablePosture = FlipPosture.NEUTRAL
        livePosture = FlipPosture.NEUTRAL
        runCatching { sensorManager?.unregisterListener(this) }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    override fun onSensorChanged(event: SensorEvent) {
        val values = event.values
        if (values.size < 3) return

        val gx: Float
        val gy: Float
        val gz: Float
        if (usesRawAccel) {
            if (!filterInitialized) {
                filteredX = values[0]
                filteredY = values[1]
                filteredZ = values[2]
                filterInitialized = true
            } else {
                val alpha = 0.72f
                filteredX = alpha * filteredX + (1f - alpha) * values[0]
                filteredY = alpha * filteredY + (1f - alpha) * values[1]
                filteredZ = alpha * filteredZ + (1f - alpha) * values[2]
            }
            gx = filteredX
            gy = filteredY
            gz = filteredZ
        } else {
            gx = values[0]
            gy = values[1]
            gz = values[2]
        }

        val posture = classifyPosture(gx, gy, gz)
        livePosture = posture
        if (moveInFlight) {
            if (posture == FlipPosture.FACE_UP) {
                sawFaceUpDuringMove = true
            }
            return
        }
        if (
            RearFlipRuntime.suppressedPostureCode != 0 &&
            posture != FlipPosture.NEUTRAL &&
            posture.code != RearFlipRuntime.suppressedPostureCode
        ) {
            RearFlipRuntime.suppressedPostureCode = 0
        }

        // Use hardware sensor timestamp so FIFO-batched events keep their real sample spacing.
        val wallNow = SystemClock.elapsedRealtime()
        val sampleMs = if (event.timestamp > 0L) event.timestamp / 1_000_000L else wallNow
        if (posture == FlipPosture.NEUTRAL) {
            candidatePosture = FlipPosture.NEUTRAL
            candidateSinceMs = 0L
            return
        }

        val onMainResumed = !RearFlipRuntime.isMainActivityOnRear && RearFlipRuntime.isMainActivityResumed
        if (onMainResumed && rearSessionActive && !RearFlipRuntime.isTransferring()) {
            rearSessionActive = false
        }
        val onRearActive = RearFlipRuntime.isMainActivityOnRear && RearFlipRuntime.isMainActivityResumed
        if (posture == FlipPosture.FACE_UP && !onRearActive && !rearSessionActive) {
            // Immediately arm the next face-down transition once face-up is observed on main screen.
            lastStablePosture = FlipPosture.FACE_UP
        }

        if (posture != candidatePosture) {
            candidatePosture = posture
            candidateSinceMs = sampleMs
            return
        }

        val holdMs = (sampleMs - candidateSinceMs).coerceAtLeast(0L)
        if (wallNow < RearFlipRuntime.cooldownUntilMs) return
        if (posture.code == RearFlipRuntime.suppressedPostureCode) return

        if (posture == FlipPosture.FACE_DOWN) {
            if (holdMs < FLIP_TO_REAR_HOLD_MS) return
            if (flipPaused) return
            if (RearFlipRuntime.qrScannerOpen) return
            if (isMainScreenLockedOrOff()) return
            // Only trigger on a genuine transition into face-down or if rear isn't active yet
            // while avoiding repeated triggers when left lying face-down.
            if (!onRearActive && lastStablePosture != FlipPosture.FACE_DOWN) {
                lastStablePosture = FlipPosture.FACE_DOWN
                triggerMoveToRear(automatic = true)
            }
        } else if (posture == FlipPosture.FACE_UP) {
            if (holdMs < FLIP_TO_MAIN_HOLD_MS) return
            lastStablePosture = FlipPosture.FACE_UP
            if (onRearActive || rearSessionActive) {
                if (RearFlipRuntime.isVoiceCapturing) return
                triggerMoveToMain(
                    automatic = true,
                    forceMoveToMain = false,
                    ensureMainHomeIfUnrestored = !onRearActive,
                )
            }
        }
    }

    private fun classifyPosture(gx: Float, gy: Float, gz: Float): FlipPosture {
        if (abs(gx) > MAX_TILT_AXIS_MS2 || abs(gy) > MAX_TILT_AXIS_MS2) {
            return FlipPosture.NEUTRAL
        }
        return when {
            gz <= -FLIP_Z_THRESHOLD_MS2 -> FlipPosture.FACE_DOWN
            gz >= FLIP_Z_THRESHOLD_MS2 -> FlipPosture.FACE_UP
            else -> FlipPosture.NEUTRAL
        }
    }

    private fun setMoveInFlight(active: Boolean) {
        moveInFlight = active
        RearFlipRuntime.isMoveInFlight = active
    }

    private fun stopIfMonitoringDisabled() {
        if (!moveInFlight && !RearFlipRuntime.flipMonitoringEnabled) {
            stopSelf()
        }
    }

    private fun isAutoFlipCancelledByFaceUp(): Boolean =
        sawFaceUpDuringMove || livePosture == FlipPosture.FACE_UP

    private fun triggerMoveToRear(automatic: Boolean) {
        if (moveInFlight) return
        if (automatic && (flipPaused || isMainScreenLockedOrOff())) {
            stopIfMonitoringDisabled()
            return
        }
        val rearId = findRearDisplayId()
        if (rearId == INVALID_DISPLAY_ID) {
            if (!automatic) notifyResult(false, true, "未检测到可用背屏")
            stopIfMonitoringDisabled()
            return
        }

        mainHandler.removeCallbacks(rapidFlipBackReconcileRunnable)
        sawFaceUpDuringMove = false
        setMoveInFlight(true)
        val now = SystemClock.elapsedRealtime()
        RearFlipRuntime.markTransferring(TRANSFER_GRACE_MS)
        RearFlipRuntime.cooldownUntilMs = now + AUTO_FLIP_COOLDOWN_MS
        if (!automatic) {
            RearFlipRuntime.suppressedPostureCode = FlipPosture.FACE_UP.code
        }

        val pkg = packageName
        val wasInForegroundOnMain =
            RearFlipRuntime.isMainActivityResumed && !RearFlipRuntime.isMainActivityOnRear

        runCatching {
            shellExecutor.execute {
                if (automatic && shouldSuppressAutoFlipForDesktopInactivity()) {
                    mainHandler.post {
                        setMoveInFlight(false)
                        RearFlipRuntime.transferringUntilMs = 0L
                        stopIfMonitoringDisabled()
                    }
                    return@execute
                }
                if (automatic && isAutoFlipCancelledByFaceUp()) {
                    mainHandler.post {
                        setMoveInFlight(false)
                        RearFlipRuntime.transferringUntilMs = 0L
                        RearFlipRuntime.cooldownUntilMs = 0L
                        lastStablePosture = FlipPosture.FACE_UP
                        stopIfMonitoringDisabled()
                    }
                    return@execute
                }
                val result = bringPackageToRearDisplay(pkg, rearId, wasInForegroundOnMain, automatic)
                mainHandler.post {
                    setMoveInFlight(false)
                    if (result.cancelled) {
                        RearFlipRuntime.transferringUntilMs = 0L
                        RearFlipRuntime.cooldownUntilMs = 0L
                        lastStablePosture = FlipPosture.FACE_UP
                        stopIfMonitoringDisabled()
                        return@post
                    }
                    if (result.ok) {
                        rearSessionActive = true
                        enteredRearFromBackground = !wasInForegroundOnMain
                        RearFlipRuntime.markTransferring(600L)
                        if (automatic && isAutoFlipCancelledByFaceUp()) {
                            // User flipped back face-up while the root display command was in flight;
                            // let the current transition settle briefly, then cleanly dismiss/restore.
                            lastStablePosture = FlipPosture.FACE_UP
                            notifyResult(true, true, null)
                            mainHandler.removeCallbacks(rapidFlipBackReconcileRunnable)
                            mainHandler.postDelayed(
                                rapidFlipBackReconcileRunnable,
                                RAPID_FLIP_BACK_RECONCILE_DELAY_MS,
                            )
                            stopIfMonitoringDisabled()
                            return@post
                        }
                        if (automatic) {
                            val flipEventId = RearFlipRuntime.recordRearFlipTrigger()
                            RearFlipRuntime.onRearFlipTriggered?.invoke(flipEventId)
                        }
                        notifyResult(true, true, null)
                    } else {
                        RearFlipRuntime.transferringUntilMs = 0L
                        if (result.rootUnavailable) {
                            RearFlipRuntime.updateRootAccess(false)
                            // Avoid busy-spinning su when unrooted while leaving posture armed for explicit retry.
                            RearFlipRuntime.cooldownUntilMs =
                                SystemClock.elapsedRealtime() + ROOT_DENIED_COOLDOWN_MS
                        } else {
                            // Allow retry on next flip if a transient shell error occurred.
                            lastStablePosture = FlipPosture.NEUTRAL
                        }
                        if (!automatic) {
                            notifyResult(false, true, result.error ?: "切屏失败，请检查 Root 权限")
                        }
                    }
                    stopIfMonitoringDisabled()
                }
            }
        }.onFailure {
            setMoveInFlight(false)
            RearFlipRuntime.transferringUntilMs = 0L
            stopIfMonitoringDisabled()
        }
    }

    private fun triggerMoveToMain(
        automatic: Boolean,
        forceMoveToMain: Boolean,
        ensureMainHomeIfUnrestored: Boolean = false,
    ) {
        if (moveInFlight) return
        mainHandler.removeCallbacks(rapidFlipBackReconcileRunnable)
        setMoveInFlight(true)
        val now = SystemClock.elapsedRealtime()
        RearFlipRuntime.markTransferring(TRANSFER_GRACE_MS)
        RearFlipRuntime.cooldownUntilMs = now + AUTO_FLIP_COOLDOWN_MS
        if (!automatic) {
            RearFlipRuntime.suppressedPostureCode = FlipPosture.FACE_DOWN.code
        }

        val pkg = packageName
        val dismissRearOnly = !forceMoveToMain && enteredRearFromBackground
        if (!dismissRearOnly) {
            RearFlipRuntime.onPreparingMoveToMain?.invoke()
        }

        runCatching {
            shellExecutor.execute {
                val result = if (dismissRearOnly) {
                    dismissRearToSubScreenLauncher(ensureMainHomeIfUnrestored = ensureMainHomeIfUnrestored)
                } else {
                    movePackageToMainDisplay(pkg)
                }
                mainHandler.post {
                    setMoveInFlight(false)
                    if (result.ok) {
                        rearSessionActive = false
                        enteredRearFromBackground = false
                        RearFlipRuntime.markTransferring(500L)
                        notifyResult(true, false, null)
                    } else {
                        RearFlipRuntime.transferringUntilMs = 0L
                        if (result.rootUnavailable) {
                            RearFlipRuntime.updateRootAccess(false)
                        }
                        notifyResult(
                            false,
                            false,
                            if (!automatic) result.error ?: "切回主屏失败" else null,
                        )
                    }
                    stopIfMonitoringDisabled()
                }
            }
        }.onFailure {
            setMoveInFlight(false)
            RearFlipRuntime.transferringUntilMs = 0L
            notifyResult(false, false, null)
            stopIfMonitoringDisabled()
        }
    }

    private fun notifyResult(ok: Boolean, toRear: Boolean, error: String?) {
        RearFlipRuntime.onDisplayTransitionDone?.invoke(ok, toRear, error)
    }

    private data class ShellResult(
        val ok: Boolean,
        val output: String = "",
        val error: String? = null,
        val rootUnavailable: Boolean = false,
        val cancelled: Boolean = false,
    )

    private data class TaskEntry(val taskId: Int, val displayId: Int, val visible: Boolean)

    private data class StackSnapshot(
        val ownTask: TaskEntry?,
        val topMainComponent: String?,
    )

    private fun inspectStacks(pkg: String): StackSnapshot {
        val stackOut = runRootShell("am stack list")
        if (!stackOut.ok) return StackSnapshot(null, null)

        var currentDisplayId = 0
        var ownTask: TaskEntry? = null
        var topMainComponent: String? = null
        for (line in stackOut.output.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.startsWith("RootTask")) {
                val match = DISPLAY_ID_REGEX.find(trimmed)
                if (match != null) {
                    currentDisplayId = match.groupValues[1].toIntOrNull() ?: 0
                }
                continue
            }
            if (!trimmed.contains("taskId=")) continue
            val visible = trimmed.contains("visible=true")
            if (ownTask == null && trimmed.contains("$pkg/")) {
                val tid = TASK_ID_REGEX.find(trimmed)?.groupValues?.get(1)?.toIntOrNull()
                if (tid != null) {
                    ownTask = TaskEntry(tid, currentDisplayId, visible)
                }
                continue
            }
            if (topMainComponent == null && currentDisplayId == 0 && visible) {
                val comp = TASK_COMPONENT_REGEX.find(trimmed)?.groupValues?.get(1)
                if (comp != null && !isLauncherOrOwnComponent(comp, pkg)) {
                    topMainComponent = comp
                }
            }
        }
        return StackSnapshot(ownTask, topMainComponent)
    }

    private fun isLauncherOrOwnComponent(component: String, ownPkg: String): Boolean {
        val pkg = component.substringBefore('/')
        return pkg == ownPkg ||
            pkg == "com.miui.home" ||
            pkg == "com.xiaomi.subscreencenter" ||
            pkg == "com.android.launcher" ||
            pkg == "com.android.launcher3"
    }

    private fun bringPackageToRearDisplay(
        pkg: String,
        rearId: Int,
        wasInForegroundOnMain: Boolean,
        automatic: Boolean,
    ): ShellResult {
        var snapshot = inspectStacks(pkg)
        if (automatic && isAutoFlipCancelledByFaceUp()) {
            return ShellResult(false, cancelled = true)
        }
        val originalTopMain = snapshot.topMainComponent
        var task = snapshot.ownTask
        if (task == null) {
            if (!SAFE_PACKAGE_REGEX.matches(pkg)) {
                return ShellResult(false, error = "无效的应用包名")
            }
            val mainComponent = shellQuote("$pkg/com.axonkey.mobile.MainActivity")
            // Cold-start MainActivity first so WindowManager creates a RootTask we can move.
            val startRes = runRootShell(
                "am start --activity-no-animation -n $mainComponent"
            )
            if (!startRes.ok) return startRes
            SystemClock.sleep(260L)
            if (automatic && isAutoFlipCancelledByFaceUp()) {
                return ShellResult(false, cancelled = true)
            }
            snapshot = inspectStacks(pkg)
            task = snapshot.ownTask
        }
        if (automatic && isAutoFlipCancelledByFaceUp()) {
            return ShellResult(false, cancelled = true)
        }
        val taskId = task?.taskId ?: RearFlipRuntime.mainActivityTaskId
        if (taskId < 0) {
            return ShellResult(false, error = "未找到 Axonkey 任务，请先打开一次应用")
        }

        // Pause any foreground main-screen media app (e.g. short-video players that ignore
        // AudioFocus while resumed) by briefly sending display 0 to Home, and remember its
        // component so flipping back face-up restores the user right where they left off.
        val componentToSuspend = if (!wasInForegroundOnMain) originalTopMain else null
        suspendedMainComponent = componentToSuspend
        val pauseMainPrefix = if (componentToSuspend != null) {
            "am start --display 0 -a android.intent.action.MAIN -c android.intent.category.HOME >/dev/null 2>&1; "
        } else {
            ""
        }

        val wakePrefix = "${pauseMainPrefix}input -d $rearId keyevent 224 && sleep 0.06 && "
        if (task != null && task.displayId == rearId && task.visible) {
            val res = runRootShell("${pauseMainPrefix}input -d $rearId keyevent 224")
            if (!res.ok) {
                suspendedMainComponent = null
                return res
            }
            return ShellResult(true)
        }

        if (task != null && task.displayId == rearId) {
            // Prefer IActivityTaskManager.setFocusedRootTask(taskId) so a task buried behind
            // SubScreenLauncher jumps straight to the top of display 1 without bouncing through
            // display 0 (which would briefly flash a small 904x572 rear window on the main screen).
            val focusTxCode = resolveSetFocusedRootTaskCode()
            if (focusTxCode != null) {
                if (automatic && isAutoFlipCancelledByFaceUp()) {
                    suspendedMainComponent = null
                    return ShellResult(false, cancelled = true)
                }
                val focusRes = runRootShell(
                    "${wakePrefix}service call activity_task $focusTxCode i32 $taskId"
                )
                if (isServiceCallSuccess(focusRes)) {
                    return ShellResult(true)
                }
                if (automatic && isAutoFlipCancelledByFaceUp()) {
                    suspendedMainComponent = null
                    return ShellResult(false, cancelled = true)
                }
                if (!focusRes.rootUnavailable) {
                    clearCachedFocusTaskTxCode()
                }
                val fallbackRes = runRootShell(
                    "cmd activity display move-stack $taskId 0 && sleep 0.08 && cmd activity display move-stack $taskId $rearId"
                )
                if (!fallbackRes.ok) {
                    suspendedMainComponent = null
                    return fallbackRes
                }
                return ShellResult(true)
            }

            if (automatic && isAutoFlipCancelledByFaceUp()) {
                suspendedMainComponent = null
                return ShellResult(false, cancelled = true)
            }
            val fallbackRes = runRootShell(
                "${wakePrefix}cmd activity display move-stack $taskId 0 && sleep 0.08 && cmd activity display move-stack $taskId $rearId"
            )
            if (!fallbackRes.ok) {
                suspendedMainComponent = null
                return fallbackRes
            }
            return ShellResult(true)
        }

        val res = runRootShell("${wakePrefix}cmd activity display move-stack $taskId $rearId")
        if (!res.ok) {
            suspendedMainComponent = null
            return res
        }
        return ShellResult(true)
    }

    private fun resolveSetFocusedRootTaskCode(): Int? {
        val now = SystemClock.elapsedRealtime()
        if (focusTaskTxProbed) {
            cachedFocusTaskTxCode?.let { return it }
            if (now - lastFocusTxProbeFailAtMs < FOCUS_TX_REPROBE_BACKOFF_MS) {
                return null
            }
        }
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val cachedFp = prefs.getString(PREF_TX_FINGERPRINT, null)
        val cachedCode = prefs.getInt(PREF_TX_SET_FOCUSED_ROOT_TASK, -1)
        if (cachedFp == Build.FINGERPRINT && cachedCode > 0) {
            cachedFocusTaskTxCode = cachedCode
            focusTaskTxProbed = true
            return cachedCode
        }

        val apkPath = applicationInfo.sourceDir.orEmpty()
        if (apkPath.isEmpty()) {
            focusTaskTxProbed = true
            lastFocusTxProbeFailAtMs = now
            return null
        }

        val probeRes = runRootShell(
            "CLASSPATH=${shellQuote(apkPath)} app_process /system/bin com.axonkey.mobile.RearTaskFocusProbe"
        )
        val parsed = if (probeRes.ok) {
            probeRes.output
                .lineSequence()
                .map { it.trim() }
                .lastOrNull { it.isNotEmpty() && it.all(Char::isDigit) }
                ?.toIntOrNull()
                ?.takeIf { it > 0 }
        } else {
            null
        }

        focusTaskTxProbed = true
        cachedFocusTaskTxCode = parsed
        if (parsed != null) {
            lastFocusTxProbeFailAtMs = 0L
            prefs.edit()
                .putString(PREF_TX_FINGERPRINT, Build.FINGERPRINT)
                .putInt(PREF_TX_SET_FOCUSED_ROOT_TASK, parsed)
                .apply()
        } else {
            lastFocusTxProbeFailAtMs = now
        }
        return parsed
    }

    private fun clearCachedFocusTaskTxCode() {
        cachedFocusTaskTxCode = null
        focusTaskTxProbed = false
        lastFocusTxProbeFailAtMs = SystemClock.elapsedRealtime()
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(PREF_TX_SET_FOCUSED_ROOT_TASK)
            .apply()
    }

    private fun isServiceCallSuccess(res: ShellResult): Boolean {
        if (!res.ok) return false
        val out = res.output
        if (out.contains("Exception", ignoreCase = true) || out.contains("Error", ignoreCase = true)) {
            return false
        }
        return out.contains("00000000")
    }

    private fun dismissRearToSubScreenLauncher(ensureMainHomeIfUnrestored: Boolean = false): ShellResult {
        val rawRestore = if (isKeyguardLocked()) null else suspendedMainComponent
        suspendedMainComponent = null
        val restoreComponent = rawRestore?.takeIf { SAFE_COMPONENT_REGEX.matches(it) }
        val rearId = findRearDisplayId().takeIf { it != INVALID_DISPLAY_ID } ?: PREFERRED_REAR_DISPLAY_ID
        val dismissRear =
            "am start --display $rearId -n com.xiaomi.subscreencenter/com.xiaomi.subscreencenter.SubScreenLauncher >/dev/null 2>&1"
        val cmd = if (restoreComponent != null) {
            val quotedRestore = shellQuote(restoreComponent)
            "$dismissRear; " +
                "((am start --display 0 -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -f 0x10200000 -n $quotedRestore >/dev/null 2>&1 || " +
                "am start --display 0 -f 0x10020000 -n $quotedRestore >/dev/null 2>&1) || true)"
        } else if (ensureMainHomeIfUnrestored && !isKeyguardLocked()) {
            "$dismissRear; " +
                "(am start --display 0 -a android.intent.action.MAIN -c android.intent.category.HOME >/dev/null 2>&1 || true)"
        } else {
            dismissRear
        }
        return runRootShell(cmd)
    }

    private fun movePackageToMainDisplay(pkg: String): ShellResult {
        suspendedMainComponent = null
        val taskId = inspectStacks(pkg).ownTask?.taskId ?: RearFlipRuntime.mainActivityTaskId
        if (taskId < 0) {
            if (!SAFE_PACKAGE_REGEX.matches(pkg)) {
                return ShellResult(false, error = "无效的应用包名")
            }
            val mainComponent = shellQuote("$pkg/com.axonkey.mobile.MainActivity")
            return runRootShell("am start --display 0 -n $mainComponent")
        }
        return runRootShell(
            "input -d 0 keyevent 224 && sleep 0.08 && cmd activity display move-stack $taskId 0"
        )
    }

    private fun shellQuote(value: String): String = "'${value.replace("'", "'\\''")}'"

    private fun runRootShell(cmd: String): ShellResult {
        return try {
            val proc = ProcessBuilder("su", "-c", cmd)
                .redirectErrorStream(true)
                .start()
            var rawOutput = ""
            val reader = Thread({
                rawOutput = runCatching {
                    proc.inputStream.bufferedReader().use { it.readText() }
                }.getOrDefault("")
            }, "axonkey-rear-shell-io").apply {
                isDaemon = true
                start()
            }
            val timeoutMs = if (RearFlipRuntime.hasRootAccess) 4_000L else 8_000L
            val finished = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                proc.destroyForcibly()
                reader.join(250L)
                return ShellResult(false, error = "切屏命令超时")
            }
            reader.join(350L)
            val output = rawOutput.trim()
            val exitCode = proc.exitValue()
            if (exitCode == 0) {
                RearFlipRuntime.updateRootAccess(true)
                ShellResult(true, output = output)
            } else {
                val rootDenied = exitCode == 126 ||
                    exitCode == 127 ||
                    output.contains("su:", ignoreCase = true) ||
                    (output.contains("permission denied", ignoreCase = true) && output.contains("su", ignoreCase = true)) ||
                    (output.contains("access denied", ignoreCase = true) && output.contains("su", ignoreCase = true))
                val hint = if (output.isEmpty()) "请确认已给 Axonkey 授予 Root 权限" else output.take(120)
                ShellResult(false, output = output, error = hint, rootUnavailable = rootDenied)
            }
        } catch (_: Exception) {
            ShellResult(false, error = "需要 Root 权限才能后台翻转切屏", rootUnavailable = true)
        }
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "背屏翻转待命",
            NotificationManager.IMPORTANCE_MIN,
        ).apply {
            description = "后台监听手机翻转，倒扣时自动在背屏唤起 Axonkey 语音面板"
            setShowBadge(false)
            enableLights(false)
            enableVibration(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun loadSavedHostIds(): Set<String> {
        val raw = getSharedPreferences("axonkey_mobile_creds", Context.MODE_PRIVATE)
            .getString("hosts", "[]")
            ?: return emptySet()
        return try {
            val arr = JSONArray(raw)
            val ids = HashSet<String>(arr.length())
            for (i in 0 until arr.length()) {
                val id = arr.optJSONObject(i)?.optString("hostId", "")?.trim().orEmpty()
                if (id.isNotEmpty()) ids.add(id)
            }
            ids
        } catch (_: Exception) {
            emptySet()
        }
    }

    private fun isDesktopActiveForAutoFlip(host: DiscoveredLanHostInfo): Boolean {
        if (host.screenLocked == true) return false
        val idle = host.idleSecs
        if (idle != null && idle >= DESKTOP_IDLE_SUPPRESS_SECS) return false
        return true
    }

    /**
     * Suppresses background auto-flip only when paired desktop(s) respond on LAN and every
     * responding paired host explicitly reports being locked or idle past threshold.
     * Fails open if discovery gets no reply or the desktop does not report activity fields yet.
     */
    private fun shouldSuppressAutoFlipForDesktopInactivity(): Boolean {
        val discovery = lanDiscoveryClient ?: return false
        val savedIds = loadSavedHostIds()
        if (savedIds.isEmpty()) return false
        val replies = discovery.probeBlocking(DESKTOP_ACTIVITY_PROBE_TIMEOUT_MS) { host ->
            host.hostId in savedIds && isDesktopActiveForAutoFlip(host)
        }
        val pairedReplies = replies.filter { it.hostId in savedIds }
        if (pairedReplies.isEmpty()) return false
        return pairedReplies.none { isDesktopActiveForAutoFlip(it) }
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK
        }
        val openPi = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val togglePauseIntent = Intent(this, RearFlipService::class.java).apply {
            action = ACTION_TOGGLE_PAUSE
        }
        val togglePausePi = PendingIntent.getService(
            this,
            2,
            togglePauseIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val rearIntent = Intent(this, RearFlipService::class.java).apply {
            action = ACTION_MOVE_TO_REAR
            putExtra(EXTRA_AUTOMATIC, false)
        }
        val rearPi = PendingIntent.getService(
            this,
            1,
            rearIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val title = if (flipPaused) "Axonkey 背屏翻转已暂停" else "Axonkey 背屏翻转待命"
        val text = if (flipPaused) {
            "自动翻转已暂停，点下方恢复或手动切背屏"
        } else {
            "任意界面倒扣手机即可在背屏说话"
        }
        val toggleLabel = if (flipPaused) "恢复翻转" else "暂停翻转"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(openPi)
            .addAction(0, toggleLabel, togglePausePi)
            .addAction(0, "切到背屏", rearPi)
            .build()
    }

    companion object {
        private const val PREFS_NAME = "axonkey_rear_flip_prefs"
        private const val PREF_TX_FINGERPRINT = "tx_fingerprint"
        private const val PREF_TX_SET_FOCUSED_ROOT_TASK = "tx_set_focused_root_task"
        private const val PREF_FLIP_PAUSED = "flip_paused"
        private const val CHANNEL_ID = "axonkey_rear_flip_guard"
        private const val NOTIFICATION_ID = 49671
        private const val INVALID_DISPLAY_ID = -1
        private const val PREFERRED_REAR_DISPLAY_ID = 1

        private const val FLIP_Z_THRESHOLD_MS2 = 6.5f
        private const val MAX_TILT_AXIS_MS2 = 7.4f
        private const val FLIP_TO_REAR_HOLD_MS = 220L
        private const val FLIP_TO_MAIN_HOLD_MS = 260L
        private const val AUTO_FLIP_COOLDOWN_MS = 850L
        private const val ROOT_DENIED_COOLDOWN_MS = 10_000L
        private const val TRANSFER_GRACE_MS = 1200L
        private const val SENSOR_SAMPLING_PERIOD_US = 100_000
        private const val SENSOR_BATCH_LATENCY_US = 200_000
        private const val SLEEP_SENSOR_GRACE_MS = 2500L
        private const val RAPID_FLIP_BACK_RECONCILE_DELAY_MS = 220L
        private const val FOCUS_TX_REPROBE_BACKOFF_MS = 60_000L
        private const val DESKTOP_ACTIVITY_PROBE_TIMEOUT_MS = 200
        private const val DESKTOP_IDLE_SUPPRESS_SECS = 300L

        private val DISPLAY_ID_REGEX = Regex("displayId=(\\d+)")
        private val TASK_ID_REGEX = Regex("taskId=(\\d+):")
        private val TASK_COMPONENT_REGEX = Regex("taskId=\\d+:\\s+([A-Za-z0-9._]+/[A-Za-z0-9._\\$]+)")
        private val SAFE_PACKAGE_REGEX = Regex("^[A-Za-z0-9._]+$")
        private val SAFE_COMPONENT_REGEX = Regex("^[A-Za-z0-9._]+/[A-Za-z0-9._\\$]+$")

        const val ACTION_START = "com.axonkey.mobile.action.START_REAR_FLIP"
        const val ACTION_STOP = "com.axonkey.mobile.action.STOP_REAR_FLIP"
        const val ACTION_MOVE_TO_REAR = "com.axonkey.mobile.action.MOVE_TO_REAR"
        const val ACTION_MOVE_TO_MAIN = "com.axonkey.mobile.action.MOVE_TO_MAIN"
        const val ACTION_TOGGLE_PAUSE = "com.axonkey.mobile.action.TOGGLE_REAR_FLIP_PAUSE"
        const val ACTION_SET_PAUSED = "com.axonkey.mobile.action.SET_REAR_FLIP_PAUSED"
        const val EXTRA_AUTOMATIC = "automatic"
        const val EXTRA_PAUSED = "paused"

        fun isFlipPaused(context: Context): Boolean =
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(PREF_FLIP_PAUSED, false)

        fun setFlipPaused(context: Context, paused: Boolean) {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(PREF_FLIP_PAUSED, paused)
                .apply()
        }

        fun requestSetPaused(context: Context, paused: Boolean) {
            val intent = Intent(context, RearFlipService::class.java).apply {
                action = ACTION_SET_PAUSED
                putExtra(EXTRA_PAUSED, paused)
            }
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }
        }

        fun startMonitoring(context: Context) {
            val intent = Intent(context, RearFlipService::class.java).apply {
                action = ACTION_START
            }
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }
        }

        fun stopMonitoring(context: Context) {
            val intent = Intent(context, RearFlipService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { context.stopService(intent) }
        }

        fun requestMoveToRear(context: Context, automatic: Boolean = false) {
            val intent = Intent(context, RearFlipService::class.java).apply {
                action = ACTION_MOVE_TO_REAR
                putExtra(EXTRA_AUTOMATIC, automatic)
            }
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }
        }

        fun requestMoveToMain(context: Context, automatic: Boolean = false) {
            val intent = Intent(context, RearFlipService::class.java).apply {
                action = ACTION_MOVE_TO_MAIN
                putExtra(EXTRA_AUTOMATIC, automatic)
            }
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }
        }
    }
}
