package com.alex.phonebridge;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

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

    /** Replaces the URL token and the ntfy topic. Old links and the old code stop working. */
    public static void resetSecrets(Context c) {
        prefs(c).edit()
                .putString("token", randHex(24))
                .putString("topic", "pb-" + randHex(16))
                .commit();
    }

    public static boolean autostart(Context c) { return prefs(c).getBoolean("autostart", true); }

    /** Fallback to localtunnel.me only if the user turned it on (it sees all traffic). Off by default. */
    public static boolean localtunnelAllowed(Context c) { return prefs(c).getBoolean("allow_lt", false); }

    // ---------- PIN, encrypted with a key that never leaves the Android Keystore ----------
    private static final String PIN_KEY = "phonebridge_pin";

    private static SecretKey pinKey() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (ks.containsAlias(PIN_KEY)) return ((KeyStore.SecretKeyEntry) ks.getEntry(PIN_KEY, null)).getSecretKey();
        KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        kg.init(new KeyGenParameterSpec.Builder(PIN_KEY, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build());
        return kg.generateKey();
    }

    public static void setPin(Context c, String pin) {
        SharedPreferences.Editor e = prefs(c).edit().remove("pin");
        if (pin == null || pin.isEmpty()) { e.remove("pin_enc").apply(); return; }
        try {
            Cipher ci = Cipher.getInstance("AES/GCM/NoPadding");
            ci.init(Cipher.ENCRYPT_MODE, pinKey());
            byte[] ct = ci.doFinal(pin.getBytes(StandardCharsets.UTF_8));
            e.putString("pin_enc", Base64.encodeToString(ci.getIV(), Base64.NO_WRAP) + ":"
                    + Base64.encodeToString(ct, Base64.NO_WRAP)).apply();
        } catch (Exception ex) {
            log("Не смог зашифровать PIN: " + ex.getClass().getSimpleName());
            e.putString("pin", pin).apply(); // keep it working rather than lose the PIN
        }
    }

    public static String pin(Context c) {
        SharedPreferences p = prefs(c);
        String legacy = p.getString("pin", null);
        if (legacy != null) { setPin(c, legacy); return legacy; } // migrates a PIN saved by older versions
        String enc = p.getString("pin_enc", null);
        if (enc == null) return "";
        try {
            String[] parts = enc.split(":", 2);
            Cipher ci = Cipher.getInstance("AES/GCM/NoPadding");
            ci.init(Cipher.DECRYPT_MODE, pinKey(), new GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP)));
            return new String(ci.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)), StandardCharsets.UTF_8);
        } catch (Exception ex) {
            log("Не смог расшифровать PIN: " + ex.getClass().getSimpleName());
            return "";
        }
    }
}
