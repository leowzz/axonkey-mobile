package com.axonkey.mobile

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.view.Display

/**
 * Hardware detector for Xiaomi secondary rear displays (e.g. Xiaomi 17 Pro) in the `xiaomiRear`
 * edition.
 *
 * Avoids `PackageManager.getPackageInfo` queries against system packages because HyperOS privacy
 * restrictions (`GET_INSTALLED_APPS`) can deny those lookups and permanently hide rear-display
 * controls. Trusts `displayId == 1` presentation displays (the built-in rear subscreen) while
 * still filtering out oversized external monitors on higher display IDs.
 */
internal object XiaomiRearDisplayDetector {
    const val INVALID_DISPLAY_ID = -1
    const val PREFERRED_REAR_DISPLAY_ID = 1
    private const val MAX_FALLBACK_REAR_SHORT_EDGE_PX = 900

    fun isXiaomiManufacturer(): Boolean {
        val manufacturer = Build.MANUFACTURER.orEmpty()
        val brand = Build.BRAND.orEmpty()
        return manufacturer.equals("Xiaomi", ignoreCase = true) ||
            brand.equals("Xiaomi", ignoreCase = true) ||
            brand.equals("Redmi", ignoreCase = true) ||
            brand.equals("POCO", ignoreCase = true)
    }

    fun findRearDisplayId(@Suppress("UNUSED_PARAMETER") context: Context, displayManager: DisplayManager?): Int {
        val displays = displayManager?.displays ?: return INVALID_DISPLAY_ID

        var fallbackId = INVALID_DISPLAY_ID
        for (display in displays) {
            val id = display.displayId
            if (id == Display.DEFAULT_DISPLAY || id < 0) continue
            if (display.flags and Display.FLAG_PRESENTATION == 0) continue
            if (id == PREFERRED_REAR_DISPLAY_ID) return id
            if (fallbackId == INVALID_DISPLAY_ID && isLikelyRearSubscreenDisplay(display)) {
                fallbackId = id
            }
        }
        return fallbackId
    }

    private fun isLikelyRearSubscreenDisplay(display: Display): Boolean {
        val mode = runCatching { display.mode }.getOrNull() ?: return true
        val width = mode.physicalWidth
        val height = mode.physicalHeight
        if (width <= 0 || height <= 0) return true
        return minOf(width, height) <= MAX_FALLBACK_REAR_SHORT_EDGE_PX
    }
}
