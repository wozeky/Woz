package com.nuviorelay.service

import android.annotation.SuppressLint
import android.app.ForegroundServiceStartNotAllowedException
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.nuviorelay.MainActivity
import com.nuviorelay.R
import com.nuviorelay.RelayApp
import com.nuviorelay.RelayServiceState

class RelayTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        syncTile()
    }

    override fun onClick() {
        super.onClick()
        val state = RelayApp.instance.serviceState.value
        if (state == RelayServiceState.RUNNING || state == RelayServiceState.STARTING) {
            RelayForegroundService.stop(this)
            syncTile()
        } else {
            unlockAndRun {
                try {
                    val started = RelayForegroundService.start(this)
                    if (!started) {
                        openMainActivityFallback()
                    }
                } catch (e: Exception) {
                    val isFgsDenied = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                        e is ForegroundServiceStartNotAllowedException) ||
                        e is IllegalStateException
                    if (isFgsDenied) {
                        RelayApp.instance.diagnostics.warn(
                            "TileService",
                            "FGS start blocked from Quick Settings tile; opening MainActivity"
                        )
                        openMainActivityFallback()
                    } else {
                        RelayApp.instance.diagnostics.error(
                            "TileService",
                            "Tile start failed: ${e.message}"
                        )
                    }
                }
                syncTile()
            }
        }
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun openMainActivityFallback() {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val pi = PendingIntent.getActivity(
                    this,
                    0,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                startActivityAndCollapse(pi)
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(intent)
            }
        } catch (_: Exception) {
        }
    }

    private fun syncTile() {
        val tile = qsTile ?: return
        val app = RelayApp.instance
        val localized = app.localizedContext(this)
        val state = app.serviceState.value
        tile.label = localized.getString(R.string.tile_label)
        when (state) {
            RelayServiceState.RUNNING -> {
                tile.state = Tile.STATE_ACTIVE
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val ip = app.networkGuard.state.value.lanIpv4
                    tile.subtitle = ip?.let { "$it:${app.configStore.current().gatewayPort}" }
                        ?: localized.getString(R.string.tile_state_running)
                }
            }
            RelayServiceState.STARTING -> {
                tile.state = Tile.STATE_ACTIVE
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    tile.subtitle = localized.getString(R.string.tile_state_starting)
                }
            }
            else -> {
                tile.state = Tile.STATE_INACTIVE
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    tile.subtitle = localized.getString(R.string.tile_state_off)
                }
            }
        }
        tile.updateTile()
    }
}
