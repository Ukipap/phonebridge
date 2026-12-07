package com.alex.phonebridge;

import android.app.Notification;
import android.os.Bundle;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** Lets Claude read current notifications. */
public class NotifService extends NotificationListenerService {
    public static volatile NotifService inst;

    @Override public void onListenerConnected() { inst = this; }
    @Override public void onListenerDisconnected() { if (inst == this) inst = null; }

    public List<String> list() {
        List<String> out = new ArrayList<>();
        SimpleDateFormat f = new SimpleDateFormat("HH:mm", Locale.US);
        StatusBarNotification[] arr = getActiveNotifications();
        if (arr == null) return out;
        for (StatusBarNotification sbn : arr) {
            Bundle ex = sbn.getNotification().extras;
            CharSequence title = ex.getCharSequence(Notification.EXTRA_TITLE);
            CharSequence text = ex.getCharSequence(Notification.EXTRA_BIG_TEXT);
            if (text == null) text = ex.getCharSequence(Notification.EXTRA_TEXT);
            if (title == null && text == null) continue;
            if (sbn.getPackageName().equals(getPackageName())) continue;
            out.add(f.format(new Date(sbn.getPostTime())) + " " + sbn.getPackageName() + ": "
                    + (title == null ? "" : title) + " — " + (text == null ? "" : text.toString().replace('\n', ' ')));
        }
        return out;
    }
}
