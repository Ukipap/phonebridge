package com.alex.phonebridge;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Starts the bridge after a reboot or app update, if it was on. */
public class BootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) {
        boolean wasOn = Bridge.prefs(c).getBoolean("on", false);
        if (Bridge.autostart(c) && wasOn) {
            try { BridgeService.start(c); } catch (Throwable t) { Bridge.log("Autostart failed: " + t); }
        }
    }
}
