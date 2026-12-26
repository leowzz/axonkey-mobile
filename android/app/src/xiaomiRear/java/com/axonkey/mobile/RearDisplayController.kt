package com.axonkey.mobile

import android.app.Activity
import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Activity-scoped coordinator for Xiaomi rear display detection and state synchronization.
 * Background flip monitoring and root display migration are delegated to [RearFlipService]
 * only after the user explicitly enables auto-flip and root access is verified.
 */
class RearDisplayController(
    private val activity: Activity,
    private val onDisplayModeChanged: (isRear: Boolean, displayId: Int) -> Unit,
    private val onMoveFeedback: (ok: Boolean, toRear: Boolean, errorMessage: String?) -> Unit,
    private val onRootAccessChanged: (hasRoot: Boolean) -> Unit = {},
    private val onRearFlipTriggered: (eventId: Long) -> Unit = {},
    private val onFlipToRearEnabledChanged: (enabled: Boolean) -> Unit = {},
) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val displayManager =
        activity.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
    private val rootProbeExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "axonkey-root-probe").apply { isDaemon = true }
    }
    private val rootProbeInFlight = AtomicBoolean(false)

    @Volatile
    private var rootProbeCompleted = false

    @Volatile
    private var flipEnabled = RearFlipRuntime.readPersistedFlipEnabled(activity.applicationContext)

    @Volatile
    private var lastKnownDisplayId = Display.DEFAULT_DISPLAY

    @Volatile
    private var lastKnownRearState = false

    private val displayTransitionDoneCb: (Boolean, Boolean, String?) -> Unit = { ok, toRear, error ->
        mainHandler.post {
            if (ok) {
                syncCurrentDisplay(forceNotify = true)
                mainHandler.postDelayed({ syncCurrentDisplay() }, 220L)
                mainHandler.postDelayed({ syncCurrentDisplay() }, 520L)
            } else if (!toRear) {
                // Reconcile WebView display mode back to actual display if moveToMain failed
                // after onPreparingMoveToMain preemptively hid the rear deck.
                syncCurrentDisplay(forceNotify = true)
            }
            onMoveFeedback(ok, toRear, error)
        }
    }

    private val rootAccessChangedCb: (Boolean) -> Unit = { hasRoot ->
        mainHandler.post {
            syncBackgroundService()
            onRootAccessChanged(hasRoot)
        }
    }

    private val rearFlipTriggeredCb: (Long) -> Unit = { eventId ->
        mainHandler.post { onRearFlipTriggered(eventId) }
    }

    private val flipEnabledChangedCb: (Boolean) -> Unit = { enabled ->
        flipEnabled = enabled
        mainHandler.post {
            syncBackgroundService()
            if (enabled && hasRearDisplay() && !RearFlipRuntime.hasRootAccess) {
                probeRootAccessAsync(force = false, notifyDeniedOnFailure = false)
            }
            onFlipToRearEnabledChanged(enabled)
        }
    }

    init {
        RearFlipRuntime.mainActivityTaskId = activity.taskId
        RearFlipRuntime.flipMonitoringEnabled = flipEnabled
        RearFlipRuntime.onDisplayTransitionDone = displayTransitionDoneCb
        RearFlipRuntime.onRootAccessChanged = rootAccessChangedCb
        RearFlipRuntime.onRearFlipTriggered = rearFlipTriggeredCb
        RearFlipRuntime.onFlipToRearEnabledChanged = flipEnabledChangedCb
    }

    fun findRearDisplayId(): Int =
        XiaomiRearDisplayDetector.findRearDisplayId(activity.applicationContext, displayManager)

    fun hasRearDisplay(): Boolean =
        findRearDisplayId() != XiaomiRearDisplayDetector.INVALID_DISPLAY_ID

    fun hasRootAccess(): Boolean = RearFlipRuntime.hasRootAccess

    fun consumePendingRearFlipEventId(): Long = RearFlipRuntime.consumePendingRearFlipEventId()

    fun currentDisplayId(): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { activity.display?.displayId }.getOrNull()?.let { return it }
        }
        @Suppress("DEPRECATION")
        return runCatching { activity.windowManager.defaultDisplay?.displayId }.getOrNull()
            ?: Display.DEFAULT_DISPLAY
    }

    fun isOnRearDisplay(): Boolean = currentDisplayId() != Display.DEFAULT_DISPLAY

    fun isDisplayTransferring(): Boolean = RearFlipRuntime.isTransferring()

    fun isFlipToRearEnabled(): Boolean {
        val persisted = RearFlipRuntime.readPersistedFlipEnabled(activity.applicationContext)
        flipEnabled = persisted
        RearFlipRuntime.flipMonitoringEnabled = persisted
        return persisted
    }

    fun setFlipToRearEnabled(enabled: Boolean) {
        val newlyEnabled = enabled && !flipEnabled
        flipEnabled = enabled
        RearFlipRuntime.flipMonitoringEnabled = enabled
        RearFlipRuntime.writePersistedFlipEnabled(activity.applicationContext, enabled)
        RearFlipTileService.requestTileSync(activity.applicationContext)
        mainHandler.post {
            syncBackgroundService()
            if (enabled && hasRearDisplay() && !RearFlipRuntime.hasRootAccess) {
                probeRootAccessAsync(force = newlyEnabled, notifyDeniedOnFailure = newlyEnabled)
            }
        }
    }

    fun syncCurrentDisplay(forceNotify: Boolean = false) {
        val displayId = currentDisplayId()
        val isRear = displayId != Display.DEFAULT_DISPLAY
        val displayChanged = displayId != lastKnownDisplayId || isRear != lastKnownRearState
        lastKnownDisplayId = displayId
        lastKnownRearState = isRear
        RearFlipRuntime.isMainActivityOnRear = isRear
        if (activity.taskId >= 0) {
            RearFlipRuntime.mainActivityTaskId = activity.taskId
        }
        if (displayChanged && !RearFlipRuntime.isTransferring()) {
            // Only suppress automatic bounce-back when an external tool (e.g. REAREye) moved us.
            RearFlipRuntime.suppressedPostureCode = if (isRear) 1 else 2
            RearFlipRuntime.cooldownUntilMs = SystemClock.elapsedRealtime() + 1200L
        }
        if (forceNotify || displayChanged) {
            onDisplayModeChanged(isRear, displayId)
        }
    }

    fun onResume() {
        RearFlipRuntime.isMainActivityResumed = true
        val persisted = RearFlipRuntime.readPersistedFlipEnabled(activity.applicationContext)
        if (persisted != flipEnabled || persisted != RearFlipRuntime.flipMonitoringEnabled) {
            flipEnabled = persisted
            RearFlipRuntime.flipMonitoringEnabled = persisted
            onFlipToRearEnabledChanged(persisted)
        }
        syncCurrentDisplay()
        syncBackgroundService()
        if (flipEnabled && hasRearDisplay() && !RearFlipRuntime.hasRootAccess) {
            // Re-probe on resume so granting Root in KernelSU/Magisk takes effect immediately.
            probeRootAccessAsync(force = true, notifyDeniedOnFailure = false)
        }
    }

    fun onPause() {
        RearFlipRuntime.isMainActivityResumed = false
    }

    fun destroy() {
        RearFlipRuntime.isMainActivityResumed = false
        RearFlipRuntime.isVoiceCapturing = false
        if (RearFlipRuntime.onDisplayTransitionDone === displayTransitionDoneCb) {
            RearFlipRuntime.onDisplayTransitionDone = null
        }
        if (RearFlipRuntime.onRootAccessChanged === rootAccessChangedCb) {
            RearFlipRuntime.onRootAccessChanged = null
        }
        if (RearFlipRuntime.onRearFlipTriggered === rearFlipTriggeredCb) {
            RearFlipRuntime.onRearFlipTriggered = null
        }
        if (RearFlipRuntime.onFlipToRearEnabledChanged === flipEnabledChangedCb) {
            RearFlipRuntime.onFlipToRearEnabledChanged = null
        }
        rootProbeExecutor.shutdownNow()
    }

    private fun probeRootAccessAsync(force: Boolean, notifyDeniedOnFailure: Boolean) {
        if (!force && (rootProbeCompleted || RearFlipRuntime.hasRootAccess)) return
        if (!rootProbeInFlight.compareAndSet(false, true)) return
        runCatching {
            rootProbeExecutor.execute {
                val granted = try {
                    val proc = ProcessBuilder("su", "-c", "id")
                        .redirectErrorStream(true)
                        .start()
                    var output = ""
                    val reader = Thread({
                        output = runCatching {
                            proc.inputStream.bufferedReader().use { it.readText() }
                        }.getOrDefault("")
                    }, "axonkey-root-probe-io").apply {
                        isDaemon = true
                        start()
                    }
                    val finished = proc.waitFor(ROOT_PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                    if (!finished) {
                        proc.destroyForcibly()
                        reader.join(200L)
                        false
                    } else {
                        reader.join(300L)
                        proc.exitValue() == 0 && output.contains("uid=0")
                    }
                } catch (_: Exception) {
                    false
                }
                rootProbeCompleted = true
                rootProbeInFlight.set(false)
                RearFlipRuntime.updateRootAccess(granted)
                mainHandler.post {
                    if (!granted && flipEnabled && notifyDeniedOnFailure) {
                        onMoveFeedback(
                            false,
                            true,
                            "未检测到 Root 权限，请在 Magisk / KernelSU 中为 Axonkey 授权",
                        )
                    }
                    syncBackgroundService()
                }
            }
        }.onFailure {
            rootProbeInFlight.set(false)
        }
    }

    fun moveToRearDisplay(automatic: Boolean = false): Boolean {
        if (!hasRearDisplay()) {
            if (!automatic) onMoveFeedback(false, true, "未检测到可用背屏")
            return false
        }
        if (activity.taskId >= 0) {
            RearFlipRuntime.mainActivityTaskId = activity.taskId
        }
        RearFlipService.requestMoveToRear(activity.applicationContext, automatic = automatic)
        return true
    }

    fun moveToMainDisplay(automatic: Boolean = false): Boolean {
        if (activity.taskId >= 0) {
            RearFlipRuntime.mainActivityTaskId = activity.taskId
        }
        RearFlipService.requestMoveToMain(activity.applicationContext, automatic = automatic)
        return true
    }

    private fun syncBackgroundService() {
        if (flipEnabled && hasRearDisplay()) {
            RearFlipService.startMonitoring(activity.applicationContext)
        } else if (!RearFlipRuntime.isTransferring() && !RearFlipRuntime.isMoveInFlight) {
            RearFlipService.stopMonitoring(activity.applicationContext)
        }
    }

    companion object {
        private const val ROOT_PROBE_TIMEOUT_MS = 8_000L
    }
}
