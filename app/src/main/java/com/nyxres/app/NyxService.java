package com.nyxres.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.app.Service;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.Icon;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Process;
import android.text.InputType;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewTreeObserver;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.content.res.ColorStateList;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class NyxService extends Service {
    static final String ACTION_START = "com.nyxres.app.START";
    static final String ACTION_PAIR = "com.nyxres.app.PAIR";
    static final String ACTION_STOP = "com.nyxres.app.STOP";
    private static final String KEY_CODE = "code";
    private static final String CH_RUN = "run";
    private static final String CH_PAIR = "pair";
    private static final int NID = 1;
    private static final int IDLE = 0, CONNECTING = 1, PAIRING = 2, RUNNING = 3;

    static volatile NyxService INSTANCE;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private NotificationManager nm;
    private WindowManager wm;
    private NsdManager nsd;
    private InputMethodManager imm;
    private NsdManager.DiscoveryListener disc;
    private volatile int pairPort = 0;
    private volatile int state = IDLE;
    private volatile boolean pairing = false;
    private boolean fgStarted = false;

    // kích thước / dpi mặc định của máy
    private int defW, defH, defDpi;

    // overlay
    private LinearLayout panel;
    private WindowManager.LayoutParams panelLp;
    private CoverDrawable panelBg;
    private GradientDrawable panelBorder;
    private EditText edW, edH, edD;
    private CheckBox cbStretch, cbCross;
    private ImageView toggle;
    private LinearLayout botRow;
    private final List<View> hideWhenMin = new ArrayList<>();
    private boolean minimized = false;
    private boolean autoOff = false;
    private FrameLayout crossWin;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        INSTANCE = this;
        nm = getSystemService(NotificationManager.class);
        wm = getSystemService(WindowManager.class);
        nsd = getSystemService(NsdManager.class);
        imm = getSystemService(InputMethodManager.class);
        nm.createNotificationChannel(new NotificationChannel(CH_RUN, "nyxres", NotificationManager.IMPORTANCE_LOW));
        nm.createNotificationChannel(new NotificationChannel(CH_PAIR, "Ghép nối", NotificationManager.IMPORTANCE_HIGH));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String a = intent == null ? ACTION_START : intent.getAction();
        if (ACTION_STOP.equals(a)) {
            shutdown();
            return START_NOT_STICKY;
        }
        if (!fgStarted) {
            fgStarted = true;
            Notification n = runNotif("Đang kết nối...");
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(NID, n);
            }
        }
        if (ACTION_PAIR.equals(a)) {
            Bundle r = RemoteInput.getResultsFromIntent(intent);
            CharSequence c = r == null ? null : r.getCharSequence(KEY_CODE);
            if (c != null) onPairCode(c.toString().trim());
        } else {
            onStartRequested();
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        removeOverlay();
        stopDiscovery();
        INSTANCE = null;
        super.onDestroy();
    }

    // ------------------------------------------------------------ luồng chính

    private SharedPreferences prefs() {
        return getSharedPreferences("nyx", MODE_PRIVATE);
    }

    private void onStartRequested() {
        if (state == RUNNING) {
            main.post(this::showOverlay);
            return;
        }
        if (state == CONNECTING || pairing) return;
        if (!prefs().getBoolean("paired", false)) {
            enterPairing("Bật Gỡ lỗi không dây → Ghép nối thiết bị bằng mã ghép nối, rồi nhập mã 6 số vào đây.");
            return;
        }
        state = CONNECTING;
        nm.notify(NID, runNotif("Đang kết nối..."));
        io.execute(() -> {
            if (connect(10000)) {
                afterConnected();
            } else {
                main.post(() -> enterPairing("Không kết nối được. Bật Gỡ lỗi không dây (cùng Wi-Fi) rồi mở lại nyxres, hoặc nhập mã để ghép nối lại."));
            }
        });
    }

    private boolean connect(long timeout) {
        try {
            AdbManager m = AdbManager.get(this);
            if (m.isConnected()) return true;
            return m.autoConnect(this, timeout);
        } catch (Exception e) {
            return false;
        }
    }

    private void afterConnected() {
        readDefaults();
        main.post(() -> {
            state = RUNNING;
            stopDiscovery();
            prefs().edit().putBoolean("paired", true).apply();
            nm.notify(NID, runNotif("Đang chạy"));
            showOverlay();
        });
    }

    private void readDefaults() {
        int w = 0, h = 0, d = 0;
        try {
            String s = AdbManager.get(this).shell(this, "wm size; wm density");
            Matcher m = Pattern.compile("Physical size:\\s*(\\d+)x(\\d+)").matcher(s);
            if (m.find()) {
                w = Integer.parseInt(m.group(1));
                h = Integer.parseInt(m.group(2));
            }
            Matcher dm = Pattern.compile("Physical density:\\s*(\\d+)").matcher(s);
            if (dm.find()) d = Integer.parseInt(dm.group(1));
        } catch (Exception ignored) { }
        if (w <= 0 || h <= 0) {
            android.util.DisplayMetrics dmx = getResources().getDisplayMetrics();
            w = dmx.widthPixels;
            h = dmx.heightPixels;
        }
        if (d <= 0) d = getResources().getDisplayMetrics().densityDpi;
        defW = w;
        defH = h;
        defDpi = d;
    }

    // ------------------------------------------------------------ ghép nối

    private void enterPairing(String msg) {
        state = PAIRING;
        nm.notify(NID, pairNotif(pairPort > 0 ? "Sẵn sàng. Nhập mã 6 số vào ô bên dưới." : msg));
        startDiscovery();
    }

    private void startDiscovery() {
        if (disc != null) return;
        disc = new NsdManager.DiscoveryListener() {
            @Override public void onStartDiscoveryFailed(String t, int e) { }
            @Override public void onStopDiscoveryFailed(String t, int e) { }
            @Override public void onDiscoveryStarted(String t) { }
            @Override public void onDiscoveryStopped(String t) { }

            @Override
            public void onServiceFound(NsdServiceInfo info) {
                try {
                    nsd.resolveService(info, new NsdManager.ResolveListener() {
                        @Override public void onResolveFailed(NsdServiceInfo i, int e) { }

                        @Override
                        public void onServiceResolved(NsdServiceInfo r) {
                            pairPort = r.getPort();
                            main.post(() -> {
                                if (state == PAIRING && !pairing) {
                                    nm.notify(NID, pairNotif("Sẵn sàng. Nhập mã 6 số vào ô bên dưới."));
                                }
                            });
                        }
                    });
                } catch (Exception ignored) { }
            }

            @Override
            public void onServiceLost(NsdServiceInfo info) {
                pairPort = 0;
            }
        };
        try {
            nsd.discoverServices("_adb-tls-pairing._tcp", NsdManager.PROTOCOL_DNS_SD, disc);
        } catch (Exception e) {
            disc = null;
        }
    }

    private void stopDiscovery() {
        if (disc != null) {
            try { nsd.stopServiceDiscovery(disc); } catch (Exception ignored) { }
            disc = null;
        }
    }

    private void onPairCode(String code) {
        if (state == RUNNING || pairing) return;
        final int port = pairPort;
        if (port == 0) {
            nm.notify(NID, pairNotif("Chưa thấy hộp thoại ghép nối. Mở \"Ghép nối thiết bị bằng mã ghép nối\" rồi nhập lại mã."));
            return;
        }
        pairing = true;
        nm.notify(NID, pairNotif("Đang ghép nối..."));
        io.execute(() -> {
            try {
                boolean ok = AdbManager.get(this).pair("127.0.0.1", port, code);
                if (!ok) {
                    pairing = false;
                    main.post(() -> nm.notify(NID, pairNotif("Ghép nối thất bại. Kiểm tra mã rồi nhập lại.")));
                    return;
                }
                prefs().edit().putBoolean("paired", true).apply();
                pairing = false;
                if (connect(15000)) {
                    afterConnected();
                } else {
                    main.post(() -> nm.notify(NID, pairNotif("Ghép nối xong nhưng chưa kết nối được. Bật lại Gỡ lỗi không dây rồi mở lại nyxres.")));
                }
            } catch (Exception e) {
                pairing = false;
                main.post(() -> nm.notify(NID, pairNotif("Lỗi ghép nối: " + e.getMessage())));
            }
        });
    }

    // ------------------------------------------------------------ thông báo

    private PendingIntent stopIntent() {
        return PendingIntent.getService(this, 2,
                new Intent(this, NyxService.class).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private Notification.Builder base(String ch, String text) {
        Notification.Builder b = new Notification.Builder(this, ch)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle("nyxres")
                .setContentText(text)
                .setOngoing(true);
        if (Build.VERSION.SDK_INT >= 31) {
            b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        }
        return b;
    }

    private Notification runNotif(String text) {
        Notification.Builder b = base(CH_RUN, text);
        b.addAction(new Notification.Action.Builder(
                Icon.createWithResource(this, R.drawable.ic_stat), "Tắt", stopIntent()).build());
        return b.build();
    }

    private Notification pairNotif(String text) {
        Notification.Builder b = base(CH_PAIR, text);
        b.setStyle(new Notification.BigTextStyle().bigText(text));
        b.setContentIntent(PendingIntent.getActivity(this, 3, MainActivity.wirelessIntent(),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
        RemoteInput ri = new RemoteInput.Builder(KEY_CODE).setLabel("Mã ghép nối (6 số)").build();
        int fl = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
        PendingIntent pi = PendingIntent.getService(this, 1,
                new Intent(this, NyxService.class).setAction(ACTION_PAIR), fl);
        b.addAction(new Notification.Action.Builder(
                Icon.createWithResource(this, R.drawable.ic_stat), "Nhập mã ghép nối", pi)
                .addRemoteInput(ri).build());
        b.addAction(new Notification.Action.Builder(
                Icon.createWithResource(this, R.drawable.ic_stat), "Tắt", stopIntent()).build());
        return b.build();
    }

    private void shutdown() {
        removeOverlay();
        stopDiscovery();
        stopForeground(STOP_FOREGROUND_REMOVE);
        nm.cancel(NID);
        stopSelf();
        main.postDelayed(() -> Process.killProcess(Process.myPid()), 200);
    }

    // ------------------------------------------------------------ lệnh ADB

    private String sh(String cmd) throws Exception {
        return AdbManager.get(this).shell(this, cmd);
    }

    private void toast(String s) {
        main.post(() -> Toast.makeText(this, s, Toast.LENGTH_SHORT).show());
    }

    private void applyRes(int w, int h, int d) {
        try {
            sh("wm size " + w + "x" + h + "; wm density " + d);
        } catch (Exception e) {
            toast("Lỗi: " + e.getMessage());
        }
    }

    private void resetRes() {
        try {
            sh("wm size reset; wm density reset");
        } catch (Exception e) {
            toast("Lỗi: " + e.getMessage());
        }
    }

    private void fillDefaults() {
        edW.setText(String.valueOf(defW));
        edH.setText(String.valueOf(defH));
        edD.setText(String.valueOf(defDpi));
    }

    private int val(EditText e) {
        try {
            return Integer.parseInt(e.getText().toString().trim());
        } catch (Exception ex) {
            return -1;
        }
    }

    private void doApply() {
        releaseFocus();
        final int w = val(edW), h = val(edH), d = val(edD);
        if (w <= 0 || h <= 0 || d <= 0) {
            toast("Giá trị không hợp lệ");
            return;
        }
        io.execute(() -> applyRes(w, h, d));
    }

    private void doReset() {
        releaseFocus();
        io.execute(() -> {
            resetRes();
            main.post(this::fillDefaults);
        });
    }

    private void doStretch() {
        releaseFocus();
        final int w = val(edW), h = val(edH), d = val(edD);
        if (w <= 0 || h <= 0 || d <= 0) {
            toast("Giá trị không hợp lệ");
            main.post(() -> { autoOff = true; cbStretch.setChecked(false); autoOff = false; });
            return;
        }
        io.execute(() -> {
            for (int i = 0; i < 5; i++) {
                applyRes(w, h, d);
                sleep(700);
                resetRes();
                sleep(700);
            }
            main.post(() -> { autoOff = true; cbStretch.setChecked(false); autoOff = false; });
        });
    }

    private void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) { }
    }

    private void doOptimize() {
        releaseFocus();
        io.execute(() -> {
            try {
                StringBuilder cmd = new StringBuilder();
                cmd.append("settings put global window_animation_scale 0;");
                cmd.append(" settings put global transition_animation_scale 0;");
                cmd.append(" settings put global animator_duration_scale 0;");

                String top = sh("dumpsys activity activities | grep -E 'topResumedActivity|mResumedActivity'");
                Matcher fm = Pattern.compile("\\su\\d+\\s+([\\w.]+)/").matcher(top);
                String fg = fm.find() ? fm.group(1) : "";

                String ime = sh("settings get secure default_input_method").trim();
                String imePkg = ime.contains("/") ? ime.substring(0, ime.indexOf('/')) : "";

                if (!fg.isEmpty()) {
                    String list = sh("pm list packages -3");
                    for (String line : list.split("\n")) {
                        line = line.trim();
                        if (!line.startsWith("package:")) continue;
                        String p = line.substring(8).trim();
                        if (p.isEmpty() || p.equals(getPackageName()) || p.equals(fg) || p.equals(imePkg)) continue;
                        cmd.append(" am force-stop ").append(p).append(';');
                    }
                    cmd.append(" am kill-all");
                }
                sh(cmd.toString());
                toast(fg.isEmpty()
                        ? "Đã tắt hiệu ứng. Không xác định được app đang mở nên không tắt tiến trình nền."
                        : "Optimize xong");
            } catch (Exception e) {
                toast("Lỗi: " + e.getMessage());
            }
        });
    }

    // ------------------------------------------------------------ overlay GUI

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private GradientDrawable box(int fill, int stroke) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setStroke(Math.max(1, dp(1)), stroke);
        return g;
    }

    private Bitmap decodeRes(int id, int max) {
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeResource(getResources(), id, o);
            o.inSampleSize = sample(o.outWidth, o.outHeight, max);
            o.inJustDecodeBounds = false;
            return BitmapFactory.decodeResource(getResources(), id, o);
        } catch (Exception e) {
            return null;
        }
    }

    private Bitmap decodeFile(File f, int max) {
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(f.getPath(), o);
            o.inSampleSize = sample(o.outWidth, o.outHeight, max);
            o.inJustDecodeBounds = false;
            return BitmapFactory.decodeFile(f.getPath(), o);
        } catch (Exception e) {
            return null;
        }
    }

    private int sample(int w, int h, int max) {
        int s = 1;
        while (Math.max(w, h) / (s * 2) >= max) s *= 2;
        return s;
    }

    /** Vẽ ảnh nền kiểu "cover" mà không ảnh hưởng kích thước panel. */
    private static class CoverDrawable extends Drawable {
        private final Bitmap bmp;
        private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
        private final Paint fill = new Paint();
        private final Matrix m = new Matrix();

        CoverDrawable(Bitmap b) {
            bmp = b;
            fill.setColor(0xFF111111);
        }

        @Override
        public void draw(Canvas c) {
            Rect b = getBounds();
            c.drawRect(b, fill);
            if (bmp == null || b.width() == 0 || b.height() == 0) return;
            float s = Math.max((float) b.width() / bmp.getWidth(), (float) b.height() / bmp.getHeight());
            float dx = b.left + (b.width() - bmp.getWidth() * s) / 2f;
            float dy = b.top + (b.height() - bmp.getHeight() * s) / 2f;
            c.save();
            c.clipRect(b);
            m.setScale(s, s);
            m.postTranslate(dx, dy);
            c.drawBitmap(bmp, m, paint);
            c.restore();
        }

        @Override public void setAlpha(int a) { }
        @Override public void setColorFilter(ColorFilter cf) { }
        @Override public int getOpacity() { return PixelFormat.OPAQUE; }
    }

    private static class CrossView extends View {
        private final Paint p = new Paint();

        CrossView(android.content.Context c) {
            super(c);
            p.setColor(Color.WHITE);
        }

        @Override
        protected void onDraw(Canvas c) {
            float s = getWidth();
            float lw = s / 12f;
            float mid = s / 2f;
            c.drawRect(mid - lw / 2, 0, mid + lw / 2, s, p);
            c.drawRect(0, mid - lw / 2, s, mid + lw / 2, p);
        }
    }

    private TextView text(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextColor(Color.WHITE);
        t.setTextSize(14);
        return t;
    }

    private Button btn(String s) {
        Button b = new Button(this);
        b.setText(s);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setTextSize(14);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setStateListAnimator(null);
        b.setPadding(dp(8), dp(2), dp(8), dp(2));
        b.setBackground(box(Color.BLACK, 0xFF666666));
        return b;
    }

    private CheckBox check(String s) {
        CheckBox c = new CheckBox(this);
        c.setText(s);
        c.setTextColor(Color.WHITE);
        c.setTextSize(14);
        c.setButtonTintList(ColorStateList.valueOf(Color.WHITE));
        return c;
    }

    private EditText field(int v) {
        EditText e = new EditText(this);
        e.setInputType(InputType.TYPE_CLASS_NUMBER);
        e.setText(String.valueOf(v));
        e.setTextColor(Color.WHITE);
        e.setTextSize(14);
        e.setSingleLine();
        e.setBackground(box(Color.BLACK, 0xFF666666));
        e.setPadding(dp(4), dp(2), dp(4), dp(2));
        e.setImeOptions(EditorInfo.IME_ACTION_DONE);
        e.setOnEditorActionListener((tv, a, ev) -> {
            releaseFocus();
            return true;
        });
        e.setOnTouchListener((v1, ev) -> {
            if (ev.getAction() == MotionEvent.ACTION_DOWN) makeFocusable();
            if (ev.getAction() == MotionEvent.ACTION_UP) {
                v1.postDelayed(() -> {
                    v1.requestFocus();
                    imm.showSoftInput(v1, InputMethodManager.SHOW_IMPLICIT);
                }, 120);
            }
            return false;
        });
        return e;
    }

    private LinearLayout labeled(String label, EditText e) {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(0, dp(4), 0, dp(4));
        r.addView(text(label));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(80), LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = dp(4);
        r.addView(e, lp);
        return r;
    }

    private void makeFocusable() {
        if (panel == null) return;
        if ((panelLp.flags & WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) != 0) {
            panelLp.flags &= ~WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
            wm.updateViewLayout(panel, panelLp);
        }
    }

    private void releaseFocus() {
        if (panel == null) return;
        if ((panelLp.flags & WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) == 0) {
            View f = panel.findFocus();
            if (f != null) f.clearFocus();
            imm.hideSoftInputFromWindow(panel.getWindowToken(), 0);
            panelLp.flags |= WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
            wm.updateViewLayout(panel, panelLp);
        }
    }

    private void moveTo(int x, int y) {
        Rect b = wm.getCurrentWindowMetrics().getBounds();
        int maxX = Math.max(0, b.width() - panel.getWidth());
        int maxY = Math.max(0, b.height() - panel.getHeight());
        panelLp.x = Math.max(0, Math.min(maxX, x));
        panelLp.y = Math.max(0, Math.min(maxY, y));
        wm.updateViewLayout(panel, panelLp);
    }

    private class Dragger implements View.OnTouchListener {
        private final Runnable click;
        private float sx, sy;
        private int ox, oy;
        private boolean moved;

        Dragger(Runnable click) {
            this.click = click;
        }

        @Override
        public boolean onTouch(View v, MotionEvent e) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    releaseFocus();
                    sx = e.getRawX();
                    sy = e.getRawY();
                    ox = panelLp.x;
                    oy = panelLp.y;
                    moved = false;
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    float dx = e.getRawX() - sx, dy = e.getRawY() - sy;
                    if (!moved && Math.hypot(dx, dy) < dp(6)) return true;
                    moved = true;
                    moveTo(ox + (int) dx, oy + (int) dy);
                    return true;
                }
                case MotionEvent.ACTION_UP:
                    if (!moved && click != null) click.run();
                    return true;
                default:
                    return true;
            }
        }
    }

    private void showOverlay() {
        if (panel != null) return;
        buildPanel();
        panelLp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        panelLp.gravity = Gravity.TOP | Gravity.START;
        wm.addView(panel, panelLp);
        panel.getViewTreeObserver().addOnGlobalLayoutListener(new ViewTreeObserver.OnGlobalLayoutListener() {
            @Override
            public void onGlobalLayout() {
                panel.getViewTreeObserver().removeOnGlobalLayoutListener(this);
                Rect b = wm.getCurrentWindowMetrics().getBounds();
                int sb = 0;
                int id = getResources().getIdentifier("status_bar_height", "dimen", "android");
                if (id > 0) sb = getResources().getDimensionPixelSize(id);
                moveTo(b.width() - panel.getWidth() - dp(8), sb + dp(8));
            }
        });
        if (cbCross != null && cbCross.isChecked()) showCross(true);
    }

    private void buildPanel() {
        hideWhenMin.clear();
        minimized = false;

        panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(8), dp(8), dp(8), dp(8));
        panelBg = new CoverDrawable(decodeRes(R.drawable.nyxreswl, 600));
        panelBorder = box(Color.TRANSPARENT, 0xFF444444);
        panel.setBackground(panelBg);
        panel.setForeground(panelBorder);
        panel.setOnTouchListener(new Dragger(null));

        edW = field(defW);
        edH = field(defH);
        edD = field(defDpi);
        LinearLayout rW = labeled("Width (px):", edW);
        LinearLayout rH = labeled("Height (px):", edH);
        LinearLayout rD = labeled("DPI:", edD);

        // Apply + Reset
        LinearLayout rBtn = new LinearLayout(this);
        rBtn.setOrientation(LinearLayout.HORIZONTAL);
        rBtn.setPadding(0, dp(4), 0, dp(4));
        Button bApply = btn("Apply");
        Button bReset = btn("Reset");
        bApply.setOnClickListener(v -> doApply());
        bReset.setOnClickListener(v -> doReset());
        rBtn.addView(bApply);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rlp.leftMargin = dp(8);
        rBtn.addView(bReset, rlp);

        // Stretch screen
        cbStretch = check("Stretch screen");
        cbStretch.setOnCheckedChangeListener((b, on) -> {
            if (on && !autoOff) doStretch();
        });

        // Crosshair + Choose file
        LinearLayout rCross = new LinearLayout(this);
        rCross.setOrientation(LinearLayout.HORIZONTAL);
        rCross.setGravity(Gravity.CENTER_VERTICAL);
        cbCross = check("Crosshair");
        cbCross.setOnCheckedChangeListener((b, on) -> showCross(on));
        Button bFile = btn("Choose file");
        bFile.setOnClickListener(v -> {
            releaseFocus();
            startActivity(new Intent(this, PickImageActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        });
        rCross.addView(cbCross);
        LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        flp.leftMargin = dp(8);
        rCross.addView(bFile, flp);

        // Hàng dưới: Optimize | nyxis | ảnh vuông
        botRow = new LinearLayout(this);
        botRow.setOrientation(LinearLayout.HORIZONTAL);
        botRow.setGravity(Gravity.CENTER_VERTICAL);
        Button bOpt = btn("Optimize");
        bOpt.setOnClickListener(v -> doOptimize());
        TextView nyxis = new TextView(this);
        nyxis.setText("nyxis");
        nyxis.setTextColor(Color.WHITE);
        nyxis.setTextSize(10);
        nyxis.setTypeface(android.graphics.Typeface.MONOSPACE);
        nyxis.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        toggle = new ImageView(this);
        Bitmap tb = decodeRes(R.drawable.nyxislg, 120);
        if (tb != null) toggle.setImageBitmap(tb);
        toggle.setScaleType(ImageView.ScaleType.CENTER_CROP);
        toggle.setForeground(box(Color.TRANSPARENT, 0xFF666666));
        toggle.setOnTouchListener(new Dragger(this::toggleMin));
        botRow.addView(bOpt);
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        nlp.leftMargin = dp(8);
        botRow.addView(nyxis, nlp);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(dp(28), dp(28));
        tlp.leftMargin = dp(8);
        botRow.addView(toggle, tlp);

        panel.addView(rW);
        panel.addView(rH);
        panel.addView(rD);
        panel.addView(rBtn);
        panel.addView(cbStretch);
        panel.addView(rCross);
        panel.addView(botRow);

        hideWhenMin.add(rW);
        hideWhenMin.add(rH);
        hideWhenMin.add(rD);
        hideWhenMin.add(rBtn);
        hideWhenMin.add(cbStretch);
        hideWhenMin.add(rCross);
        hideWhenMin.add(bOpt);
        hideWhenMin.add(nyxis);
    }

    private void toggleMin() {
        releaseFocus();
        final int ox = botRow.getLeft() + toggle.getLeft();
        final int oy = botRow.getTop() + toggle.getTop();
        minimized = !minimized;
        int vis = minimized ? View.GONE : View.VISIBLE;
        for (View v : hideWhenMin) v.setVisibility(vis);
        panel.setBackground(minimized ? null : panelBg);
        panel.setForeground(minimized ? null : panelBorder);
        panel.getViewTreeObserver().addOnGlobalLayoutListener(new ViewTreeObserver.OnGlobalLayoutListener() {
            @Override
            public void onGlobalLayout() {
                panel.getViewTreeObserver().removeOnGlobalLayoutListener(this);
                int nx = botRow.getLeft() + toggle.getLeft();
                int ny = botRow.getTop() + toggle.getTop();
                moveTo(panelLp.x + (ox - nx), panelLp.y + (oy - ny));
            }
        });
    }

    // ------------------------------------------------------------ crosshair

    private void showCross(boolean on) {
        if (on) {
            if (crossWin != null) return;
            crossWin = new FrameLayout(this);
            fillCross();
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    dp(24), dp(24),
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.CENTER;
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
            wm.addView(crossWin, lp);
        } else if (crossWin != null) {
            try { wm.removeView(crossWin); } catch (Exception ignored) { }
            crossWin = null;
        }
    }

    private void fillCross() {
        crossWin.removeAllViews();
        File f = new File(getFilesDir(), "crosshair.img");
        Bitmap bm = f.exists() ? decodeFile(f, 128) : null;
        FrameLayout.LayoutParams mp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
        if (bm != null) {
            ImageView iv = new ImageView(this);
            iv.setImageBitmap(bm);
            iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
            crossWin.addView(iv, mp);
        } else {
            crossWin.addView(new CrossView(this), mp);
        }
    }

    void reloadCrosshair() {
        main.post(() -> {
            if (crossWin != null) fillCross();
        });
    }

    private void removeOverlay() {
        if (panel != null) {
            try { wm.removeView(panel); } catch (Exception ignored) { }
            panel = null;
        }
        if (crossWin != null) {
            try { wm.removeView(crossWin); } catch (Exception ignored) { }
            crossWin = null;
        }
    }
}
