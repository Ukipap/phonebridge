package com.alex.phonebridge;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.service.quicksettings.TileService;
import android.content.ComponentName;

/** Foreground service: local MCP server + public tunnel. */
public class BridgeService extends Service {
    public static volatile boolean running;
    public static volatile String publicUrl;   // full URL incl. secret path
    public static volatile String tunnelKind = "";

    private static final String CH = "bridge";
    private static final String ACTION_STOP = "stop";
    private static final long REPUBLISH_MS = 4 * 3600 * 1000L;

    private Http http;
    private Tunnel tunnel;
    private PowerManager.WakeLock wl;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable republish = new Runnable() {
        @Override public void run() {
            String u = publicUrl;
            if (u != null) new Thread(() -> Tunnel.publish(Bridge.topic(BridgeService.this), u)).start();
            main.postDelayed(this, REPUBLISH_MS);
        }
    };

    public static void start(Context c) {
        Bridge.prefs(c).edit().putBoolean("on", true).apply();
        c.startForegroundService(new Intent(c, BridgeService.class));
    }

    public static void stop(Context c) {
        Bridge.prefs(c).edit().putBoolean("on", false).apply();
        c.startService(new Intent(c, BridgeService.class).setAction(ACTION_STOP));
    }

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            Bridge.prefs(this).edit().putBoolean("on", false).apply();
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }
        startForeground(1, notification("Запускаю…"));
        if (!running) begin();
        return START_STICKY;
    }

    private void begin() {
        running = true;
        refreshTile();
        Bridge.log("Сервер запускается");
        wl = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "phonebridge:server");
        wl.acquire();
        String token = Bridge.token(this);
        Mcp mcp = new Mcp(this);
        http = new Http("/mcp/" + token, mcp::handle);
        try {
            http.start(Bridge.PORT);
        } catch (Exception e) {
            Bridge.log("Не смог открыть порт: " + e.getMessage());
        }
        tunnel = new Tunnel(this, Bridge.PORT, new Tunnel.Listener() {
            @Override public void onUrl(String base, String kind) {
                publicUrl = base + "/mcp/" + token;
                tunnelKind = kind;
                update("Работает (" + kind + ")");
                Tunnel.publish(Bridge.topic(BridgeService.this), publicUrl);
            }
            @Override public void onDown(String why) {
                publicUrl = null;
                update("Переподключаюсь…");
            }
        });
        tunnel.start();
        main.postDelayed(republish, REPUBLISH_MS);
    }

    @Override public void onDestroy() {
        running = false;
        publicUrl = null;
        main.removeCallbacks(republish);
        if (tunnel != null) tunnel.stop();
        if (http != null) http.stop();
        if (wl != null && wl.isHeld()) wl.release();
        new Thread(() -> Tunnel.publish(Bridge.topic(this), "offline")).start();
        Bridge.log("Сервер остановлен");
        refreshTile();
        super.onDestroy();
    }

    private void refreshTile() {
        try { TileService.requestListeningState(this, new ComponentName(this, BridgeTile.class)); } catch (Throwable ignored) {}
    }

    private void update(String text) {
        getSystemService(NotificationManager.class).notify(1, notification(text));
    }

    private Notification notification(String text) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm.getNotificationChannel(CH) == null) {
            nm.createNotificationChannel(new NotificationChannel(CH, "PhoneBridge", NotificationManager.IMPORTANCE_LOW));
        }
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent stop = PendingIntent.getService(this, 1, new Intent(this, BridgeService.class).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent copy = PendingIntent.getBroadcast(this, 2, new Intent(this, CopyReceiver.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder b = new Notification.Builder(this, CH)
                .setSmallIcon(R.drawable.ic_tile)
                .setContentTitle("PhoneBridge")
                .setContentText(text)
                .setContentIntent(open)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(null, "Стоп", stop).build());
        if (publicUrl != null) b.addAction(new Notification.Action.Builder(null, "Скопировать ссылку", copy).build());
        return b.build();
    }
}
