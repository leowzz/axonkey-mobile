package com.axonkey.mobile

import android.content.ComponentName
import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.view.Display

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
        if (!hasRearDisplay() || !RearFlipService.isFlipFeatureEnabled(this)) {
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

        if (!RearFlipService.isFlipFeatureEnabled(this)) {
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
        for (display in dm.displays) {
            val id = display.displayId
            if (id != Display.DEFAULT_DISPLAY && id >= 0 && display.flags and Display.FLAG_PRESENTATION != 0) {
                return true
            }
        }
        return false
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
