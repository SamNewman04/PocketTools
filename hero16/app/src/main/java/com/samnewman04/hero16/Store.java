package com.samnewman04.hero16;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Deque;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** The settings and log files. Everything stays in the app's own private storage. */
final class Store {
    private static Store instance;

    /** A log that rolls over, keeping a fixed number of older files. */
    private static final class Roll {
        final File dir; final String name; final long max; final int keep;
        Writer out; long size; long flushed;

        Roll(File dir, String name, long max, int keep) { this.dir = dir; this.name = name; this.max = max; this.keep = keep; }

        File file(int n) { return new File(dir, n == 0 ? name + ".log" : name + "." + n + ".log"); }

        synchronized void line(String text) {
            try {
                if (out != null && size > max) {
                    close();
                    file(keep).delete();
                    for (int i = keep - 1; i >= 0; i--) file(i).renameTo(file(i + 1));
                }
                if (out == null) {
                    size = file(0).length();
                    out = new OutputStreamWriter(new java.io.BufferedOutputStream(new FileOutputStream(file(0), true), 32768), StandardCharsets.UTF_8);
                }
                out.write(text);
                out.write('\n');
                size += text.length() + 1;
                if (System.currentTimeMillis() - flushed > 3000) flush();
            } catch (IOException e) { close(); } // storage full: skip it, never crash the recorder
        }

        synchronized void flush() {
            try { if (out != null) out.flush(); flushed = System.currentTimeMillis(); } catch (IOException e) { close(); }
        }

        synchronized void close() {
            try { if (out != null) out.close(); } catch (IOException ignored) { }
            out = null;
        }

        synchronized void delete() { close(); for (int i = 0; i <= keep; i++) file(i).delete(); }

        synchronized void zip(ZipOutputStream zip) throws IOException {
            flush();
            byte[] buf = new byte[65536];
            for (int i = keep; i >= 0; i--) {
                if (!file(i).exists()) continue;
                zip.putNextEntry(new ZipEntry(file(i).getName()));
                try (InputStream in = new FileInputStream(file(i))) {
                    int n;
                    while ((n = in.read(buf)) > 0) zip.write(buf, 0, n);
                }
                zip.closeEntry();
            }
        }
    }

    private final SharedPreferences prefs;
    private final Roll events, system;
    /** True while the notification is hidden. Nothing is recorded until it is back. */
    volatile boolean paused;

    private Store(Context c) {
        prefs = c.getSharedPreferences("recorder", Context.MODE_PRIVATE);
        events = new Roll(c.getFilesDir(), "events", 4L << 20, 2);
        system = new Roll(c.getFilesDir(), "system", 16L << 20, 4);
    }

    static synchronized Store get(Context c) {
        if (instance == null) instance = new Store(c.getApplicationContext());
        return instance;
    }

    boolean isOn() { return prefs.getBoolean("on", false); }
    void setOn(boolean on) { prefs.edit().putBoolean("on", on).commit(); }
    long number(String key) { return prefs.getLong(key, 0); }
    void number(String key, long value) { prefs.edit().putLong(key, value).apply(); }

    void event(String category, String text) { event(System.currentTimeMillis(), category, text); }

    void event(long when, String category, String text) {
        if (paused) return;
        String time = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date(when));
        events.line(String.format(Locale.US, "%s  %-9s %s", time, category, text.replace('\n', ' ')));
    }

    void systemLine(String line) { if (!paused) system.line(line); }
    void flush() { events.flush(); system.flush(); }
    void clear() { events.delete(); system.delete(); }

    /** Newest first. */
    String recent(int count) {
        events.flush();
        Deque<String> last = new ArrayDeque<>();
        try (BufferedReader in = new BufferedReader(new FileReader(events.file(0)))) {
            String line;
            while ((line = in.readLine()) != null) { last.addFirst(line); if (last.size() > count) last.removeLast(); }
        } catch (IOException e) { return "Nothing recorded yet."; }
        return String.join("\n", last);
    }

    void export(OutputStream to) throws IOException {
        try (ZipOutputStream zip = new ZipOutputStream(to)) { events.zip(zip); system.zip(zip); }
    }
}
