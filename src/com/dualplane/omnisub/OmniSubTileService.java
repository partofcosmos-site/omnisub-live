package com.dualplane.omnisub;

import android.app.PendingIntent;
import android.content.Intent;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/**
 * 1-Tap Samsung Quick Settings Tile for OmniSub Live.
 * Tap when off -> opens MainActivity to start live subtitles immediately.
 * Tap when on  -> stops floating subtitle pill cleanly.
 */
public class OmniSubTileService extends TileService {
    @Override
    public void onStartListening() {
        super.onStartListening();
        Tile t = getQsTile();
        if (t != null) {
            t.setState(OmniSubService.isRunning ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
            t.setLabel("OmniSub Live");
            t.updateTile();
        }
    }

    @Override
    public void onClick() {
        super.onClick();
        if (OmniSubService.isRunning) {
            Intent stop = new Intent(this, OmniSubService.class).setAction(OmniSubService.ACTION_STOP);
            startService(stop);
            Tile t = getQsTile();
            if (t != null) {
                t.setState(Tile.STATE_INACTIVE);
                t.updateTile();
            }
        } else {
            Intent launch = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra("auto_start", true);
            if (Build.VERSION.SDK_INT >= 34) {
                PendingIntent pi = PendingIntent.getActivity(
                    this, 99, launch, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
                );
                startActivityAndCollapse(pi);
            } else {
                startActivityAndCollapse(launch);
            }
        }
    }
}
