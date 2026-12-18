package com.alex.phonebridge;

import android.content.Context;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Public HTTPS URL for the local server.
 * Primary: Cloudflare quick tunnel via the bundled cloudflared binary. The tunnel is created in Java
 * and cloudflared gets edge IPs directly, because a static Go binary can't use Android's DNS.
 * Fallback: localtunnel.me, implemented in plain Java.
 */
public class Tunnel {
    public interface Listener { void onUrl(String baseUrl, String kind); void onDown(String why); }

    private final Context ctx;
    private final int port;
    private final Listener listener;
    private volatile boolean stopped;
    private volatile Process proc;
    private final List<Socket> ltSockets = new ArrayList<>();
    private Thread loop;

    public Tunnel(Context ctx, int port, Listener l) { this.ctx = ctx; this.port = port; this.listener = l; }

    public void start() {
        loop = new Thread(this::run, "tunnel");
        loop.setDaemon(true);
        loop.start();
    }

    public void stop() {
        stopped = true;
        Process p = proc;
        if (p != null) p.destroy();
        synchronized (ltSockets) { for (Socket s : ltSockets) try { s.close(); } catch (IOException ignored) {} }
        if (loop != null) loop.interrupt();
    }

    private void run() {
        int cfFails = 0;
        long backoff = 3000;
        boolean ltNoticeShown = false;
        while (!stopped) {
            boolean useLt = cfFails >= 2 && Bridge.localtunnelAllowed(ctx);
            if (cfFails >= 2 && !useLt && !ltNoticeShown) {
                Bridge.log("Cloudflare не подключается. Запасной localtunnel выключен в настройках, продолжаю пробовать Cloudflare");
                ltNoticeShown = true;
            }
            try {
                if (useLt) runLocaltunnel(); else runCloudflared();
                backoff = 3000;
            } catch (Exception e) {
                if (stopped) break;
                Bridge.log((useLt ? "localtunnel: " : "cloudflared: ") + e.getMessage());
                if (!useLt) cfFails++;
                else cfFails = 0; // try cloudflare again next time
            }
            if (stopped) break;
            listener.onDown("tunnel restarting");
            try { Thread.sleep(backoff); } catch (InterruptedException ignored) {}
            backoff = Math.min(backoff * 2, 60000);
        }
    }

    // ---------- HTTP helpers (Java networking uses Android DNS) ----------
    static String http(String method, String url, String body, Map<String, String> headers) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(15000);
        c.setReadTimeout(20000);
        if (headers != null) for (Map.Entry<String, String> e : headers.entrySet()) c.setRequestProperty(e.getKey(), e.getValue());
        if (body != null) {
            c.setDoOutput(true);
            try (OutputStream o = c.getOutputStream()) { o.write(body.getBytes(StandardCharsets.UTF_8)); }
        }
        int code = c.getResponseCode();
        InputStream in = code < 400 ? c.getInputStream() : c.getErrorStream();
        StringBuilder sb = new StringBuilder();
        if (in != null) try (BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String l;
            while ((l = r.readLine()) != null) sb.append(l).append('\n');
        }
        if (code >= 400) throw new IOException("HTTP " + code + " from " + new URL(url).getHost() + ": " + sb.toString().trim());
        return sb.toString();
    }

    // ---------- Cloudflare ----------
    private List<String> edges() {
        List<String> res = new ArrayList<>();
        for (String host : new String[]{"region1.v2.argotunnel.com", "region2.v2.argotunnel.com"}) {
            try {
                int n = 0;
                for (InetAddress a : InetAddress.getAllByName(host)) {
                    if (a instanceof Inet4Address && n++ < 3) res.add(a.getHostAddress() + ":7844");
                }
            } catch (Exception e) { Bridge.log("DNS " + host + ": " + e.getMessage()); }
        }
        if (res.isEmpty()) {
            res.add("198.41.192.7:7844");
            res.add("198.41.192.27:7844");
            res.add("198.41.200.13:7844");
            res.add("198.41.200.33:7844");
        }
        return res;
    }

    private void runCloudflared() throws Exception {
        Bridge.log("Создаю туннель Cloudflare…");
        java.util.HashMap<String, String> h = new java.util.HashMap<>();
        h.put("Content-Type", "application/json");
        h.put("User-Agent", "cloudflared/2026.11.0");
        JSONObject r = new JSONObject(http("POST", "https://api.trycloudflare.com/tunnel", "", h)).getJSONObject("result");
        String id = r.getString("id"), host = r.getString("hostname");
        JSONObject creds = new JSONObject()
                .put("AccountTag", r.getString("account_tag"))
                .put("TunnelSecret", r.getString("secret"))
                .put("TunnelID", id);

        String bin = ctx.getApplicationInfo().nativeLibraryDir + "/libcloudflared.so";
        List<String> cmd = new ArrayList<>();
        cmd.add(bin);
        cmd.add("tunnel");
        cmd.add("--no-autoupdate");
        cmd.add("--edge-ip-version"); cmd.add("4");
        cmd.add("--protocol"); cmd.add("http2");
        cmd.add("--metrics"); cmd.add("127.0.0.1:0");
        for (String e : edges()) { cmd.add("--edge"); cmd.add(e); }
        cmd.add("--url"); cmd.add("http://127.0.0.1:" + port);
        cmd.add("run");
        cmd.add("--credentials-contents"); cmd.add(creds.toString());
        cmd.add(id);

        ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
        pb.environment().put("HOME", ctx.getFilesDir().getAbsolutePath());
        pb.environment().put("TMPDIR", ctx.getCacheDir().getAbsolutePath());
        Process p = pb.start();
        proc = p;
        AtomicBoolean up = new AtomicBoolean(false);
        long t0 = System.currentTimeMillis();
        // watchdog: if not registered in 45 s, kill and let the loop retry/fallback
        Thread wd = new Thread(() -> {
            try { Thread.sleep(45000); } catch (InterruptedException ignored) { return; }
            if (!up.get()) { Bridge.log("cloudflared: не подключился за 45 с"); p.destroy(); }
        });
        wd.setDaemon(true);
        wd.start();
        try (BufferedReader rd = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = rd.readLine()) != null) {
                String l = line.replaceAll("^\\S+Z\\s+", "").trim();
                if (l.contains("Registered tunnel connection") && up.compareAndSet(false, true)) {
                    Bridge.log("Туннель Cloudflare готов");
                    listener.onUrl("https://" + host, "cloudflare");
                } else if (l.startsWith("ERR") || l.startsWith("WRN") || l.contains("error")) {
                    Bridge.log("cf: " + (l.length() > 160 ? l.substring(0, 160) : l));
                }
            }
        }
        wd.interrupt();
        int code = p.waitFor();
        proc = null;
        if (stopped) return;
        long alive = System.currentTimeMillis() - t0;
        throw new IOException("exited (code " + code + ") after " + (alive / 1000) + " s" + (up.get() ? "" : ", never connected"));
    }

    // ---------- localtunnel fallback ----------
    private void runLocaltunnel() throws Exception {
        Bridge.log("Пробую запасной туннель localtunnel…");
        JSONObject j = new JSONObject(http("GET", "https://localtunnel.me/?new", null, null));
        String url = j.getString("url");
        int rport = j.getInt("port");
        int max = Math.min(8, j.optInt("max_conn_count", 8));
        String host = j.optString("ip", "");
        if (host.isEmpty()) host = "localtunnel.me";
        final String rhost = host;
        AtomicBoolean announced = new AtomicBoolean(false);
        AtomicBoolean dead = new AtomicBoolean(false);
        List<Thread> ts = new ArrayList<>();
        for (int i = 0; i < max; i++) {
            Thread t = new Thread(() -> {
                int fails = 0;
                while (!stopped && !dead.get()) {
                    Socket remote = null, local = null;
                    try {
                        remote = new Socket();
                        remote.connect(new InetSocketAddress(rhost, rport), 15000);
                        synchronized (ltSockets) { ltSockets.add(remote); }
                        if (announced.compareAndSet(false, true)) {
                            Bridge.log("Туннель localtunnel готов");
                            listener.onUrl(url, "localtunnel");
                        }
                        fails = 0;
                        InputStream rin = remote.getInputStream();
                        int first = rin.read(); // blocks until a request arrives
                        if (first < 0) continue;
                        local = new Socket("127.0.0.1", port);
                        local.getOutputStream().write(first);
                        final Socket fr = remote, fl = local;
                        Thread up = new Thread(() -> pipe(fr, fl));
                        up.start();
                        pipe(fl, fr);
                        up.join(1000);
                    } catch (Exception e) {
                        if (++fails >= 5) dead.set(true);
                        try { Thread.sleep(1000L * fails); } catch (InterruptedException ignored) {}
                    } finally {
                        close(remote); close(local);
                        if (remote != null) synchronized (ltSockets) { ltSockets.remove(remote); }
                    }
                }
            }, "lt" + i);
            t.setDaemon(true);
            t.start();
            ts.add(t);
        }
        for (Thread t : ts) t.join();
        if (!stopped) throw new IOException("connections lost");
    }

    private static void pipe(Socket from, Socket to) {
        byte[] buf = new byte[16384];
        try {
            InputStream in = from.getInputStream();
            OutputStream out = to.getOutputStream();
            int n;
            while ((n = in.read(buf)) > 0) { out.write(buf, 0, n); out.flush(); }
        } catch (IOException ignored) {
        } finally {
            try { to.shutdownOutput(); } catch (IOException ignored) {}
        }
    }

    private static void close(Socket s) { if (s != null) try { s.close(); } catch (IOException ignored) {} }

    // ---------- ntfy: tells Claude the current URL ----------
    public static void publish(String topic, String message) {
        try {
            java.util.HashMap<String, String> h = new java.util.HashMap<>();
            h.put("Title", "phonebridge");
            h.put("Cache", "yes");
            http("POST", "https://ntfy.sh/" + topic, message, h);
        } catch (Exception e) {
            Bridge.log("ntfy: " + e.getMessage());
        }
    }
}
