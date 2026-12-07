package com.alex.phonebridge;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Tiny HTTP/1.1 server on 127.0.0.1 that serves the MCP endpoint. */
public class Http {
    public interface Handler { String handle(String body) throws Exception; }

    private final String path;
    private final Handler handler;
    private ServerSocket ss;
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private volatile boolean closed;

    public Http(String path, Handler handler) { this.path = path; this.handler = handler; }

    public void start(int port) throws IOException {
        ss = new ServerSocket();
        ss.setReuseAddress(true);
        ss.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port));
        Thread t = new Thread(() -> {
            while (!closed) {
                try { Socket s = ss.accept(); pool.execute(() -> serve(s)); }
                catch (IOException e) { if (!closed) Bridge.log("http accept: " + e.getMessage()); }
            }
        }, "http");
        t.setDaemon(true);
        t.start();
    }

    public void stop() {
        closed = true;
        try { if (ss != null) ss.close(); } catch (IOException ignored) {}
        pool.shutdownNow();
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') break;
            if (c != '\r') b.write(c);
            if (b.size() > 16384) throw new IOException("line too long");
        }
        if (c == -1 && b.size() == 0) return null;
        return b.toString("ISO-8859-1");
    }

    private static byte[] readN(InputStream in, int n) throws IOException {
        byte[] buf = new byte[n];
        int off = 0;
        while (off < n) {
            int r = in.read(buf, off, n - off);
            if (r < 0) throw new IOException("eof");
            off += r;
        }
        return buf;
    }

    private void serve(Socket s) {
        try (Socket sock = s) {
            sock.setSoTimeout(120000);
            InputStream in = new BufferedInputStream(sock.getInputStream());
            OutputStream out = sock.getOutputStream();
            String req = readLine(in);
            if (req == null) return;
            String[] parts = req.split(" ");
            if (parts.length < 2) { send(out, 400, "text/plain", "bad request"); return; }
            String method = parts[0], target = parts[1];
            int q = target.indexOf('?');
            if (q >= 0) target = target.substring(0, q);
            Map<String, String> h = new HashMap<>();
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                int c = line.indexOf(':');
                if (c > 0) h.put(line.substring(0, c).trim().toLowerCase(Locale.ROOT), line.substring(c + 1).trim());
            }
            byte[] body = new byte[0];
            if (h.containsKey("content-length")) {
                int n = Integer.parseInt(h.get("content-length"));
                if (n > 8 * 1024 * 1024) { send(out, 413, "text/plain", "too large"); return; }
                body = readN(in, n);
            } else if ("chunked".equalsIgnoreCase(h.get("transfer-encoding"))) {
                ByteArrayOutputStream b = new ByteArrayOutputStream();
                while (true) {
                    String sz = readLine(in);
                    if (sz == null) break;
                    int n = Integer.parseInt(sz.split(";")[0].trim(), 16);
                    if (n == 0) { readLine(in); break; }
                    b.write(readN(in, n));
                    readLine(in);
                }
                body = b.toByteArray();
            }

            if (target.equals("/health")) { send(out, 200, "text/plain", "ok"); return; }
            if (!target.equals(path)) { send(out, 404, "text/plain", "not found"); return; }
            if (method.equals("GET")) { send(out, 405, "text/plain", "use POST"); return; }
            if (!method.equals("POST")) { send(out, 405, "text/plain", "method not allowed"); return; }
            String resp = handler.handle(new String(body, StandardCharsets.UTF_8));
            if (resp == null) send(out, 202, "text/plain", "");
            else send(out, 200, "application/json", resp);
        } catch (Exception e) {
            Bridge.log("http: " + e);
        }
    }

    private static void send(OutputStream out, int code, String type, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        String reason = code == 200 ? "OK" : code == 202 ? "Accepted" : code == 404 ? "Not Found" : "Error";
        String head = "HTTP/1.1 " + code + " " + reason + "\r\nContent-Type: " + type + "; charset=utf-8\r\nContent-Length: "
                + b.length + "\r\nConnection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.ISO_8859_1));
        out.write(b);
        out.flush();
    }
}
