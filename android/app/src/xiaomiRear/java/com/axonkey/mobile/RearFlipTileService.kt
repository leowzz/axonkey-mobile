package com.axonkey.mobile

import android.content.ComponentName
import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * Quick Settings tile directly synced with the in-app automatic flip-to-rear setting.
 */
class RearFlipTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        syncTileVisual()
    }

    override fun onClick() {
        super.onClick()
        if (!hasRearDisplay()) {
            syncTileVisual()
            return
        }
        val nextEnabled = !RearFlipRuntime.readPersistedFlipEnabled(this)
        RearFlipRuntime.setFlipEnabledFromSystem(this, nextEnabled)
        if (nextEnabled) {
            RearFlipService.startMonitoring(this)
        } else if (!RearFlipRuntime.isTransferring() && !RearFlipRuntime.isMoveInFlight) {
            RearFlipService.stopMonitoring(this)
        }
        syncTileVisual()
    }

    private fun syncTileVisual() {
        val tile = qsTile ?: return
        tile.label = "背屏翻转"

        if (!hasRearDisplay()) {
            tile.state = Tile.STATE_UNAVAILABLE
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                tile.subtitle = "无背屏"
            }
            tile.updateTile()
            return
        }

        val enabled = RearFlipRuntime.readPersistedFlipEnabled(this)
        tile.state = if (enabled) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (enabled) "待命中" else "已关闭"
        }
        tile.updateTile()
    }

    private fun hasRearDisplay(): Boolean {
        val dm = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return false
        return XiaomiRearDisplayDetector.findRearDisplayId(applicationContext, dm) !=
            XiaomiRearDisplayDetector.INVALID_DISPLAY_ID
    }

    companion object {
        fun requestTileSync(context: Context) {
            runCatching {
                requestListeningState(
                    context.applicationContext,
                    ComponentName(context.applicationContext, RearFlipTileService::class.java),
                )
            }
        }
    }
}
