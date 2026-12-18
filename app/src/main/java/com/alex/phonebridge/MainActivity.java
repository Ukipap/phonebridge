package com.alex.phonebridge;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/** One screen: big start button, setup checklist, settings, log. */
public class MainActivity extends Activity {
    private TextView status, log, codeView;
    private Button main, accBtn, notifBtn, batBtn;
    private final Handler h = new Handler(Looper.getMainLooper());
    private final Runnable tick = new Runnable() {
        @Override public void run() { refresh(); h.postDelayed(this, 1000); }
    };

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private Button button(LinearLayout root, String text, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setOnClickListener(l);
        root.addView(b, new LinearLayout.LayoutParams(-1, -2));
        return b;
    }

    private TextView label(LinearLayout root, String text, int sp, boolean bold) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(sp);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setPadding(0, dp(12), 0, dp(4));
        root.addView(t);
        return t;
    }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        ScrollView sv = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(18), dp(24), dp(18), dp(24));
        sv.addView(root);
        setContentView(sv);

        label(root, "PhoneBridge", 26, true);
        status = label(root, "", 15, false);

        main = new Button(this);
        main.setTextSize(22);
        main.setAllCaps(false);
        main.setPadding(0, dp(18), 0, dp(18));
        main.setOnClickListener(v -> {
            if (BridgeService.running) BridgeService.stop(this); else BridgeService.start(this);
            h.postDelayed(this::refresh, 300);
        });
        LinearLayout.LayoutParams mp = new LinearLayout.LayoutParams(-1, -2);
        mp.setMargins(0, dp(12), 0, dp(12));
        root.addView(main, mp);

        button(root, "Скопировать ссылку", v -> {
            if (BridgeService.publicUrl == null) toast("Ссылки ещё нет");
            else copy(BridgeService.publicUrl, "Ссылка скопирована");
        });

        label(root, "Код для Claude (отправить один раз)", 15, true);
        codeView = label(root, Bridge.topic(this), 14, false);
        codeView.setTypeface(Typeface.MONOSPACE);
        button(root, "Скопировать код", v -> copy(Bridge.topic(this), "Код скопирован"));
        button(root, "🔄 Новая ссылка и код (если старые могли утечь)", v -> confirmReset());

        label(root, "Настройка (один раз)", 15, true);
        accBtn = button(root, "", v -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        notifBtn = button(root, "", v -> startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)));
        batBtn = button(root, "", v -> startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:" + getPackageName()))));
        button(root, "Разрешить ограниченные настройки (если спец. возможности серые)", v -> startActivity(
                new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName()))));

        label(root, "PIN для разблокировки", 15, true);
        EditText pin = new EditText(this);
        pin.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        pin.setText(Bridge.pin(this));
        root.addView(pin);
        button(root, "Сохранить PIN", v -> {
            Bridge.setPin(this, pin.getText().toString().trim());
            toast("PIN сохранён (зашифрован)");
        });

        CheckBox auto = new CheckBox(this);
        auto.setText("Запускать после перезагрузки (если был включён)");
        auto.setChecked(Bridge.autostart(this));
        auto.setOnCheckedChangeListener((cb, on) -> Bridge.prefs(this).edit().putBoolean("autostart", on).apply());
        root.addView(auto);

        CheckBox lt = new CheckBox(this);
        lt.setText("Разрешить запасной туннель localtunnel, если Cloudflare не работает (сторонний сервис видит весь трафик)");
        lt.setChecked(Bridge.localtunnelAllowed(this));
        lt.setOnCheckedChangeListener((cb, on) -> Bridge.prefs(this).edit().putBoolean("allow_lt", on).apply());
        root.addView(lt);

        label(root, "Журнал", 15, true);
        log = new TextView(this);
        log.setTypeface(Typeface.MONOSPACE);
        log.setTextSize(11);
        root.addView(log);

        if (checkSelfPermission("android.permission.POST_NOTIFICATIONS") != 0) {
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 1);
        }
    }

    @Override protected void onResume() { super.onResume(); h.post(tick); }
    @Override protected void onPause() { super.onPause(); h.removeCallbacks(tick); }

    private boolean accOn() {
        String s = Settings.Secure.getString(getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        return s != null && s.contains(new ComponentName(this, ControlService.class).flattenToString());
    }

    private boolean notifOn() {
        String s = Settings.Secure.getString(getContentResolver(), "enabled_notification_listeners");
        return s != null && s.contains(getPackageName());
    }

    private void refresh() {
        boolean acc = accOn() && ControlService.inst != null;
        boolean notif = notifOn();
        boolean bat = getSystemService(PowerManager.class).isIgnoringBatteryOptimizations(getPackageName());
        String url = BridgeService.publicUrl;
        StringBuilder sb = new StringBuilder();
        sb.append(BridgeService.running ? (url != null ? "🟢 Работает (" + BridgeService.tunnelKind + ")" : "🟡 Подключаюсь…") : "⚪ Выключен");
        if (!acc) sb.append("\n⚠️ Включи спец. возможности — без них я не смогу нажимать");
        status.setText(sb);
        status.setTextColor(acc ? Color.LTGRAY : Color.rgb(255, 170, 120));
        main.setText(BridgeService.running ? "■  Остановить" : "▶  Запустить");
        accBtn.setText((acc ? "✅" : "❌") + " Спец. возможности → PhoneBridge");
        notifBtn.setText((notif ? "✅" : "❌") + " Доступ к уведомлениям");
        batBtn.setText((bat ? "✅" : "❌") + " Батарея без ограничений");
        log.setText(Bridge.logText(40));
    }

    private void confirmReset() {
        new AlertDialog.Builder(this)
                .setTitle("Сделать новую ссылку и код?")
                .setMessage("Старая ссылка и старый код перестанут работать. Новый код нужно будет заново отправить Claude.")
                .setPositiveButton("Сделать новые", (d, w) -> resetSecrets())
                .setNegativeButton("Отмена", null)
                .show();
    }

    private void resetSecrets() {
        String oldTopic = Bridge.topic(this);
        new Thread(() -> Tunnel.publish(oldTopic, "revoked")).start(); // tell clients on the old code it's gone
        boolean wasRunning = BridgeService.running;
        if (wasRunning) BridgeService.stop(this);
        Bridge.resetSecrets(this);
        codeView.setText(Bridge.topic(this));
        Bridge.log("Ссылка и код заменены");
        if (wasRunning) h.postDelayed(() -> { BridgeService.start(this); refresh(); }, 1500);
        toast("Готово. Отправь Claude новый код");
    }

    private void copy(String text, String msg) {
        getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("PhoneBridge", text));
        toast(msg);
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }
}
