package com.alice.companion

import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

class AliceTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        val intent = Intent(this, AliceVoiceService::class.java).apply {
            action = if (AliceVoiceService.isRunning) AliceVoiceService.ACTION_STOP else AliceVoiceService.ACTION_START
        }
        try {
            if (AliceVoiceService.isRunning) {
                startService(intent)
                refreshTile(false)
            } else {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(intent)
                } else {
                    startService(intent)
                }
                refreshTile(true)
            }
        } catch (_: Exception) {
            // Fallback on Android 14+ if background mic FGS requires opening Activity first
            val open = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            @Suppress("DEPRECATION")
            startActivityAndCollapse(open)
        }
    }

    private fun refreshTile(forceActive: Boolean = AliceVoiceService.isRunning) {
        qsTile?.apply {
            state = if (forceActive) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            label = if (forceActive) "อลิสกำลังฟัง" else "คุยกับอลิส"
            updateTile()
        }
    }
}
