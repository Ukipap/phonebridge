package com.alex.phonebridge;

import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/** Quick Settings tile: one tap to turn the bridge on/off. */
public class BridgeTile extends TileService {
    @Override public void onStartListening() { refresh(); }

    @Override public void onClick() {
        if (BridgeService.running) BridgeService.stop(this); else BridgeService.start(this);
        getQsTile().setState(BridgeService.running ? Tile.STATE_INACTIVE : Tile.STATE_ACTIVE);
        getQsTile().updateTile();
    }

    private void refresh() {
        Tile t = getQsTile();
        if (t == null) return;
        t.setState(BridgeService.running ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        t.updateTile();
    }
}
