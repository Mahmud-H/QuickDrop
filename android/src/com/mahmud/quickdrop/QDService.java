package com.mahmud.quickdrop;

import android.app.*;
import android.content.*;
import android.content.pm.ServiceInfo;
import android.database.Cursor;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.*;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.provider.Settings;

import java.io.*;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.*;

public class QDService extends Service implements Core.Listener {
    static final String CH_RUN = "run", CH_EVT = "evt";
    static final int NID_RUN = 1, NID_PROG = 2;
    static volatile QDService instance;

    public interface UI {
        void onDevices();
        void onProgress(String dir, String name, long done, long total, double speed);
        void onRecent();
        void onMessage(String msg);
    }
    static volatile UI ui;

    public static class Recent {
        public String type, text, name, from, time; public long size; public Uri uri;
    }
    final List<Recent> recent = Collections.synchronizedList(new ArrayList<>());

    Core core;
    private final ExecutorService sendQ = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private WifiManager.MulticastLock mlock;
    private WifiManager.WifiLock wlockPerf, wlockLat;
    private PowerManager.WakeLock wake;
    private NotificationManager nm;
    private long lastNotif;

    public static void start(Context c) {
        Intent i = new Intent(c, QDService.class);
        if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i); else c.startService(i);
    }

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public void onCreate() {
        super.onCreate();
        instance = this;
        nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel(CH_RUN, "Running", NotificationManager.IMPORTANCE_MIN));
            nm.createNotificationChannel(new NotificationChannel(CH_EVT, "Received items", NotificationManager.IMPORTANCE_DEFAULT));
        }
        Notification n = note(CH_RUN, "QuickDrop is ready", "Waiting for files and text on this WiFi").setOngoing(true).build();
        if (Build.VERSION.SDK_INT >= 34) startForeground(NID_RUN, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        else startForeground(NID_RUN, n);

        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
        mlock = wm.createMulticastLock("qd");
        mlock.setReferenceCounted(false);
        mlock.acquire();
        wlockPerf = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "qd-perf");
        wlockPerf.setReferenceCounted(false);
        if (Build.VERSION.SDK_INT >= 29) {
            wlockLat = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "qd-lat");
            wlockLat.setReferenceCounted(false);
        }
        wake = ((PowerManager) getSystemService(POWER_SERVICE)).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "qd:xfer");
        wake.setReferenceCounted(false);

        SharedPreferences p = getSharedPreferences("qd", MODE_PRIVATE);
        String id = p.getString("id", null);
        if (id == null) { id = UUID.randomUUID().toString().replace("-", "").substring(0, 16); p.edit().putString("id", id).apply(); }
        String name = p.getString("name", null);
        if (name == null) {
            name = Settings.Global.getString(getContentResolver(), "device_name");
            if (name == null || name.isEmpty()) name = Build.MANUFACTURER + " " + Build.MODEL;
        }
        core = new Core(id, name, "android", this);
        new Thread(() -> {
            for (int i = 0; i < 10; i++) {
                try { core.start(); return; } catch (IOException e) {
                    try { Thread.sleep(1500); } catch (InterruptedException ignored) {}
                }
            }
            toUi(u -> u.onMessage("Could not open network ports"));
        }).start();
    }

    @Override public int onStartCommand(Intent i, int f, int id) {
        if (core != null) core.poke();
        return START_STICKY;
    }

    @Override public void onDestroy() {
        instance = null;
        if (core != null) core.stop();
        if (mlock != null && mlock.isHeld()) mlock.release();
        onTransferActive(false);
        super.onDestroy();
    }

    private Notification.Builder note(String ch, String title, String text) {
        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, ch) : new Notification.Builder(this);
        Intent open = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return b.setSmallIcon(R.drawable.ic_stat).setContentTitle(title).setContentText(text).setContentIntent(pi);
    }

    interface UiCall { void run(UI u); }
    private void toUi(UiCall c) { main.post(() -> { UI u = ui; if (u != null) c.run(u); }); }
    private static String now() { return new SimpleDateFormat("HH:mm", Locale.US).format(new Date()); }

    // ---------- Core.Listener ----------
    @Override public void onDevices(List<Core.Device> d) { toUi(UI::onDevices); }

    @Override public void onProgress(String dir, String name, long done, long total, double speed) {
        toUi(u -> u.onProgress(dir, name, done, total, speed));
        long t = SystemClock.elapsedRealtime();
        boolean end = done >= total || dir.endsWith("fail");
        if (!end && t - lastNotif < 700) return;
        lastNotif = t;
        String arrow = dir.startsWith("in") ? "Receiving" : "Sending";
        if (end) { nm.cancel(NID_PROG); return; }
        Notification.Builder b = note(CH_RUN, arrow + " " + name, MainActivity.fmt(done) + " / " + MainActivity.fmt(total) + " · " + MainActivity.fmt((long) speed) + "/s")
                .setProgress(1000, (int) (total > 0 ? done * 1000 / total : 0), false).setOngoing(true).setOnlyAlertOnce(true);
        nm.notify(NID_PROG, b.build());
    }

    @Override public void onText(String text, String from) {
        main.post(() -> {
            try {
                ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                cm.setPrimaryClip(ClipData.newPlainText("QuickDrop", text));
            } catch (Exception ignored) {}
        });
        Recent r = new Recent(); r.type = "text"; r.text = text; r.from = from; r.time = now();
        addRecent(r);
        nm.notify((int) (System.currentTimeMillis() & 0xffff) + 10, note(CH_EVT, "Text copied · from " + from, text)
                .setStyle(new Notification.BigTextStyle().bigText(text)).setAutoCancel(true).build());
    }

    @Override public Core.FileSink openFile(String name, long size, String from) throws IOException {
        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/QuickDrop");
            v.put(MediaStore.MediaColumns.IS_PENDING, 1);
            ContentResolver cr = getContentResolver();
            Uri uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            if (uri == null) throw new IOException("Cannot create file");
            OutputStream os = cr.openOutputStream(uri, "w");
            return new Sink(this, uri, os, null);
        } else {
            File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "QuickDrop");
            dir.mkdirs();
            File f = new File(dir, name);
            String base = name, ext = "";
            int dot = name.lastIndexOf('.');
            if (dot > 0) { base = name.substring(0, dot); ext = name.substring(dot); }
            for (int i = 1; f.exists(); i++) f = new File(dir, base + " (" + i + ")" + ext);
            return new Sink(this, Uri.fromFile(f), new FileOutputStream(f), f);
        }
    }

    static class Sink implements Core.FileSink {
        final Context ctx; final Uri uri; final OutputStream os; final File file;
        Sink(Context c, Uri u, OutputStream o, File f) { ctx = c; uri = u; os = o; file = f; }
        public OutputStream out() { return os; }
        public void commit() {
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues v = new ContentValues();
                v.put(MediaStore.MediaColumns.IS_PENDING, 0);
                ctx.getContentResolver().update(uri, v, null, null);
            } else if (file != null) {
                ctx.sendBroadcast(new Intent(Intent.ACTION_MEDIA_SCANNER_SCAN_FILE, uri));
            }
        }
        public void abort() {
            try { os.close(); } catch (Exception ignored) {}
            try { if (file != null) file.delete(); else ctx.getContentResolver().delete(uri, null, null); } catch (Exception ignored) {}
        }
    }

    @Override public void onFileDone(String name, long size, String from, Core.FileSink sink) {
        Recent r = new Recent(); r.type = "file"; r.name = name; r.size = size; r.from = from; r.time = now(); r.uri = ((Sink) sink).uri;
        addRecent(r);
        Intent view = new Intent(Intent.ACTION_VIEW).setDataAndType(r.uri, getContentResolver().getType(r.uri))
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        PendingIntent pi = PendingIntent.getActivity(this, (int) (System.nanoTime() & 0xffff), view, PendingIntent.FLAG_IMMUTABLE);
        nm.notify((int) (System.currentTimeMillis() & 0xffff) + 10, note(CH_EVT, "Received " + name, MainActivity.fmt(size) + " · from " + from + " · Download/QuickDrop")
                .setContentIntent(pi).setAutoCancel(true).build());
    }

    @Override public void onTransferActive(boolean active) {
        try {
            if (active) {
                wlockPerf.acquire(); if (wlockLat != null) wlockLat.acquire(); wake.acquire(6 * 60 * 60 * 1000L);
            } else {
                if (wlockPerf.isHeld()) wlockPerf.release();
                if (wlockLat != null && wlockLat.isHeld()) wlockLat.release();
                if (wake.isHeld()) wake.release();
            }
        } catch (Exception ignored) {}
    }

    private void addRecent(Recent r) {
        recent.add(0, r);
        while (recent.size() > 50) recent.remove(recent.size() - 1);
        toUi(UI::onRecent);
    }

    // ---------- sending ----------
    void sendText(String deviceId, String text) {
        sendQ.execute(() -> {
            try { core.send(deviceId, Collections.singletonList(Core.Item.text(text))); toUi(u -> u.onMessage("Text sent ✓")); }
            catch (Exception e) { toUi(u -> u.onMessage("Failed: " + e.getMessage())); }
        });
    }

    void sendUris(String deviceId, List<Uri> uris) {
        sendQ.execute(() -> {
            ContentResolver cr = getContentResolver();
            List<Core.Item> items = new ArrayList<>();
            try {
                for (Uri u : uris) {
                    String name = "file"; long size = -1;
                    try (Cursor c = cr.query(u, new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null)) {
                        if (c != null && c.moveToFirst()) {
                            if (!c.isNull(0)) name = c.getString(0);
                            if (!c.isNull(1)) size = c.getLong(1);
                        }
                    } catch (Exception ignored) {}
                    if (size < 0) {
                        try (ParcelFileDescriptor pfd = cr.openFileDescriptor(u, "r")) { if (pfd != null) size = pfd.getStatSize(); } catch (Exception ignored) {}
                    }
                    if (size < 0) throw new IOException("Unknown size: " + name);
                    InputStream in = cr.openInputStream(u);
                    if (in == null) throw new IOException("Cannot open " + name);
                    items.add(Core.Item.file(name, size, in));
                }
                core.send(deviceId, items);
                int n = items.size();
                toUi(u -> u.onMessage(n == 1 ? "Sent ✓" : "Sent " + n + " files ✓"));
            } catch (Exception e) {
                for (Core.Item it : items) try { it.in.close(); } catch (Exception ignored) {}
                toUi(u -> u.onMessage("Failed: " + e.getMessage()));
            }
        });
    }
}
