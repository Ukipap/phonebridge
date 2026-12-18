package com.alex.phonebridge;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.app.KeyguardManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Path;
import android.graphics.Point;
import android.graphics.Rect;
import android.hardware.HardwareBuffer;
import android.hardware.display.DisplayManager;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Bundle;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Base64;
import android.view.Display;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Accessibility service that does the actual phone control. */
public class ControlService extends AccessibilityService {
    public static volatile ControlService inst;

    private volatile String lastPkg = "", lastClass = "";

    @Override protected void onServiceConnected() {
        inst = this;
        Bridge.log("Спец. возможности подключены");
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent e) {
        if (e.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && e.getPackageName() != null) {
            lastPkg = e.getPackageName().toString();
            lastClass = e.getClassName() == null ? "" : e.getClassName().toString();
        }
    }

    @Override public void onInterrupt() {}

    @Override public void onDestroy() {
        if (inst == this) inst = null;
        super.onDestroy();
    }

    // ---------- geometry ----------
    public Point screen() {
        Display d = getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
        Point p = new Point();
        d.getRealSize(p); // current orientation
        return p;
    }

    public float scale() { return screen().x / (float) Bridge.SHOT_W; }

    private float[] toReal(double x, double y) {
        float k = scale();
        Point s = screen();
        float rx = (float) Math.max(0, Math.min(s.x - 1, x * k));
        float ry = (float) Math.max(0, Math.min(s.y - 1, y * k));
        return new float[]{rx, ry};
    }

    // ---------- gestures ----------
    private boolean gesture(Path path, long durMs) {
        GestureDescription g = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, 0, Math.max(1, durMs)))
                .build();
        CountDownLatch latch = new CountDownLatch(1);
        AtomicBoolean ok = new AtomicBoolean(false);
        boolean sent = dispatchGesture(g, new GestureResultCallback() {
            @Override public void onCompleted(GestureDescription d) { ok.set(true); latch.countDown(); }
            @Override public void onCancelled(GestureDescription d) { latch.countDown(); }
        }, null);
        if (!sent) return false;
        try { latch.await(durMs + 3000, TimeUnit.MILLISECONDS); } catch (InterruptedException ignored) {}
        return ok.get();
    }

    private boolean tapReal(float x, float y) {
        Path p = new Path();
        p.moveTo(x, y);
        return gesture(p, 60);
    }

    public boolean tap(double x, double y) {
        float[] r = toReal(x, y);
        return tapReal(r[0], r[1]);
    }

    public boolean longPress(double x, double y, long ms) {
        float[] r = toReal(x, y);
        Path p = new Path();
        p.moveTo(r[0], r[1]);
        return gesture(p, ms);
    }

    public boolean swipe(double x1, double y1, double x2, double y2, long ms) {
        float[] a = toReal(x1, y1), b = toReal(x2, y2);
        Path p = new Path();
        p.moveTo(a[0], a[1]);
        p.lineTo(b[0], b[1]);
        return gesture(p, ms);
    }

    // ---------- screenshot ----------
    /** Returns {base64Jpeg, info} or throws with a readable message. */
    public String[] screenshot() throws Exception {
        for (int attempt = 0; attempt < 3; attempt++) {
            CountDownLatch latch = new CountDownLatch(1);
            AtomicReference<Bitmap> bmp = new AtomicReference<>();
            AtomicInteger err = new AtomicInteger(-1);
            takeScreenshot(Display.DEFAULT_DISPLAY, getMainExecutor(), new TakeScreenshotCallback() {
                @Override public void onSuccess(ScreenshotResult r) {
                    try {
                        HardwareBuffer hb = r.getHardwareBuffer();
                        Bitmap hw = Bitmap.wrapHardwareBuffer(hb, r.getColorSpace());
                        if (hw != null) bmp.set(hw.copy(Bitmap.Config.ARGB_8888, false));
                        hb.close();
                    } catch (Throwable t) { Bridge.log("screenshot copy: " + t); }
                    latch.countDown();
                }
                @Override public void onFailure(int code) { err.set(code); latch.countDown(); }
            });
            latch.await(5, TimeUnit.SECONDS);
            Bitmap b = bmp.get();
            if (b != null) {
                int w = b.getWidth(), h = b.getHeight();
                int th = Math.round(h * (Bridge.SHOT_W / (float) w));
                Bitmap s = Bitmap.createScaledBitmap(b, Bridge.SHOT_W, th, true);
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                s.compress(Bitmap.CompressFormat.JPEG, 70, out);
                b.recycle(); s.recycle();
                String info = "Screen " + w + "x" + h + ", image " + Bridge.SHOT_W + "x" + th
                        + ". Coordinates for tap/swipe use the image's pixels.";
                return new String[]{Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP), info};
            }
            int code = err.get();
            if (code == 3) { SystemClock.sleep(400); continue; } // too frequent, retry
            String why;
            switch (code) {
                case 1: why = "internal error"; break;
                case 2: why = "no accessibility access"; break;
                case 4: why = "invalid display"; break;
                case 5: why = "secure window on screen (lock screen, banking app...) — use ui_elements"; break;
                default: why = "error code " + code;
            }
            throw new Exception("Screenshot failed: " + why);
        }
        throw new Exception("Screenshot failed: rate limited");
    }

    // ---------- UI tree ----------
    private List<AccessibilityNodeInfo> roots() {
        List<AccessibilityNodeInfo> res = new ArrayList<>();
        try {
            List<AccessibilityWindowInfo> ws = getWindows();
            for (AccessibilityWindowInfo w : ws) {
                AccessibilityNodeInfo r = w.getRoot();
                if (r != null) res.add(r);
            }
        } catch (Throwable ignored) {}
        if (res.isEmpty()) {
            AccessibilityNodeInfo r = getRootInActiveWindow();
            if (r != null) res.add(r);
        }
        return res;
    }

    private interface Visitor { void visit(AccessibilityNodeInfo n); }

    private void walk(AccessibilityNodeInfo n, Visitor v, int depth) {
        if (n == null || depth > 60) return;
        if (!n.isVisibleToUser()) return;
        v.visit(n);
        for (int i = 0; i < n.getChildCount(); i++) walk(n.getChild(i), v, depth + 1);
    }

    private static String label(AccessibilityNodeInfo n) {
        CharSequence t = n.getText(), d = n.getContentDescription();
        String s = t != null && t.length() > 0 ? t.toString() : (d != null ? d.toString() : "");
        return s.replace('\n', ' ').trim();
    }

    public List<String> uiElements() {
        List<String> out = new ArrayList<>();
        float k = scale();
        for (AccessibilityNodeInfo root : roots()) {
            walk(root, n -> {
                if (out.size() >= 400) return;
                String lab = label(n);
                boolean click = n.isClickable() || n.isLongClickable();
                boolean edit = n.isEditable();
                if (lab.isEmpty() && !click && !edit) return;
                Rect r = new Rect();
                n.getBoundsInScreen(r);
                if (r.width() < 2 || r.height() < 2) return;
                String cls = n.getClassName() == null ? "" : n.getClassName().toString();
                cls = cls.substring(cls.lastIndexOf('.') + 1);
                String id = n.getViewIdResourceName();
                id = id == null ? "" : " #" + id.substring(id.lastIndexOf('/') + 1);
                List<String> fl = new ArrayList<>();
                if (click) fl.add("click");
                if (edit) fl.add("edit");
                if (n.isChecked()) fl.add("checked");
                if (n.isSelected()) fl.add("selected");
                if (n.isFocused()) fl.add("focused");
                if (lab.length() > 80) lab = lab.substring(0, 80) + "…";
                out.add(String.format(Locale.US, "(%d,%d) %s%s%s%s",
                        Math.round(r.centerX() / k), Math.round(r.centerY() / k), cls, id,
                        lab.isEmpty() ? "" : " \"" + lab + "\"",
                        fl.isEmpty() ? "" : " [" + String.join(",", fl) + "]"));
            }, 0);
        }
        return out;
    }

    /** Finds visible nodes whose text/description matches; exact match first, then contains. */
    private List<AccessibilityNodeInfo> find(String q, boolean exactOnly) {
        String ql = q.toLowerCase(Locale.ROOT);
        List<AccessibilityNodeInfo> exact = new ArrayList<>(), part = new ArrayList<>();
        for (AccessibilityNodeInfo root : roots()) {
            walk(root, n -> {
                String lab = label(n).toLowerCase(Locale.ROOT);
                if (lab.isEmpty()) return;
                if (lab.equals(ql)) exact.add(n);
                else if (!exactOnly && lab.contains(ql)) part.add(n);
            }, 0);
        }
        exact.addAll(part);
        return exact;
    }

    public String tapText(String q, int index) {
        List<AccessibilityNodeInfo> ns = find(q, false);
        if (ns.isEmpty()) return null;
        AccessibilityNodeInfo n = ns.get(Math.min(Math.max(index, 0), ns.size() - 1));
        Rect r = new Rect();
        n.getBoundsInScreen(r);
        tapReal(r.exactCenterX(), r.exactCenterY());
        float k = scale();
        return "Tapped \"" + label(n) + "\" at (" + Math.round(r.centerX() / k) + "," + Math.round(r.centerY() / k) + ")"
                + (ns.size() > 1 ? " — " + ns.size() + " matches, used #" + Math.min(index, ns.size() - 1) : "");
    }

    // ---------- text ----------
    private AccessibilityNodeInfo focusedInput() {
        AccessibilityNodeInfo f = findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (f != null) return f;
        AtomicReference<AccessibilityNodeInfo> found = new AtomicReference<>();
        for (AccessibilityNodeInfo root : roots()) {
            walk(root, n -> { if (found.get() == null && n.isEditable() && n.isFocused()) found.set(n); }, 0);
        }
        return found.get();
    }

    public String typeText(String text, boolean replace, boolean submit) {
        AccessibilityNodeInfo f = focusedInput();
        if (f == null) return null;
        String cur = "";
        if (!replace && !f.isShowingHintText() && f.getText() != null) cur = f.getText().toString();
        Bundle b = new Bundle();
        b.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, cur + text);
        boolean ok = f.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b);
        if (!ok) {
            ClipboardManager cm = getSystemService(ClipboardManager.class);
            cm.setPrimaryClip(ClipData.newPlainText("pb", text));
            ok = f.performAction(AccessibilityNodeInfo.ACTION_PASTE);
            cm.clearPrimaryClip(); // don't leave the typed text (maybe a password) in the clipboard
        }
        if (submit) {
            SystemClock.sleep(150);
            f.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId());
        }
        return ok ? "Typed." : "Field found but typing was refused by the app.";
    }

    public boolean enter() {
        AccessibilityNodeInfo f = focusedInput();
        return f != null && f.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId());
    }

    public boolean backspace() {
        AccessibilityNodeInfo f = focusedInput();
        if (f == null || f.getText() == null || f.isShowingHintText()) return false;
        String t = f.getText().toString();
        if (t.isEmpty()) return true;
        Bundle b = new Bundle();
        b.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, t.substring(0, t.length() - 1));
        return f.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b);
    }

    public boolean global(String key) {
        switch (key.toLowerCase(Locale.ROOT)) {
            case "back": return performGlobalAction(GLOBAL_ACTION_BACK);
            case "home": return performGlobalAction(GLOBAL_ACTION_HOME);
            case "recents": return performGlobalAction(GLOBAL_ACTION_RECENTS);
            case "notifications": return performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS);
            case "quick_settings": return performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS);
            case "lock": return performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN);
            case "power_dialog": return performGlobalAction(GLOBAL_ACTION_POWER_DIALOG);
            case "screenshot": return performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT);
            case "enter": return enter();
            case "delete": case "backspace": return backspace();
            default: throw new IllegalArgumentException("Unknown key: " + key);
        }
    }

    // ---------- apps ----------
    public List<String[]> apps() {
        PackageManager pm = getPackageManager();
        Intent i = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        List<String[]> res = new ArrayList<>();
        for (ResolveInfo ri : pm.queryIntentActivities(i, 0)) {
            res.add(new String[]{ri.loadLabel(pm).toString(), ri.activityInfo.packageName});
        }
        Collections.sort(res, (a, b) -> a[0].compareToIgnoreCase(b[0]));
        return res;
    }

    public String openApp(String q) {
        PackageManager pm = getPackageManager();
        String pkg = null;
        if (pm.getLaunchIntentForPackage(q) != null) pkg = q;
        else {
            String ql = q.toLowerCase(Locale.ROOT);
            for (String[] a : apps()) if (a[0].toLowerCase(Locale.ROOT).equals(ql)) { pkg = a[1]; break; }
            if (pkg == null) for (String[] a : apps()) if (a[0].toLowerCase(Locale.ROOT).contains(ql)) { pkg = a[1]; break; }
        }
        if (pkg == null) return null;
        Intent li = pm.getLaunchIntentForPackage(pkg);
        li.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        startActivity(li);
        return pkg;
    }

    public void openUrl(String url) {
        Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        startActivity(i);
    }

    // ---------- status ----------
    public boolean locked() { return getSystemService(KeyguardManager.class).isKeyguardLocked(); }
    public boolean screenOn() { return getSystemService(PowerManager.class).isInteractive(); }

    public String status() {
        Intent bat = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        int level = getSystemService(BatteryManager.class).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
        int plugged = bat == null ? 0 : bat.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
        AccessibilityNodeInfo root = getRootInActiveWindow();
        String pkg = root != null && root.getPackageName() != null ? root.getPackageName().toString() : lastPkg;
        Point s = screen();
        return "Foreground app: " + pkg + (pkg.equals(lastPkg) && !lastClass.isEmpty() ? " (" + lastClass + ")" : "")
                + "\nScreen: " + (screenOn() ? "on" : "off") + ", " + (locked() ? "LOCKED" : "unlocked")
                + ", " + s.x + "x" + s.y + (s.x > s.y ? " (landscape)" : " (portrait)")
                + "\nBattery: " + level + "%" + (plugged != 0 ? " (charging)" : "");
    }

    // ---------- wake / unlock ----------
    @SuppressWarnings("deprecation")
    public void wake() {
        if (screenOn()) return;
        PowerManager pm = getSystemService(PowerManager.class);
        PowerManager.WakeLock wl = pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                | PowerManager.ACQUIRE_CAUSES_WAKEUP | PowerManager.ON_AFTER_RELEASE, "phonebridge:wake");
        wl.acquire(4000);
        SystemClock.sleep(500);
    }

    private AccessibilityNodeInfo digitNode(char c) {
        String d = String.valueOf(c);
        AtomicReference<AccessibilityNodeInfo> best = new AtomicReference<>();
        for (AccessibilityNodeInfo root : roots()) {
            walk(root, n -> {
                if (best.get() != null) return;
                CharSequence t = n.getText(), ds = n.getContentDescription();
                boolean match = (t != null && t.toString().trim().equals(d)) || (ds != null && ds.toString().trim().equals(d));
                if (match && (n.isClickable() || (n.getParent() != null && n.getParent().isClickable()))) best.set(n);
            }, 0);
        }
        return best.get();
    }

    public String unlock(String pin) {
        wake();
        if (!locked()) return "Already unlocked.";
        // Ask the system to show the PIN pad (works without swiping on most phones)
        Intent wi = new Intent(this, WakeActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try { startActivity(wi); } catch (Throwable t) { Bridge.log("WakeActivity: " + t); }
        SystemClock.sleep(900);
        if (pin == null || pin.isEmpty()) return locked() ? "Locked, and no PIN is saved in the app." : "Unlocked.";
        if (digitNode(pin.charAt(0)) == null) {
            Point s = screen();
            Path p = new Path();
            p.moveTo(s.x / 2f, s.y * 0.85f);
            p.lineTo(s.x / 2f, s.y * 0.25f);
            gesture(p, 300);
            SystemClock.sleep(700);
        }
        for (char c : pin.toCharArray()) {
            AccessibilityNodeInfo n = digitNode(c);
            if (n == null) return "PIN pad not found on screen (still " + (locked() ? "locked" : "unlocked") + ").";
            Rect r = new Rect();
            n.getBoundsInScreen(r);
            tapReal(r.exactCenterX(), r.exactCenterY());
            SystemClock.sleep(70);
        }
        SystemClock.sleep(700);
        if (locked()) {
            for (String q : new String[]{"Enter", "OK", "Done", "Ввод", "Готово", "Confirm"}) {
                List<AccessibilityNodeInfo> ns = find(q, true);
                if (!ns.isEmpty()) {
                    Rect r = new Rect();
                    ns.get(0).getBoundsInScreen(r);
                    tapReal(r.exactCenterX(), r.exactCenterY());
                    SystemClock.sleep(800);
                    break;
                }
            }
        }
        return locked() ? "Still locked — PIN may be wrong or the pad layout is unusual." : "Unlocked.";
    }
}
