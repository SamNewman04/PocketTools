package com.samnewman04.hero16;

import android.Manifest;
import android.app.ActivityManager;
import android.app.AppOpsManager;
import android.app.ApplicationExitInfo;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.bluetooth.BluetoothAdapter;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.Process;
import android.os.SystemClock;
import android.provider.Settings;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.util.Locale;

/** Does the recording. Always runs with its notification showing. */
public class RecorderService extends Service {
    static final String ACTION_START = "start";
    static final String ACTION_REPOST = "repost";
    static final String EXTRA_NOTICE = "notice";
    private static final String CHANNEL = "recording";
    private static final int ID = 16;
    private static final long POLL = 15_000, SNAPSHOT = 15 * 60_000;

    static volatile boolean systemLogRunning;
    /** So a "no" to Android's device logs question isn't asked again every time the app reappears. */
    static volatile boolean askedForSystemLog;

    private Store store;
    private HandlerThread thread;
    private Handler handler;
    private boolean recording;
    private java.lang.Process logcat;
    private String lastBattery = "", lastNetwork = "", lastApp = "";
    private long usageFrom, lastSnapshot;

    static void send(Context c, String action) {
        c.startForegroundService(new Intent(c, RecorderService.class).setAction(action));
    }

    // ---------- What it's allowed to see ----------

    static boolean canReadSystemLog(Context c) {
        return c.checkSelfPermission(Manifest.permission.READ_LOGS) == PackageManager.PERMISSION_GRANTED;
    }

    static boolean canSeeApps(Context c) {
        AppOpsManager ops = c.getSystemService(AppOpsManager.class);
        return ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), c.getPackageName()) == AppOpsManager.MODE_ALLOWED;
    }

    static boolean noticeVisible(Context c) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        NotificationChannel ch = nm.getNotificationChannel(CHANNEL);
        return nm.areNotificationsEnabled() && (ch == null || ch.getImportance() != NotificationManager.IMPORTANCE_NONE);
    }

    // ---------- Life of the service ----------

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override
    public void onCreate() {
        store = Store.get(this);
        NotificationChannel ch = new NotificationChannel(CHANNEL, "Recording notice", NotificationManager.IMPORTANCE_LOW);
        ch.setDescription("Shown the whole time the phone is being logged");
        ch.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
        getSystemService(NotificationManager.class).createNotificationChannel(ch);
        thread = new HandlerThread("recorder");
        thread.start();
        handler = new Handler(thread.getLooper());
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        try {
            if (Build.VERSION.SDK_INT >= 34) startForeground(ID, notice(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            else startForeground(ID, notice());
        } catch (RuntimeException e) { // Android refused a background start
            store.event("RECORDER", "couldn't start: " + e.getMessage());
            store.flush();
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!store.isOn()) { stopSelf(); return START_NOT_STICKY; }
        if (!recording) { recording = true; handler.post(this::begin); }
        handler.post(this::startSystemLog);
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        if (recording) {
            recording = false;
            unregisterReceiver(receiver);
            unregisterReceiver(packages);
            getSystemService(ConnectivityManager.class).unregisterNetworkCallback(network);
        }
        thread.quit();
        if (logcat != null) logcat.destroy();
        store.flush();
    }

    private Notification notice() {
        String text = "The system is being logged. Your data may be visible in these logs.";
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class).putExtra(EXTRA_NOTICE, true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        // Android 14 and newer let people swipe this away, so put it straight back.
        PendingIntent back = PendingIntent.getService(this, 1,
                new Intent(this, RecorderService.class).setAction(ACTION_REPOST), PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_mark)
                .setColor(getColor(R.color.accent))
                .setContentTitle("Hero16 Event Recorder")
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setContentIntent(open)
                .setDeleteIntent(back)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setShowWhen(false)
                .setOngoing(true);
        if (Build.VERSION.SDK_INT >= 31) b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        return b.build();
    }

    // ---------- Recording ----------

    private void begin() {
        store.paused = !noticeVisible(this);
        long boots = Settings.Global.getInt(getContentResolver(), Settings.Global.BOOT_COUNT, 0);
        if (store.number("boots") != 0 && store.number("boots") != boots) {
            store.event("RESTART", "phone started at " + clock(System.currentTimeMillis() - SystemClock.elapsedRealtime())
                    + ", last seen running at " + clock(store.number("alive")));
        }
        store.number("boots", boots);
        store.event("RECORDER", "recording on " + Build.MANUFACTURER + " " + Build.MODEL + ", Android " + Build.VERSION.RELEASE + ", build " + Build.DISPLAY);
        reportExits();
        if (!canSeeApps(this)) store.event("RECORDER", "app activity is not being recorded: usage access is off");

        IntentFilter f = new IntentFilter();
        for (String a : new String[]{
                Intent.ACTION_BATTERY_CHANGED, Intent.ACTION_POWER_CONNECTED, Intent.ACTION_POWER_DISCONNECTED,
                Intent.ACTION_SCREEN_ON, Intent.ACTION_SCREEN_OFF, Intent.ACTION_USER_PRESENT, Intent.ACTION_SHUTDOWN,
                Intent.ACTION_AIRPLANE_MODE_CHANGED, Intent.ACTION_TIMEZONE_CHANGED, Intent.ACTION_TIME_CHANGED,
                Intent.ACTION_HEADSET_PLUG, PowerManager.ACTION_POWER_SAVE_MODE_CHANGED,
                PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED, BluetoothAdapter.ACTION_STATE_CHANGED}) f.addAction(a);
        listen(receiver, f);

        IntentFilter p = new IntentFilter();
        p.addAction(Intent.ACTION_PACKAGE_ADDED);
        p.addAction(Intent.ACTION_PACKAGE_REMOVED);
        p.addAction(Intent.ACTION_PACKAGE_REPLACED);
        p.addDataScheme("package");
        listen(packages, p);

        getSystemService(ConnectivityManager.class).registerDefaultNetworkCallback(network, handler);
        usageFrom = System.currentTimeMillis();
        poll();
    }

    private void listen(BroadcastReceiver r, IntentFilter f) {
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(r, f, null, handler, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(r, f, null, handler);
    }

    private void poll() {
        if (!recording) return;
        boolean visible = noticeVisible(this);
        if (!visible && !store.paused) {
            store.event("RECORDER", "paused: the recording notice was turned off");
            store.paused = true;
        } else if (visible && store.paused) {
            store.paused = false;
            usageFrom = System.currentTimeMillis(); // don't go back over the time it was paused
            store.event("RECORDER", "carrying on: the recording notice is back");
        }
        if (canSeeApps(this) && !store.paused) readAppActivity();
        long now = SystemClock.elapsedRealtime();
        if (lastSnapshot == 0 || now - lastSnapshot >= SNAPSHOT) { lastSnapshot = now; snapshot(); }
        store.number("alive", System.currentTimeMillis());
        store.flush();
        handler.postDelayed(this::poll, POLL);
    }

    /** Which apps and screens were used. Never what was typed or shown in them. */
    private void readAppActivity() {
        long now = System.currentTimeMillis();
        UsageEvents events = getSystemService(UsageStatsManager.class).queryEvents(usageFrom, now);
        usageFrom = now;
        if (events == null) return;
        UsageEvents.Event e = new UsageEvents.Event();
        while (events.hasNextEvent()) {
            events.getNextEvent(e);
            switch (e.getEventType()) {
                case UsageEvents.Event.ACTIVITY_RESUMED:
                    String cls = e.getClassName() == null ? "" : e.getClassName();
                    String where = name(e.getPackageName()) + ", screen " + cls.substring(cls.lastIndexOf('.') + 1);
                    if (!where.equals(lastApp)) store.event(e.getTimeStamp(), "APP", "using " + where);
                    lastApp = where;
                    break;
                case UsageEvents.Event.KEYGUARD_SHOWN: store.event(e.getTimeStamp(), "SCREEN", "phone locked"); lastApp = ""; break;
                case UsageEvents.Event.SHORTCUT_INVOCATION: store.event(e.getTimeStamp(), "APP", "shortcut used in " + name(e.getPackageName())); break;
                default: break;
            }
        }
    }

    private void snapshot() {
        ActivityManager.MemoryInfo m = new ActivityManager.MemoryInfo();
        getSystemService(ActivityManager.class).getMemoryInfo(m);
        long up = SystemClock.elapsedRealtime() / 60_000;
        store.event("SNAPSHOT", String.format(Locale.US, "RAM free %d of %d MB; storage free %d MB; up %dh %dm",
                m.availMem >> 20, m.totalMem >> 20, getFilesDir().getUsableSpace() >> 20, up / 60, up % 60));
    }

    /** Why Android closed this app last time. */
    private void reportExits() {
        if (Build.VERSION.SDK_INT < 30) return;
        long seen = store.number("exits"), newest = seen;
        for (ApplicationExitInfo x : getSystemService(ActivityManager.class).getHistoricalProcessExitReasons(null, 0, 5)) {
            if (x.getTimestamp() <= seen) continue;
            newest = Math.max(newest, x.getTimestamp());
            store.event("RECORDER", "was closed at " + clock(x.getTimestamp()) + ": " + (x.getDescription() == null ? "reason " + x.getReason() : x.getDescription()));
        }
        store.number("exits", newest);
    }

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            switch (String.valueOf(i.getAction())) {
                case Intent.ACTION_BATTERY_CHANGED: battery(i); break;
                case Intent.ACTION_POWER_CONNECTED: store.event("POWER", "charger connected"); break;
                case Intent.ACTION_POWER_DISCONNECTED: store.event("POWER", "charger unplugged"); break;
                case Intent.ACTION_SCREEN_ON: store.event("SCREEN", "on"); break;
                case Intent.ACTION_SCREEN_OFF: store.event("SCREEN", "off"); break;
                case Intent.ACTION_USER_PRESENT: store.event("SCREEN", "phone unlocked"); break;
                case Intent.ACTION_SHUTDOWN: store.event("RESTART", "phone shutting down"); store.flush(); break;
                case Intent.ACTION_AIRPLANE_MODE_CHANGED: store.event("NETWORK", "airplane mode " + onOff(i.getBooleanExtra("state", false))); break;
                case Intent.ACTION_TIMEZONE_CHANGED: store.event("CLOCK", "time zone changed"); break;
                case Intent.ACTION_TIME_CHANGED: store.event("CLOCK", "clock changed"); break;
                case Intent.ACTION_HEADSET_PLUG: if (!isInitialStickyBroadcast()) store.event("AUDIO", i.getIntExtra("state", 0) == 1 ? "headphones plugged in" : "headphones unplugged"); break;
                case PowerManager.ACTION_POWER_SAVE_MODE_CHANGED: store.event("POWER", "power saving " + onOff(getSystemService(PowerManager.class).isPowerSaveMode())); break;
                case PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED: store.event("POWER", getSystemService(PowerManager.class).isDeviceIdleMode() ? "deep sleep" : "awake from deep sleep"); break;
                case BluetoothAdapter.ACTION_STATE_CHANGED:
                    int s = i.getIntExtra(BluetoothAdapter.EXTRA_STATE, 0);
                    if (s == BluetoothAdapter.STATE_ON || s == BluetoothAdapter.STATE_OFF) store.event("NETWORK", "Bluetooth " + onOff(s == BluetoothAdapter.STATE_ON));
                    break;
                default: break;
            }
        }
    };

    private final BroadcastReceiver packages = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            String pkg = i.getData() == null ? "?" : i.getData().getSchemeSpecificPart();
            boolean update = i.getBooleanExtra(Intent.EXTRA_REPLACING, false);
            if (Intent.ACTION_PACKAGE_REPLACED.equals(i.getAction())) store.event("APP", "updated " + name(pkg));
            else if (!update) store.event("APP", (Intent.ACTION_PACKAGE_ADDED.equals(i.getAction()) ? "installed " : "removed ") + name(pkg));
        }
    };

    private void battery(Intent i) {
        int level = 100 * i.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) / Math.max(1, i.getIntExtra(BatteryManager.EXTRA_SCALE, 100));
        int s = i.getIntExtra(BatteryManager.EXTRA_STATUS, 0), h = i.getIntExtra(BatteryManager.EXTRA_HEALTH, 0);
        String key = level + "%, " + (s == BatteryManager.BATTERY_STATUS_CHARGING ? "charging" : s == BatteryManager.BATTERY_STATUS_FULL ? "full" : "not charging")
                + (h == BatteryManager.BATTERY_HEALTH_OVERHEAT ? ", OVERHEATING" : h == BatteryManager.BATTERY_HEALTH_DEAD ? ", battery reports it is dead"
                : h == BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE ? ", over voltage" : "");
        if (key.equals(lastBattery)) return; // temperature and voltage wobble all the time, so they only tag along
        lastBattery = key;
        store.event("BATTERY", key + String.format(Locale.US, ", %.1f C, %d mV",
                i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10f, i.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0)));
    }

    private final ConnectivityManager.NetworkCallback network = new ConnectivityManager.NetworkCallback() {
        @Override public void onCapabilitiesChanged(Network n, NetworkCapabilities c) {
            String kind = c.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ? "VPN" : c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ? "Wi-Fi"
                    : c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ? "mobile data" : "other connection";
            change(kind + (c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ? ", internet working" : ", no internet yet"));
        }
        @Override public void onLost(Network n) { change("offline"); }
        private void change(String now) { if (!now.equals(lastNetwork)) { lastNetwork = now; store.event("NETWORK", now); } }
    };

    // ---------- Full system log ----------

    private void startSystemLog() {
        if (systemLogRunning || !canReadSystemLog(this)) return;
        // Android 13 and newer ask the person each time, and only while the app is on screen.
        if (Build.VERSION.SDK_INT >= 33 && !MainActivity.onScreen) {
            store.event("SYSLOG", "waiting: open the app to let it read the system log again");
            return;
        }
        if (Build.VERSION.SDK_INT >= 33) {
            if (askedForSystemLog) return;
            askedForSystemLog = true;
        }
        systemLogRunning = true;
        new Thread(() -> {
            long lines = 0;
            try {
                logcat = new ProcessBuilder("logcat", "-b", "main", "-b", "system", "-b", "crash", "-b", "events", "-b", "radio",
                        "-v", "threadtime", "-T", "1").redirectErrorStream(true).start();
                try (BufferedReader in = new BufferedReader(new InputStreamReader(logcat.getInputStream()))) {
                    String line;
                    while ((line = in.readLine()) != null) {
                        if (lines++ == 0) store.event("SYSLOG", "recording the full system log");
                        store.systemLine(line);
                    }
                }
            } catch (IOException e) {
                if (recording) store.event("SYSLOG", "error: " + e.getMessage());
            } finally {
                systemLogRunning = false;
                if (recording) store.event("SYSLOG", "stopped after " + lines + " lines");
                store.flush();
            }
        }, "system-log").start();
    }

    // ---------- Small helpers ----------

    private String name(String pkg) {
        try {
            PackageManager pm = getPackageManager();
            return pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)) + " (" + pkg + ")";
        } catch (PackageManager.NameNotFoundException e) { return pkg; }
    }

    private static String onOff(boolean on) { return on ? "on" : "off"; }

    private static String clock(long when) {
        return new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new java.util.Date(when));
    }
}
