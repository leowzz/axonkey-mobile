package com.axonkey.mobile

import android.app.Activity
import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Manages secondary/rear display detection, root task migration (`cmd activity display move-stack`),
 * and gravity-based flip-to-rear / flip-to-main switching for dual-display phones such as
 * Xiaomi 17 Pro (`displayId = 1`, `904x572`, independent display group).
 */
class RearDisplayController(
    private val activity: Activity,
    private val isVoiceCapturing: () -> Boolean,
    private val canAutoFlip: () -> Boolean,
    private val onDisplayModeChanged: (isRear: Boolean, displayId: Int) -> Unit,
    private val onMoveFeedback: (ok: Boolean, toRear: Boolean, errorMessage: String?) -> Unit,
) : SensorEventListener {

    private enum class FlipPosture {
        NEUTRAL,
        FACE_UP,
        FACE_DOWN,
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val shellExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "axonkey-rear-display").apply { isDaemon = true }
    }
    private val displayManager =
        activity.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
    private val sensorManager =
        activity.getSystemService(Context.SENSOR_SERVICE) as? SensorManager

    private val gravitySensor: Sensor? =
        sensorManager?.getDefaultSensor(Sensor.TYPE_GRAVITY)
            ?: sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val usesRawAccel: Boolean =
        sensorManager?.getDefaultSensor(Sensor.TYPE_GRAVITY) == null && gravitySensor != null

    private var filteredX = 0f
    private var filteredY = 0f
    private var filteredZ = 9.8f
    private var filterInitialized = false

    @Volatile
    private var flipEnabled = true

    @Volatile
    private var resumed = false

    @Volatile
    private var transferringUntilMs = 0L

    @Volatile
    private var moveInFlight = false

    @Volatile
    private var lastKnownDisplayId = Display.DEFAULT_DISPLAY

    @Volatile
    private var lastKnownRearState = false

    private var sensorRegistered = false
    private var candidatePosture = FlipPosture.NEUTRAL
    private var candidateSinceMs = 0L
    private var suppressedPosture = FlipPosture.NEUTRAL
    private var cooldownUntilMs = 0L

    fun findRearDisplayId(): Int {
        val displays = displayManager?.displays ?: return INVALID_DISPLAY_ID
        var fallbackId = INVALID_DISPLAY_ID
        for (display in displays) {
            val id = display.displayId
            if (id == Display.DEFAULT_DISPLAY || id < 0) continue
            // Ignore virtual displays (screen recording / scrcpy / wireless cast).
            if (display.flags and Display.FLAG_PRESENTATION != 0) {
                if (id == PREFERRED_REAR_DISPLAY_ID) return id
                if (fallbackId == INVALID_DISPLAY_ID) fallbackId = id
            }
        }
        return fallbackId
    }

    fun hasRearDisplay(): Boolean = findRearDisplayId() != INVALID_DISPLAY_ID

    fun currentDisplayId(): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { activity.display?.displayId }.getOrNull()?.let { return it }
        }
        @Suppress("DEPRECATION")
        return runCatching { activity.windowManager.defaultDisplay?.displayId }.getOrNull()
            ?: Display.DEFAULT_DISPLAY
    }

    fun isOnRearDisplay(): Boolean = currentDisplayId() != Display.DEFAULT_DISPLAY

    fun isDisplayTransferring(): Boolean =
        moveInFlight || SystemClock.elapsedRealtime() < transferringUntilMs

    fun setFlipToRearEnabled(enabled: Boolean) {
        flipEnabled = enabled
        mainHandler.post { updateSensorRegistration() }
    }

    fun syncCurrentDisplay(forceNotify: Boolean = false) {
        val displayId = currentDisplayId()
        val isRear = displayId != Display.DEFAULT_DISPLAY
        val displayChanged = displayId != lastKnownDisplayId || isRear != lastKnownRearState
        lastKnownDisplayId = displayId
        lastKnownRearState = isRear
        if (displayChanged) {
            // Suppress auto-flipping back if moved externally (e.g. REAREye tile)
            // while the phone is still held in the opposite orientation.
            suppressedPosture = if (isRear) FlipPosture.FACE_UP else FlipPosture.FACE_DOWN
            cooldownUntilMs = SystemClock.elapsedRealtime() + AUTO_FLIP_COOLDOWN_MS
        }
        if (forceNotify || displayChanged) {
            onDisplayModeChanged(isRear, displayId)
        }
    }

    fun onResume() {
        resumed = true
        syncCurrentDisplay()
        updateSensorRegistration()
    }

    fun onPause() {
        resumed = false
        if (!isDisplayTransferring()) {
            unregisterSensor()
        }
    }

    fun destroy() {
        resumed = false
        unregisterSensor()
        shellExecutor.shutdownNow()
    }

    fun moveToRearDisplay(automatic: Boolean = false): Boolean {
        val rearId = findRearDisplayId()
        if (rearId == INVALID_DISPLAY_ID) {
            if (!automatic) {
                onMoveFeedback(false, true, "未检测到可用背屏")
            }
            return false
        }
        if (currentDisplayId() == rearId) {
            syncCurrentDisplay(forceNotify = true)
            return true
        }
        if (!automatic) {
            suppressedPosture = FlipPosture.FACE_UP
        }
        return moveTaskToDisplay(targetDisplayId = rearId, toRear = true, automatic = automatic)
    }

    fun moveToMainDisplay(automatic: Boolean = false): Boolean {
        if (currentDisplayId() == Display.DEFAULT_DISPLAY) {
            syncCurrentDisplay(forceNotify = true)
            return true
        }
        if (!automatic) {
            suppressedPosture = FlipPosture.FACE_DOWN
        }
        return moveTaskToDisplay(
            targetDisplayId = Display.DEFAULT_DISPLAY,
            toRear = false,
            automatic = automatic,
        )
    }

    private fun moveTaskToDisplay(
        targetDisplayId: Int,
        toRear: Boolean,
        automatic: Boolean,
    ): Boolean {
        if (moveInFlight) return false
        val taskId = activity.taskId
        if (taskId < 0) {
            if (!automatic) {
                onMoveFeedback(false, toRear, "无法读取当前任务 ID")
            }
            return false
        }

        moveInFlight = true
        val now = SystemClock.elapsedRealtime()
        transferringUntilMs = now + TRANSFER_GRACE_MS
        cooldownUntilMs = now + AUTO_FLIP_COOLDOWN_MS

        shellExecutor.execute {
            val result = runRootMoveCommand(taskId, targetDisplayId)
            mainHandler.post {
                moveInFlight = false
                if (result.ok) {
                    transferringUntilMs = SystemClock.elapsedRealtime() + 600L
                    syncCurrentDisplay(forceNotify = true)
                    // Re-sync shortly after WindowManager completes display transition.
                    mainHandler.postDelayed({ syncCurrentDisplay() }, 220L)
                    mainHandler.postDelayed({
                        syncCurrentDisplay()
                        updateSensorRegistration()
                    }, 520L)
                    onMoveFeedback(true, toRear, null)
                } else {
                    transferringUntilMs = 0L
                    if (!automatic) {
                        onMoveFeedback(false, toRear, result.error ?: "切屏失败，请确认已授予 Root 权限")
                    }
                    updateSensorRegistration()
                }
            }
        }
        return true
    }

    private data class ShellResult(val ok: Boolean, val error: String? = null)

    private fun runRootMoveCommand(taskId: Int, targetDisplayId: Int): ShellResult {
        // Wake the target display first (if sleeping) before moving the stack so
        // HyperOS SubScreenLauncher does not reclaim focus after the move.
        val targetDisplay = displayManager?.getDisplay(targetDisplayId)
        val needsWake = targetDisplay == null || targetDisplay.state != Display.STATE_ON
        val cmd = if (needsWake) {
            "input -d $targetDisplayId keyevent 224 && sleep 0.15 && cmd activity display move-stack $taskId $targetDisplayId"
        } else {
            "cmd activity display move-stack $taskId $targetDisplayId"
        }
        return try {
            val proc = ProcessBuilder("su", "-c", cmd)
                .redirectErrorStream(true)
                .start()
            val finished = proc.waitFor(4, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                return ShellResult(false, "切屏命令超时")
            }
            val output = proc.inputStream.bufferedReader().use { it.readText() }.trim()
            if (proc.exitValue() == 0) {
                ShellResult(true)
            } else {
                val hint = if (output.isEmpty()) "请检查 Root 授权或 REAREye 白名单" else output.take(120)
                ShellResult(false, hint)
            }
        } catch (e: Exception) {
            ShellResult(false, "需要 Root 权限才能自动切屏（也可通过 REAREye 快捷磁贴切换）")
        }
    }

    private fun updateSensorRegistration() {
        val shouldListen =
            flipEnabled && (resumed || isDisplayTransferring()) && gravitySensor != null && hasRearDisplay()
        if (shouldListen && !sensorRegistered) {
            filterInitialized = false
            candidatePosture = FlipPosture.NEUTRAL
            candidateSinceMs = 0L
            sensorRegistered =
                sensorManager?.registerListener(this, gravitySensor, SensorManager.SENSOR_DELAY_UI) == true
        } else if (!shouldListen && sensorRegistered) {
            unregisterSensor()
        }
    }

    private fun unregisterSensor() {
        if (!sensorRegistered) return
        sensorRegistered = false
        candidatePosture = FlipPosture.NEUTRAL
        candidateSinceMs = 0L
        runCatching { sensorManager?.unregisterListener(this) }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    override fun onSensorChanged(event: SensorEvent) {
        if (!flipEnabled || moveInFlight || !resumed) return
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
                val alpha = 0.8f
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
        if (suppressedPosture != FlipPosture.NEUTRAL && posture != suppressedPosture && posture != FlipPosture.NEUTRAL) {
            suppressedPosture = FlipPosture.NEUTRAL
        }

        val now = SystemClock.elapsedRealtime()
        if (posture == FlipPosture.NEUTRAL) {
            candidatePosture = FlipPosture.NEUTRAL
            candidateSinceMs = 0L
            return
        }
        if (posture != candidatePosture) {
            candidatePosture = posture
            candidateSinceMs = now
            return
        }

        if (now < cooldownUntilMs) return
        if (posture == suppressedPosture) return

        val onRear = isOnRearDisplay()
        if (!onRear && posture == FlipPosture.FACE_DOWN) {
            if (now - candidateSinceMs >= FLIP_TO_REAR_HOLD_MS && canAutoFlip()) {
                moveToRearDisplay(automatic = true)
            }
        } else if (onRear && posture == FlipPosture.FACE_UP) {
            // Never yank the user back to the main screen mid-utterance.
            if (isVoiceCapturing()) return
            if (now - candidateSinceMs >= FLIP_TO_MAIN_HOLD_MS) {
                moveToMainDisplay(automatic = true)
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

    companion object {
        private const val INVALID_DISPLAY_ID = -1
        private const val PREFERRED_REAR_DISPLAY_ID = 1
        private const val FLIP_Z_THRESHOLD_MS2 = 7.4f
        private const val MAX_TILT_AXIS_MS2 = 5.8f
        private const val FLIP_TO_REAR_HOLD_MS = 420L
        private const val FLIP_TO_MAIN_HOLD_MS = 480L
        private const val AUTO_FLIP_COOLDOWN_MS = 1600L
        private const val TRANSFER_GRACE_MS = 1400L
    }
}
