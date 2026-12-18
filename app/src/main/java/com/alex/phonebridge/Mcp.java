package com.alex.phonebridge;

import android.content.Context;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;
import java.util.Locale;

/** Minimal MCP (JSON-RPC over HTTP) server exposing phone-control tools. */
public class Mcp {
    private final Context ctx;

    public Mcp(Context ctx) { this.ctx = ctx; }

    // ---------- tool catalogue ----------
    private static JSONObject prop(String type, String desc) throws Exception {
        return new JSONObject().put("type", type).put("description", desc);
    }

    private static JSONObject tool(String name, String desc, Object[][] props, String... required) throws Exception {
        JSONObject p = new JSONObject();
        for (Object[] x : props) p.put((String) x[0], prop((String) x[1], (String) x[2]));
        JSONObject schema = new JSONObject().put("type", "object").put("properties", p);
        if (required.length > 0) schema.put("required", new JSONArray(required));
        return new JSONObject().put("name", name).put("description", desc).put("inputSchema", schema);
    }

    private static final String XY = "Coordinates are in screenshot pixels (image width " + Bridge.SHOT_W + ").";

    private JSONArray tools() throws Exception {
        Object[][] none = {};
        JSONArray a = new JSONArray();
        a.put(tool("screenshot", "Screenshot of the phone screen. " + XY, none));
        a.put(tool("ui_elements", "List visible UI elements (text, ids, click/edit flags) with center coordinates. Works even where screenshots are blocked. " + XY, none));
        a.put(tool("tap", "Tap a point. " + XY, new Object[][]{{"x", "number", "x"}, {"y", "number", "y"}}, "x", "y"));
        a.put(tool("tap_text", "Tap the element whose text or description matches (exact first, then contains).",
                new Object[][]{{"text", "string", "text to find"}, {"index", "integer", "which match, default 0"}}, "text"));
        a.put(tool("long_press", "Long-press a point. " + XY, new Object[][]{{"x", "number", "x"}, {"y", "number", "y"}, {"ms", "integer", "duration, default 800"}}, "x", "y"));
        a.put(tool("swipe", "Swipe between two points; to scroll down, swipe upward. " + XY,
                new Object[][]{{"x1", "number", ""}, {"y1", "number", ""}, {"x2", "number", ""}, {"y2", "number", ""}, {"ms", "integer", "duration, default 300"}}, "x1", "y1", "x2", "y2"));
        a.put(tool("type_text", "Type into the focused text field (tap the field first). Any language/emoji.",
                new Object[][]{{"text", "string", "text"}, {"replace", "boolean", "replace existing text"}, {"submit", "boolean", "press Enter/Send after"}}, "text"));
        a.put(tool("key", "Press: back, home, recents, notifications, quick_settings, lock, power_dialog, screenshot, enter, delete.",
                new Object[][]{{"key", "string", "key name"}}, "key"));
        a.put(tool("open_app", "Open an app by name (e.g. Telegram) or package.", new Object[][]{{"app", "string", "name or package"}}, "app"));
        a.put(tool("open_url", "Open a URL or deep link (https:, tel:, geo:, google maps links...).", new Object[][]{{"url", "string", "url"}}, "url"));
        a.put(tool("list_apps", "List installed launchable apps.", new Object[][]{{"filter", "string", "optional substring"}}));
        a.put(tool("status", "Foreground app, screen on/off, locked, orientation, battery.", none));
        a.put(tool("notifications", "Read current notifications.", none));
        a.put(tool("wake", "Turn the screen on.", none));
        a.put(tool("unlock", "Wake and unlock with the PIN saved in the app (or a given pin).", new Object[][]{{"pin", "string", "optional PIN"}}));
        a.put(tool("wait", "Wait some milliseconds (max 10000), e.g. for an app to load.", new Object[][]{{"ms", "integer", "milliseconds"}}, "ms"));
        return a;
    }

    // ---------- JSON-RPC ----------
    public String handle(String body) throws Exception {
        JSONObject req = new JSONObject(body);
        String method = req.optString("method");
        Object id = req.opt("id");
        if (id == null) return null; // notification
        JSONObject resp = new JSONObject().put("jsonrpc", "2.0").put("id", id);
        try {
            switch (method) {
                case "initialize": {
                    String pv = req.optJSONObject("params") != null
                            ? req.getJSONObject("params").optString("protocolVersion", "2025-06-18") : "2025-06-18";
                    resp.put("result", new JSONObject()
                            .put("protocolVersion", pv)
                            .put("capabilities", new JSONObject().put("tools", new JSONObject()))
                            .put("serverInfo", new JSONObject().put("name", "phonebridge").put("version", "1.0")));
                    break;
                }
                case "ping": resp.put("result", new JSONObject()); break;
                case "tools/list": resp.put("result", new JSONObject().put("tools", tools())); break;
                case "tools/call": {
                    JSONObject p = req.getJSONObject("params");
                    resp.put("result", call(p.getString("name"), p.optJSONObject("arguments") == null ? new JSONObject() : p.getJSONObject("arguments")));
                    break;
                }
                default:
                    resp.put("error", new JSONObject().put("code", -32601).put("message", "Method not found: " + method));
            }
        } catch (Exception e) {
            resp.put("error", new JSONObject().put("code", -32603).put("message", String.valueOf(e)));
        }
        return resp.toString();
    }

    private static JSONObject text(String s, boolean error) throws Exception {
        return new JSONObject()
                .put("content", new JSONArray().put(new JSONObject().put("type", "text").put("text", s)))
                .put("isError", error);
    }

    private JSONObject call(String name, JSONObject a) throws Exception {
        if (name.equals("wait")) {
            SystemClock.sleep(Math.min(10000, Math.max(0, a.optLong("ms", 1000))));
            return text("Waited.", false);
        }
        if (name.equals("notifications")) {
            NotifService n = NotifService.inst;
            if (n == null) return text("Notification access is not enabled in PhoneBridge.", true);
            List<String> l = n.list();
            return text(l.isEmpty() ? "No notifications." : String.join("\n", l), false);
        }
        ControlService c = ControlService.inst;
        if (c == null) return text("PhoneBridge accessibility service is not enabled on the phone.", true);
        // Never log the PIN or typed text: it can be a password, and the log is shown on screen and in logcat.
        String logged = name.equals("unlock") ? ""
                : name.equals("type_text") ? "(" + a.optString("text").length() + " символов)"
                : a.toString();
        Bridge.log("→ " + name + " " + logged);
        try {
            switch (name) {
                case "screenshot": {
                    String[] r = c.screenshot();
                    return new JSONObject().put("content", new JSONArray()
                            .put(new JSONObject().put("type", "image").put("data", r[0]).put("mimeType", "image/jpeg"))
                            .put(new JSONObject().put("type", "text").put("text", r[1]))).put("isError", false);
                }
                case "ui_elements": {
                    List<String> l = c.uiElements();
                    return text(l.isEmpty() ? "No elements found." : String.join("\n", l), false);
                }
                case "tap":
                    return text(c.tap(a.getDouble("x"), a.getDouble("y")) ? "Tapped." : "Tap failed.", false);
                case "tap_text": {
                    String r = c.tapText(a.getString("text"), a.optInt("index", 0));
                    return r == null ? text("No element matching \"" + a.getString("text") + "\".", true) : text(r, false);
                }
                case "long_press":
                    return text(c.longPress(a.getDouble("x"), a.getDouble("y"), a.optLong("ms", 800)) ? "Long-pressed." : "Failed.", false);
                case "swipe":
                    return text(c.swipe(a.getDouble("x1"), a.getDouble("y1"), a.getDouble("x2"), a.getDouble("y2"), a.optLong("ms", 300)) ? "Swiped." : "Swipe failed.", false);
                case "type_text": {
                    String r = c.typeText(a.getString("text"), a.optBoolean("replace", false), a.optBoolean("submit", false));
                    return r == null ? text("No focused text field — tap a field first.", true) : text(r, false);
                }
                case "key":
                    return text(c.global(a.getString("key")) ? "Pressed " + a.getString("key") + "." : "Key had no effect.", false);
                case "open_app": {
                    String pkg = c.openApp(a.getString("app"));
                    return pkg == null ? text("App not found: " + a.getString("app"), true) : text("Opened " + pkg + ".", false);
                }
                case "open_url":
                    c.openUrl(a.getString("url"));
                    return text("Opened.", false);
                case "list_apps": {
                    String f = a.optString("filter", "").toLowerCase(Locale.ROOT);
                    StringBuilder sb = new StringBuilder();
                    for (String[] x : c.apps()) {
                        if (f.isEmpty() || x[0].toLowerCase(Locale.ROOT).contains(f) || x[1].toLowerCase(Locale.ROOT).contains(f))
                            sb.append(x[0]).append(" — ").append(x[1]).append('\n');
                    }
                    return text(sb.length() == 0 ? "None." : sb.toString(), false);
                }
                case "status": return text(c.status(), false);
                case "wake": c.wake(); return text("Screen on: " + c.screenOn() + ", locked: " + c.locked(), false);
                case "unlock": {
                    String pin = a.optString("pin", "");
                    if (pin.isEmpty()) pin = Bridge.pin(ctx);
                    return text(c.unlock(pin), false);
                }
                default: return text("Unknown tool: " + name, true);
            }
        } catch (Exception e) {
            return text(e.getMessage() == null ? e.toString() : e.getMessage(), true);
        }
    }
}
