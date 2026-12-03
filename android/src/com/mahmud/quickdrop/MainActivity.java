package com.mahmud.quickdrop;

import android.app.Activity;
import android.content.*;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.*;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.*;
import android.widget.*;

import java.util.*;

public class MainActivity extends Activity implements QDService.UI {
    static final int BG = 0xff0f1115, CARD = 0xff181b22, LINE = 0xff2a2f3a, TXT = 0xffe8eaf0, MUT = 0xff8b91a0, ACC = 0xff4f8cff, OK = 0xff3ecf8e, BAD = 0xffff5d5d;
    static final int PICK = 7;

    LinearLayout devBox, recentBox, progBox, pendingBox;
    TextView status, progTxt, pendingTxt;
    ProgressBar progBar;
    EditText input;
    String selected;
    final List<Uri> pendingUris = new ArrayList<>();
    String pendingText;

    static String fmt(long b) {
        if (b >= 1L << 30) return String.format(Locale.US, "%.2f GB", b / (double) (1L << 30));
        if (b >= 1L << 20) return String.format(Locale.US, "%.1f MB", b / (double) (1L << 20));
        if (b >= 1024) return (b / 1024) + " KB";
        return b + " B";
    }

    int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density + 0.5f); }

    GradientDrawable bg(int color, int stroke, int radius) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color); g.setCornerRadius(dp(radius));
        if (stroke != 0) g.setStroke(dp(1), stroke);
        return g;
    }

    TextView text(String s, int size, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s); t.setTextSize(size); t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    Button button(String s, boolean primary, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(s); b.setAllCaps(false); b.setTextColor(primary ? Color.WHITE : TXT); b.setTextSize(14);
        b.setBackground(bg(primary ? ACC : 0xff232833, primary ? 0 : LINE, 10));
        b.setPadding(dp(14), dp(10), dp(14), dp(10));
        b.setOnClickListener(l);
        return b;
    }

    LinearLayout card(LinearLayout parent, String title) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(bg(CARD, LINE, 14));
        c.setPadding(dp(14), dp(12), dp(14), dp(14));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.bottomMargin = dp(12);
        parent.addView(c, lp);
        if (title != null) {
            TextView h = text(title.toUpperCase(Locale.US), 11, MUT, true);
            h.setLetterSpacing(0.08f);
            h.setPadding(0, 0, 0, dp(8));
            c.addView(h);
        }
        return c;
    }

    LinearLayout row() {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        return r;
    }

    void addWeighted(LinearLayout r, View v, boolean gapBefore) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
        if (gapBefore) lp.leftMargin = dp(8);
        r.addView(v, lp);
    }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);
        QDService.start(this);
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != 0)
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 1);
        if (Build.VERSION.SDK_INT < 29 && checkSelfPermission("android.permission.WRITE_EXTERNAL_STORAGE") != 0)
            requestPermissions(new String[]{"android.permission.WRITE_EXTERNAL_STORAGE"}, 2);

        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(BG);
        sv.setFillViewport(true);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(18), dp(16), dp(24));
        sv.addView(root);

        LinearLayout top = row();
        top.addView(text("⚡ QuickDrop", 22, TXT, true), new LinearLayout.LayoutParams(0, -2, 1));
        status = text("Searching…", 12, MUT, false);
        top.addView(status);
        top.setPadding(0, 0, 0, dp(14));
        root.addView(top);

        pendingBox = card(root, null);
        pendingBox.setBackground(bg(0xff1d2533, ACC, 14));
        pendingTxt = text("", 14, TXT, false);
        pendingBox.addView(pendingTxt);
        LinearLayout pr = row(); pr.setPadding(0, dp(8), 0, 0);
        pr.addView(button("Cancel", false, v -> { pendingUris.clear(); pendingText = null; refreshPending(); }));
        pendingBox.addView(pr);
        pendingBox.setVisibility(View.GONE);

        LinearLayout devCard = card(root, "Devices on this network");
        devBox = new LinearLayout(this);
        devBox.setOrientation(LinearLayout.VERTICAL);
        devCard.addView(devBox);

        LinearLayout sendCard = card(root, "Send");
        LinearLayout r1 = row();
        addWeighted(r1, button("📁 Files / Photos", true, v -> pickFiles()), false);
        addWeighted(r1, button("📋 Clipboard", false, v -> sendClipboard()), true);
        sendCard.addView(r1);
        input = new EditText(this);
        input.setHint("Type or paste text…");
        input.setHintTextColor(MUT); input.setTextColor(TXT); input.setTextSize(15);
        input.setBackground(bg(0xff11141a, LINE, 10));
        input.setPadding(dp(12), dp(10), dp(12), dp(10));
        input.setMinLines(2);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(-1, -2);
        ilp.topMargin = dp(10);
        sendCard.addView(input, ilp);
        LinearLayout r2 = row(); r2.setPadding(0, dp(8), 0, 0);
        addWeighted(r2, button("Send text", true, v -> {
            String t = input.getText().toString();
            if (sendTextTo(t)) input.setText("");
        }), false);
        sendCard.addView(r2);

        progBox = new LinearLayout(this);
        progBox.setOrientation(LinearLayout.VERTICAL);
        progBox.setPadding(0, dp(10), 0, 0);
        progTxt = text("", 12, MUT, false);
        progBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progBar.setMax(1000);
        progBox.addView(progTxt);
        progBox.addView(progBar);
        progBox.setVisibility(View.GONE);
        sendCard.addView(progBox);

        LinearLayout recCard = card(root, "Received");
        recentBox = new LinearLayout(this);
        recentBox.setOrientation(LinearLayout.VERTICAL);
        recCard.addView(recentBox);

        TextView hint = text("Files save to Download/QuickDrop. Received text is copied automatically.", 12, MUT, false);
        hint.setPadding(dp(4), 0, dp(4), dp(10));
        root.addView(hint);
        LinearLayout r3 = row();
        addWeighted(r3, button("🔋 Keep running in background", false, v -> askBattery()), false);
        root.addView(r3);

        setContentView(sv);
        handleShare(getIntent());
    }

    @Override protected void onNewIntent(Intent i) { super.onNewIntent(i); setIntent(i); handleShare(i); }

    @Override protected void onResume() {
        super.onResume();
        QDService.ui = this;
        QDService s = QDService.instance;
        if (s != null && s.core != null) s.core.poke();
        onDevices(); onRecent();
    }

    @Override protected void onPause() { super.onPause(); if (QDService.ui == this) QDService.ui = null; }

    void handleShare(Intent i) {
        if (i == null) return;
        String a = i.getAction();
        if (Intent.ACTION_SEND.equals(a)) {
            Uri u = i.getParcelableExtra(Intent.EXTRA_STREAM);
            if (u != null) pendingUris.add(u);
            else pendingText = i.getStringExtra(Intent.EXTRA_TEXT);
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(a)) {
            ArrayList<Uri> us = i.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (us != null) pendingUris.addAll(us);
        } else return;
        i.setAction(null);
        refreshPending();
        new Handler(Looper.getMainLooper()).postDelayed(this::autoSendPending, 400);
    }

    void refreshPending() {
        boolean has = !pendingUris.isEmpty() || pendingText != null;
        pendingBox.setVisibility(has ? View.VISIBLE : View.GONE);
        if (has) pendingTxt.setText((pendingText != null ? "Text ready to send." : pendingUris.size() + " item(s) ready to send.") + " Tap a device below.");
    }

    void autoSendPending() {
        QDService s = QDService.instance;
        if (s == null || s.core == null) return;
        List<Core.Device> ds = s.core.devices();
        if (ds.size() == 1 && (!pendingUris.isEmpty() || pendingText != null)) sendPendingTo(ds.get(0).id);
    }

    void sendPendingTo(String id) {
        QDService s = QDService.instance;
        if (s == null) return;
        if (!pendingUris.isEmpty()) s.sendUris(id, new ArrayList<>(pendingUris));
        if (pendingText != null) s.sendText(id, pendingText);
        pendingUris.clear(); pendingText = null;
        refreshPending();
    }

    String target() {
        QDService s = QDService.instance;
        if (s == null || s.core == null) return null;
        if (selected != null && s.core.device(selected) != null) return selected;
        List<Core.Device> ds = s.core.devices();
        return ds.isEmpty() ? null : ds.get(0).id;
    }

    void pickFiles() {
        if (target() == null) { toast("No device found yet — open QuickDrop on your PC"); return; }
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        startActivityForResult(i, PICK);
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != PICK || res != RESULT_OK || data == null) return;
        List<Uri> uris = new ArrayList<>();
        if (data.getClipData() != null) for (int k = 0; k < data.getClipData().getItemCount(); k++) uris.add(data.getClipData().getItemAt(k).getUri());
        else if (data.getData() != null) uris.add(data.getData());
        String t = target();
        QDService s = QDService.instance;
        if (t == null || s == null || uris.isEmpty()) return;
        s.sendUris(t, uris);
    }

    boolean sendTextTo(String t) {
        if (TextUtils.isEmpty(t)) { toast("Nothing to send"); return false; }
        String id = target();
        QDService s = QDService.instance;
        if (id == null || s == null) { toast("No device found yet"); return false; }
        s.sendText(id, t);
        return true;
    }

    void sendClipboard() {
        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        ClipData cd = cm.getPrimaryClip();
        String t = cd != null && cd.getItemCount() > 0 ? String.valueOf(cd.getItemAt(0).coerceToText(this)) : null;
        sendTextTo(t);
    }

    void askBattery() {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (Build.VERSION.SDK_INT >= 23 && !pm.isIgnoringBatteryOptimizations(getPackageName())) {
                startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + getPackageName())));
            } else toast("Already allowed ✓");
        } catch (Exception e) {
            startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
        }
    }

    void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }

    // ---------- QDService.UI ----------
    @Override public void onDevices() {
        QDService s = QDService.instance;
        List<Core.Device> ds = s == null || s.core == null ? Collections.emptyList() : s.core.devices();
        status.setText(ds.isEmpty() ? "Searching…" : ds.size() + " found");
        devBox.removeAllViews();
        if (ds.isEmpty()) {
            TextView e = text("Searching… open QuickDrop on your PC (same WiFi / hotspot).", 14, MUT, false);
            devBox.addView(e);
            return;
        }
        String sel = target();
        for (Core.Device d : ds) {
            LinearLayout r = row();
            boolean on = d.id.equals(sel);
            r.setBackground(bg(on ? 0xff1d2533 : CARD, on ? ACC : LINE, 10));
            r.setPadding(dp(12), dp(10), dp(12), dp(10));
            r.addView(text("windows".equals(d.os) ? "💻" : "📱", 22, TXT, false));
            LinearLayout col = new LinearLayout(this);
            col.setOrientation(LinearLayout.VERTICAL);
            col.setPadding(dp(10), 0, 0, 0);
            col.addView(text(d.name, 15, TXT, true));
            col.addView(text(d.ip, 12, MUT, false));
            r.addView(col);
            r.setOnClickListener(v -> {
                selected = d.id;
                if (!pendingUris.isEmpty() || pendingText != null) sendPendingTo(d.id);
                onDevices();
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
            lp.bottomMargin = dp(6);
            devBox.addView(r, lp);
        }
        autoSendPending();
    }

    @Override public void onProgress(String dir, String name, long done, long total, double speed) {
        progBox.setVisibility(View.VISIBLE);
        String arrow = dir.startsWith("in") ? "⬇ " : "⬆ ";
        if (dir.endsWith("fail")) { progTxt.setText(arrow + name + " — failed"); progTxt.setTextColor(BAD); return; }
        progTxt.setTextColor(done >= total ? OK : MUT);
        progTxt.setText(arrow + name + " — " + fmt(done) + " / " + fmt(total) + " · " + fmt((long) speed) + "/s");
        progBar.setProgress((int) (total > 0 ? done * 1000 / total : 1000));
    }

    @Override public void onRecent() {
        QDService s = QDService.instance;
        recentBox.removeAllViews();
        List<QDService.Recent> rs = s == null ? Collections.emptyList() : new ArrayList<>(s.recent);
        if (rs.isEmpty()) { recentBox.addView(text("Nothing yet.", 14, MUT, false)); return; }
        for (QDService.Recent r : rs) {
            LinearLayout it = row();
            it.setPadding(0, dp(8), 0, dp(8));
            LinearLayout col = new LinearLayout(this);
            col.setOrientation(LinearLayout.VERTICAL);
            TextView main = text("text".equals(r.type) ? r.text : "📄 " + r.name, 14, TXT, false);
            main.setMaxLines(4); main.setEllipsize(TextUtils.TruncateAt.END);
            col.addView(main);
            col.addView(text(("file".equals(r.type) ? fmt(r.size) + " · " : "") + "from " + r.from + " · " + r.time, 11, MUT, false));
            it.addView(col, new LinearLayout.LayoutParams(0, -2, 1));
            if ("text".equals(r.type)) {
                it.addView(button("Copy", false, v -> {
                    ((ClipboardManager) getSystemService(CLIPBOARD_SERVICE)).setPrimaryClip(ClipData.newPlainText("QuickDrop", r.text));
                    toast("Copied");
                }));
            } else {
                it.addView(button("Open", false, v -> {
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW).setDataAndType(r.uri, getContentResolver().getType(r.uri))
                                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
                    } catch (Exception e) { toast("No app can open this file"); }
                }));
            }
            recentBox.addView(it);
        }
    }

    @Override public void onMessage(String msg) { toast(msg); }
}
