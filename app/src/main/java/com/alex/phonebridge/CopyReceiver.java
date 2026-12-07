package com.alex.phonebridge;

import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.widget.Toast;

/** Notification "Copy link" button. */
public class CopyReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) {
        String url = BridgeService.publicUrl;
        if (url == null) return;
        c.getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("PhoneBridge", url));
        Toast.makeText(c, "Ссылка скопирована", Toast.LENGTH_SHORT).show();
    }
}
