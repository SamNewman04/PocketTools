package com.samnewman04.hero16;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.KeyguardManager;
import android.app.admin.DevicePolicyManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.view.View;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

public class MainActivity extends Activity {
    private static final int START = 1, STOP = 2, VIEW = 3, SAVE = 4, CLEAR = 5;
    private static final int ASK_NOTIFICATIONS = 20, ASK_PASSCODE = 21, PICK_FILE = 22;
    static final String GRANT = "adb shell pm grant com.samnewman04.hero16 android.permission.READ_LOGS";

    static volatile boolean onScreen;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private Store store;
    private TextView status, detail, log;
    private Button toggle, usage, syslog, battery;
    private AlertDialog dialog;
    private int pending;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        setContentView(R.layout.main);
        store = Store.get(this);
        if (saved != null) pending = saved.getInt("pending");
        status = findViewById(R.id.status);
        detail = findViewById(R.id.detail);
        log = findViewById(R.id.log);
        toggle = findViewById(R.id.toggle);
        usage = findViewById(R.id.usage);
        syslog = findViewById(R.id.syslog);
        battery = findViewById(R.id.battery);

        toggle.setOnClickListener(v -> { if (store.isOn()) passcode(STOP); else startPressed(); });
        usage.setOnClickListener(v -> open(new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)));
        syslog.setOnClickListener(v -> systemLogPressed());
        battery.setOnClickListener(v -> open(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)));
        findViewById(R.id.view).setOnClickListener(v -> passcode(VIEW));
        findViewById(R.id.save).setOnClickListener(v -> passcode(SAVE));
        findViewById(R.id.clear).setOnClickListener(v -> passcode(CLEAR));
        if (saved == null) showNotice(getIntent());
    }

    @Override protected void onSaveInstanceState(Bundle out) { super.onSaveInstanceState(out); out.putInt("pending", pending); }
    @Override protected void onNewIntent(Intent intent) { super.onNewIntent(intent); showNotice(intent); }

    @Override
    protected void onResume() {
        super.onResume();
        onScreen = true;
        if (!isSecure()) { askForScreenLock(); }
        else if (dialog != null && "lock".equals(dialog.getWindow().getDecorView().getTag())) { dialog.dismiss(); }
        // Wakes the recorder if Android closed it, and reconnects the system log after a restart.
        if (store.isOn() && isSecure()) RecorderService.send(this, RecorderService.ACTION_START);
        tick();
    }

    @Override protected void onPause() { onScreen = false; ui.removeCallbacksAndMessages(null); super.onPause(); }
    @Override protected void onStop() { log.setVisibility(View.GONE); log.setText(""); super.onStop(); }
    @Override protected void onDestroy() { if (dialog != null) dialog.dismiss(); super.onDestroy(); }

    private void tick() { refresh(); ui.postDelayed(this::tick, 1000); }

    private void refresh() {
        boolean on = store.isOn(), noticeOk = RecorderService.noticeVisible(this);
        set(status, on ? (noticeOk ? "Recording" : "Paused") : "Not recording");
        set(detail, !on ? "Starting and stopping needs this phone's passcode."
                : noticeOk ? "Everything is kept on this phone. Stopping needs the passcode."
                : "The recording notice is turned off. Turn this app's notifications back on to carry on.");
        set(toggle, on ? "Stop recording" : "Start recording");
        set(usage, RecorderService.canSeeApps(this) ? "App activity: on" : "App activity: off. Tap to allow usage access");
        set(syslog, !RecorderService.canReadSystemLog(this) ? "Full system log: off. Tap to set it up"
                : RecorderService.systemLogRunning ? "Full system log: recording" : on ? "Full system log: not connected. Tap to reconnect" : "Full system log: ready");
        set(battery, getSystemService(PowerManager.class).isIgnoringBatteryOptimizations(getPackageName())
                ? "Battery limits: off for this app" : "Battery limits: on. Tap to let it keep running");
    }

    /** Only touches the screen when something changed, so screen readers aren't interrupted. */
    private static void set(TextView view, String text) {
        if (!text.contentEquals(view.getText())) view.setText(text);
    }

    // ---------- Notices ----------

    private void showNotice(Intent intent) {
        if (intent == null || !intent.getBooleanExtra(RecorderService.EXTRA_NOTICE, false) || !store.isOn()) return;
        intent.removeExtra(RecorderService.EXTRA_NOTICE);
        show(new AlertDialog.Builder(this)
                .setTitle("The logger is running")
                .setMessage("Anything you do in the system is being logged for statistics.")
                .setPositiveButton("OK", null)
                .setNegativeButton("Stop recording", (d, w) -> passcode(STOP)), null);
    }

    private void show(AlertDialog.Builder b, String tag) {
        if (dialog != null) dialog.dismiss();
        dialog = b.show();
        dialog.getWindow().getDecorView().setTag(tag);
    }

    private boolean isSecure() { return getSystemService(KeyguardManager.class).isDeviceSecure(); }

    private void askForScreenLock() {
        show(new AlertDialog.Builder(this)
                .setTitle("Add a screen lock first")
                .setMessage("Hero16 Event Recorder needs a PIN, pattern or password on this phone before you can use it. The logs can contain private information.")
                .setCancelable(false)
                .setPositiveButton("Add one", (d, w) -> open(new Intent(DevicePolicyManager.ACTION_SET_NEW_PASSWORD)))
                .setNegativeButton("Close", (d, w) -> finish()), "lock");
    }

    private void systemLogPressed() {
        if (RecorderService.canReadSystemLog(this)) {
            RecorderService.askedForSystemLog = false;
            if (store.isOn() && !RecorderService.systemLogRunning) RecorderService.send(this, RecorderService.ACTION_START);
            return;
        }
        show(new AlertDialog.Builder(this)
                .setTitle("Set up the full system log")
                .setMessage("Android only allows this from a PC, once:\n\n1. Turn on USB debugging in Developer options.\n2. Plug the phone into a PC that has adb.\n3. Run this command:\n\n" + GRANT
                        + "\n\nThen open this app again. Android 13 and newer will also ask you to allow access to device logs.")
                .setPositiveButton("Copy command", (d, w) -> getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("adb command", GRANT)))
                .setNegativeButton("Close", null), null);
    }

    private void open(Intent intent) {
        try { startActivity(intent); } catch (RuntimeException e) { startActivity(new Intent(Settings.ACTION_SETTINGS)); }
    }

    // ---------- Passcode ----------

    private void startPressed() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, ASK_NOTIFICATIONS);
        } else if (!RecorderService.noticeVisible(this)) {
            needNotifications();
        } else {
            passcode(START);
        }
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] names, int[] results) {
        if (code != ASK_NOTIFICATIONS) return;
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) passcode(START); else needNotifications();
    }

    private void needNotifications() {
        show(new AlertDialog.Builder(this)
                .setTitle("Notifications are needed")
                .setMessage("The recorder only runs while its notice is showing, so anyone using the phone knows it is being logged.")
                .setPositiveButton("Open settings", (d, w) -> open(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName())))
                .setNegativeButton("Cancel", null), null);
    }

    @SuppressWarnings("deprecation")
    private void passcode(int action) {
        if (!isSecure()) { askForScreenLock(); return; }
        pending = action;
        String why = action == START ? "Enter your passcode to start recording" : action == STOP ? "Enter your passcode to stop recording" : "Enter your passcode to open the log";
        if (Build.VERSION.SDK_INT >= 30) {
            new BiometricPrompt.Builder(this).setTitle("Hero16 Event Recorder").setDescription(why)
                    .setAllowedAuthenticators(BiometricManager.Authenticators.DEVICE_CREDENTIAL).build()
                    .authenticate(new CancellationSignal(), getMainExecutor(), new BiometricPrompt.AuthenticationCallback() {
                        @Override public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult r) { allowed(); }
                    });
        } else {
            startActivityForResult(getSystemService(KeyguardManager.class).createConfirmDeviceCredentialIntent("Hero16 Event Recorder", why), ASK_PASSCODE);
        }
    }

    @Override
    protected void onActivityResult(int code, int result, Intent data) {
        if (code == ASK_PASSCODE && result == RESULT_OK) allowed();
        if (code == PICK_FILE && result == RESULT_OK && data != null && data.getData() != null) save(data.getData());
    }

    private void allowed() {
        int action = pending;
        pending = 0;
        switch (action) {
            case START:
                store.paused = false;
                RecorderService.askedForSystemLog = false;
                store.setOn(true);
                store.event("RECORDER", "started with the passcode");
                RecorderService.send(this, RecorderService.ACTION_START);
                break;
            case STOP:
                store.event("RECORDER", "stopped with the passcode");
                store.setOn(false);
                stopService(new Intent(this, RecorderService.class));
                break;
            case VIEW:
                log.setText(store.recent(300));
                log.setVisibility(View.VISIBLE);
                break;
            case SAVE:
                startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("application/zip")
                        .putExtra(Intent.EXTRA_TITLE, "Hero16 log " + new SimpleDateFormat("yyyy-MM-dd HHmm", Locale.US).format(new Date()) + ".zip"), PICK_FILE);
                break;
            case CLEAR:
                show(new AlertDialog.Builder(this).setTitle("Delete the log?").setMessage("This deletes everything recorded so far.")
                        .setPositiveButton("Delete", (d, w) -> { store.clear(); log.setText(""); if (store.isOn()) store.event("RECORDER", "log deleted with the passcode"); })
                        .setNegativeButton("Keep", null), null);
                break;
            default: break;
        }
        refresh();
    }

    private void save(Uri to) {
        new Thread(() -> {
            String done = "Log saved";
            try (OutputStream out = getContentResolver().openOutputStream(to)) { store.export(out); }
            catch (Exception e) { done = "Couldn't save the log: " + e.getMessage(); }
            String message = done;
            runOnUiThread(() -> Toast.makeText(this, message, Toast.LENGTH_LONG).show());
        }).start();
    }
}
