package com.nuviorelay.service

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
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
        } else {
            RelayForegroundService.start(this)
        }
        syncTile()
    }

    private fun syncTile() {
        val tile = qsTile ?: return
        val state = RelayApp.instance.serviceState.value
        when (state) {
            RelayServiceState.RUNNING -> {
                tile.state = Tile.STATE_ACTIVE
                tile.label = "Nuvio Relay"
                val ip = RelayApp.instance.networkGuard.state.value.lanIpv4
                tile.subtitle = ip?.let { "$it:${RelayApp.instance.configStore.current().gatewayPort}" } ?: "Running"
            }
            RelayServiceState.STARTING -> {
                tile.state = Tile.STATE_ACTIVE
                tile.label = "Nuvio Relay"
                tile.subtitle = "Starting…"
            }
            else -> {
                tile.state = Tile.STATE_INACTIVE
                tile.label = "Nuvio Relay"
                tile.subtitle = "Off"
            }
        }
        tile.updateTile()
    }
}
