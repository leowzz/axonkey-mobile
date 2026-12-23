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
 * Activity-scoped coordinator for rear display detection and state synchronization.
 * Background flip monitoring and root display migration are delegated to [RearFlipService]
 * so flipping the phone works seamlessly even when Axonkey Mobile is in the background.
 */
class RearDisplayController(
    private val activity: Activity,
    private val onDisplayModeChanged: (isRear: Boolean, displayId: Int) -> Unit,
    private val onMoveFeedback: (ok: Boolean, toRear: Boolean, errorMessage: String?) -> Unit,
    private val onRootAccessChanged: (hasRoot: Boolean) -> Unit = {},
    private val onRearFlipTriggered: (eventId: Long) -> Unit = {},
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
    private var flipEnabled = true

    @Volatile
    private var lastKnownDisplayId = Display.DEFAULT_DISPLAY

    @Volatile
    private var lastKnownRearState = false

    init {
        RearFlipRuntime.mainActivityTaskId = activity.taskId
        RearFlipRuntime.onDisplayTransitionDone = { ok, toRear, error ->
            mainHandler.post {
                if (ok) {
                    syncCurrentDisplay(forceNotify = true)
                    mainHandler.postDelayed({ syncCurrentDisplay() }, 220L)
                    mainHandler.postDelayed({ syncCurrentDisplay() }, 520L)
                }
                onMoveFeedback(ok, toRear, error)
            }
        }
        RearFlipRuntime.onRootAccessChanged = { hasRoot ->
            mainHandler.post { onRootAccessChanged(hasRoot) }
        }
        RearFlipRuntime.onRearFlipTriggered = { eventId ->
            mainHandler.post { onRearFlipTriggered(eventId) }
        }
    }

    fun findRearDisplayId(): Int {
        val displays = displayManager?.displays ?: return INVALID_DISPLAY_ID
        var fallbackId = INVALID_DISPLAY_ID
        for (display in displays) {
            val id = display.displayId
            if (id == Display.DEFAULT_DISPLAY || id < 0) continue
            if (display.flags and Display.FLAG_PRESENTATION != 0) {
                if (id == PREFERRED_REAR_DISPLAY_ID) return id
                if (fallbackId == INVALID_DISPLAY_ID) fallbackId = id
            }
        }
        return fallbackId
    }

    fun hasRearDisplay(): Boolean = findRearDisplayId() != INVALID_DISPLAY_ID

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

    fun setFlipToRearEnabled(enabled: Boolean) {
        val newlyEnabled = enabled && !flipEnabled
        flipEnabled = enabled
        RearFlipService.setFlipFeatureEnabled(activity.applicationContext, enabled)
        RearFlipTileService.requestTileSync(activity.applicationContext)
        mainHandler.post {
            syncBackgroundService()
            if (enabled && hasRearDisplay()) {
                probeRootAccessAsync(force = newlyEnabled)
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
        syncCurrentDisplay()
        syncBackgroundService()
        if (flipEnabled && hasRearDisplay()) {
            probeRootAccessAsync(force = false)
        }
    }

    fun onPause() {
        RearFlipRuntime.isMainActivityResumed = false
    }

    fun destroy() {
        RearFlipRuntime.isMainActivityResumed = false
        RearFlipRuntime.isVoiceCapturing = false
        RearFlipRuntime.onDisplayTransitionDone = null
        RearFlipRuntime.onRootAccessChanged = null
        RearFlipRuntime.onRearFlipTriggered = null
        rootProbeExecutor.shutdownNow()
    }

    private fun probeRootAccessAsync(force: Boolean) {
        if (!force && (rootProbeCompleted || RearFlipRuntime.hasRootAccess)) return
        if (!rootProbeInFlight.compareAndSet(false, true)) return
        runCatching {
            rootProbeExecutor.execute {
                val granted = try {
                    val proc = ProcessBuilder("su", "-c", "id")
                        .redirectErrorStream(true)
                        .start()
                    val finished = proc.waitFor(2500, TimeUnit.MILLISECONDS)
                    if (!finished) {
                        proc.destroyForcibly()
                        false
                    } else {
                        val output = proc.inputStream.bufferedReader().use { it.readText() }
                        proc.exitValue() == 0 && output.contains("uid=0")
                    }
                } catch (_: Exception) {
                    false
                }
                rootProbeCompleted = true
                rootProbeInFlight.set(false)
                RearFlipRuntime.updateRootAccess(granted)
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
        } else {
            RearFlipService.stopMonitoring(activity.applicationContext)
        }
    }

    companion object {
        private const val INVALID_DISPLAY_ID = -1
        private const val PREFERRED_REAR_DISPLAY_ID = 1
    }
}
