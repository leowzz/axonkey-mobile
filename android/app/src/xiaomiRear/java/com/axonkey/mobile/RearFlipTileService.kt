package com.axonkey.mobile

import android.content.ComponentName
import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * Quick Settings tile for pausing/resuming automatic flip-to-rear without opening the app.
 */
class RearFlipTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        syncTileVisual()
    }

    override fun onClick() {
        super.onClick()
        if (!hasRearDisplay() || !RearFlipRuntime.readPersistedFlipEnabled(this)) {
            syncTileVisual()
            return
        }
        val nextPaused = !RearFlipService.isFlipPaused(this)
        RearFlipService.setFlipPaused(this, nextPaused)
        RearFlipService.requestSetPaused(this, nextPaused)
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

        if (!RearFlipRuntime.readPersistedFlipEnabled(this)) {
            tile.state = Tile.STATE_UNAVAILABLE
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                tile.subtitle = "应用内已关闭"
            }
            tile.updateTile()
            return
        }

        val paused = RearFlipService.isFlipPaused(this)
        tile.state = if (paused) Tile.STATE_INACTIVE else Tile.STATE_ACTIVE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (paused) "已暂停" else "待命中"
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
