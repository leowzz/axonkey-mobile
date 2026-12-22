package com.axonkey.mobile

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.view.Display

/**
 * Strict hardware and ROM detector for Xiaomi secondary rear displays (e.g. Xiaomi 17 Pro).
 *
 * Requires Xiaomi manufacturer/brand, Xiaomi's `com.xiaomi.subscreencenter` system package,
 * and a compact secondary presentation display so external monitors, wireless cast displays,
 * and non-Xiaomi foldables never trigger rear-screen monitoring or root probes.
 */
internal object XiaomiRearDisplayDetector {
    const val INVALID_DISPLAY_ID = -1
    const val PREFERRED_REAR_DISPLAY_ID = 1
    private const val SUBSCREEN_PACKAGE = "com.xiaomi.subscreencenter"
    private const val MAX_REAR_SHORT_EDGE_PX = 900

    @Volatile
    private var cachedSubScreenPkgInstalled: Boolean? = null

    fun isXiaomiManufacturer(): Boolean {
        val manufacturer = Build.MANUFACTURER.orEmpty()
        val brand = Build.BRAND.orEmpty()
        return manufacturer.equals("Xiaomi", ignoreCase = true) ||
            brand.equals("Xiaomi", ignoreCase = true)
    }

    fun hasSubScreenCenterPackage(context: Context): Boolean {
        cachedSubScreenPkgInstalled?.let { return it }
        val installed = runCatching {
            context.packageManager.getPackageInfo(SUBSCREEN_PACKAGE, 0)
            true
        }.getOrDefault(false)
        cachedSubScreenPkgInstalled = installed
        return installed
    }

    fun findRearDisplayId(context: Context, displayManager: DisplayManager?): Int {
        if (!isXiaomiManufacturer()) return INVALID_DISPLAY_ID
        if (!hasSubScreenCenterPackage(context)) return INVALID_DISPLAY_ID
        val displays = displayManager?.displays ?: return INVALID_DISPLAY_ID

        var fallbackId = INVALID_DISPLAY_ID
        for (display in displays) {
            val id = display.displayId
            if (id == Display.DEFAULT_DISPLAY || id < 0) continue
            if (display.flags and Display.FLAG_PRESENTATION == 0) continue
            if (!isLikelyRearSubscreenDisplay(display)) continue
            if (id == PREFERRED_REAR_DISPLAY_ID) return id
            if (fallbackId == INVALID_DISPLAY_ID) fallbackId = id
        }
        return fallbackId
    }

    private fun isLikelyRearSubscreenDisplay(display: Display): Boolean {
        val mode = runCatching { display.mode }.getOrNull()
            ?: return display.displayId == PREFERRED_REAR_DISPLAY_ID
        val width = mode.physicalWidth
        val height = mode.physicalHeight
        if (width <= 0 || height <= 0) {
            return display.displayId == PREFERRED_REAR_DISPLAY_ID
        }
        return minOf(width, height) <= MAX_REAR_SHORT_EDGE_PX
    }
}
