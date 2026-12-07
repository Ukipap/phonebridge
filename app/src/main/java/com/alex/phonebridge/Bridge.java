package com.alex.phonebridge;

import android.content.Context;
import android.content.SharedPreferences;

import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

/** Shared settings and an in-memory log. */
public final class Bridge {
    public static final int PORT = 8765;
    public static final int SHOT_W = 720; // screenshot width sent to Claude; all coordinates use this space

    private static final ArrayDeque<String> LOG = new ArrayDeque<>();
    private static final SimpleDateFormat TF = new SimpleDateFormat("HH:mm:ss", Locale.US);

    private Bridge() {}

    public static synchronized void log(String msg) {
        String line = TF.format(new Date()) + " " + msg;
        android.util.Log.i("PhoneBridge", msg);
        LOG.addLast(line);
        while (LOG.size() > 200) LOG.removeFirst();
    }

    public static synchronized String logText(int lines) {
        StringBuilder sb = new StringBuilder();
        int skip = Math.max(0, LOG.size() - lines), i = 0;
        for (String l : LOG) { if (i++ >= skip) sb.append(l).append('\n'); }
        return sb.toString();
    }

    public static SharedPreferences prefs(Context c) {
        return c.getApplicationContext().getSharedPreferences("bridge", Context.MODE_PRIVATE);
    }

    private static String randHex(int bytes) {
        byte[] b = new byte[bytes];
        new SecureRandom().nextBytes(b);
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    /** Secret part of the URL path. */
    public static String token(Context c) {
        SharedPreferences p = prefs(c);
        String t = p.getString("token", null);
        if (t == null) { t = randHex(24); p.edit().putString("token", t).apply(); }
        return t;
    }

    /** Secret ntfy.sh topic where the current URL is published, so Claude can find it. */
    public static String topic(Context c) {
        SharedPreferences p = prefs(c);
        String t = p.getString("topic", null);
        if (t == null) { t = "pb-" + randHex(16); p.edit().putString("topic", t).apply(); }
        return t;
    }

    public static String pin(Context c) { return prefs(c).getString("pin", ""); }
    public static boolean autostart(Context c) { return prefs(c).getBoolean("autostart", true); }
}
