package vn.rr.replay;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.content.res.Configuration;
import android.graphics.Rect;
import android.graphics.drawable.Icon;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.MediaCodecInfo;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.widget.Toast;
import java.util.List;

public class ReplayService extends Service {
    static final String A_START = "vn.rr.START", A_SAVE = "vn.rr.SAVE", A_STOP = "vn.rr.STOP";
    static volatile boolean running;

    private final RingBuffer rb = new RingBuffer();
    private final Handler main = new Handler(Looper.getMainLooper());
    private HandlerThread work;
    private Handler wh;
    private MediaProjection mp;
    private VirtualDisplay vd;
    private Encoder enc;
    private AudioCap audio;
    private Bubble bubble;
    static volatile ReplayService inst;
    private CodecUtil.Item item;
    private int fps, bitrate, scale, dpi, longSide, shortSide;
    private boolean land;

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public int onStartCommand(Intent in, int flags, int id) {
        String a = in == null ? null : in.getAction();
        if (A_START.equals(a)) start(in);
        else if (A_SAVE.equals(a)) save(in.getIntExtra("sec", 15));
        else if (A_STOP.equals(a) || a == null) stopSelf();
        return START_NOT_STICKY;
    }

    @SuppressWarnings("deprecation")
    private void start(Intent in) {
        if (running) return;
        work = new HandlerThread("work");
        work.start();
        wh = new Handler(work.getLooper());
        NotificationChannel ch = new NotificationChannel("rr", "ReplayRec", NotificationManager.IMPORTANCE_LOW);
        getSystemService(NotificationManager.class).createNotificationChannel(ch);
        int am = Prefs.audio(this);
        if (am != 0 && checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            am = 0;
            toast("Chưa cấp quyền ghi âm — chỉ ghi hình");
        }
        final int audioMode = am;
        startForeground(1, notif(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                | (audioMode == 2 ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE : 0));
        try {
            Intent data = in.getParcelableExtra("data");
            mp = getSystemService(MediaProjectionManager.class).getMediaProjection(in.getIntExtra("rc", 0), data);
            mp.registerCallback(new MediaProjection.Callback() {
                @Override public void onStop() { main.post(() -> stopSelf()); }
            }, main);

            List<CodecUtil.Item> all = CodecUtil.list();
            item = CodecUtil.find(all, Prefs.codec(this));
            if (item == null) item = CodecUtil.best(all);
            if (item == null) throw new IllegalStateException("Không có bộ mã hóa phù hợp");
            fps = Prefs.fps(this);
            bitrate = Prefs.mbps(this) * 1_000_000;
            scale = Prefs.scale(this);
            dpi = getResources().getDisplayMetrics().densityDpi;
            Rect b = getSystemService(android.view.WindowManager.class).getMaximumWindowMetrics().getBounds();
            longSide = Math.max(b.width(), b.height());
            shortSide = Math.min(b.width(), b.height());
            land = getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;

            rb.clear();
            int[] s = size();
            enc = new Encoder(item, s[0], s[1], fps, bitrate, rb);
            enc.start();
            vd = mp.createVirtualDisplay("rr", s[0], s[1], dpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, enc.surface, null, null);
            if (audioMode != 0) {
                try {
                    java.util.List<CodecUtil.Item> cands = new java.util.ArrayList<>(CodecUtil.audioList());
                    CodecUtil.Item pick = CodecUtil.find(cands, Prefs.acodec(this));
                    if (pick != null) { cands.remove(pick); cands.add(0, pick); }
                    audio = new AudioCap(mp, audioMode, cands, Prefs.abr(this), rb);
                    toast("Âm thanh: " + audio.used.label);
                } catch (Exception e) {
                    audio = null;
                    toast("Không ghi được âm thanh: " + e.getMessage());
                }
            }
        } catch (Exception e) {
            toast("Không khởi động được: " + e.getMessage());
            stopSelf();
            return;
        }
        running = true;
        inst = this;
        if (Prefs.bubble(this) && Settings.canDrawOverlays(this)) {
            bubble = new Bubble(this);
            bubble.show();
        } else if (Prefs.bubble(this)) toast("Chưa cấp quyền bong bóng — dùng nút trong thông báo");
    }

    private int align(double v) { return Math.max(16, (int) Math.round(v / 16.0) * 16); }

    private int[] size() {
        int ww = land ? longSide : shortSide, hh = land ? shortSide : longSide;
        MediaCodecInfo.VideoCapabilities vc = item.info.getCapabilitiesForType(item.mime).getVideoCapabilities();
        double s = scale / 100.0;
        int w = align(ww * s), h = align(hh * s);
        while (s > 0.1) {
            w = align(ww * s);
            h = align(hh * s);
            if (vc.isSizeSupported(w, h) && vc.areSizeAndRateSupported(w, h, fps)) break;
            s *= 0.9;
        }
        w = Math.max(w, align(vc.getSupportedWidths().getLower()));
        h = Math.max(h, align(vc.getSupportedHeights().getLower())); // phần trăm quá nhỏ thì nâng lên mức codec hỗ trợ
        return new int[]{w, h};
    }

    @Override public void onConfigurationChanged(Configuration c) {
        super.onConfigurationChanged(c);
        if (running && wh != null) wh.post(this::rotate);
    }

    private void rotate() {
        boolean nl = getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
        if (!running || nl == land) return;
        land = nl;
        try {
            vd.setSurface(null);
            enc.stop();
            rb.clear(); // đổi kích thước → không ghép được vào cùng 1 file
            int[] s = size();
            enc = new Encoder(item, s[0], s[1], fps, bitrate, rb);
            enc.start();
            vd.resize(s[0], s[1], dpi);
            vd.setSurface(enc.surface);
        } catch (Exception e) {
            toast("Lỗi khi xoay màn hình: " + e.getMessage());
            main.post(this::stopSelf);
        }
    }

    void save(int sec) {
        if (!running || wh == null) return;
        wh.post(() -> {
            boolean ok = false;
            try {
                Uri u = rb.save(getContentResolver(), sec);
                if (u == null) toast("Chưa có dữ liệu để lưu");
                else { ok = true; toast("Đã lưu " + sec + "s → Movies/ReplayRec"); }
            } catch (Exception e) {
                toast("Lỗi lưu: " + e.getMessage());
            }
            final boolean r = ok;
            main.post(() -> { if (bubble != null) bubble.flash(r); });
        });
    }

    private void toast(String s) {
        main.post(() -> Toast.makeText(getApplicationContext(), s, Toast.LENGTH_LONG).show());
    }

    private Notification.Action act(String title, String action, int sec, int req) {
        Intent i = new Intent(this, ReplayService.class).setAction(action).putExtra("sec", sec);
        PendingIntent pi = PendingIntent.getService(this, req, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new Notification.Action.Builder(Icon.createWithResource(this, android.R.drawable.ic_menu_save), title, pi).build();
    }

    private Notification notif() {
        Notification.Builder b = new Notification.Builder(this, "rr")
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentTitle("ReplayRec đang ghi hồi tưởng")
                .setContentText("Giữ 60s gần nhất trong RAM" + (Prefs.audio(this) == 0 ? "" : " + âm thanh"))
                .setOngoing(true)
                .addAction(act("Lưu 30s", A_SAVE, 30, 1));
        if (Prefs.buf(this) >= 60) b.addAction(act("Lưu 60s", A_SAVE, 60, 2));
        b.addAction(act("Dừng", A_STOP, 0, 3));
        return b.build();
    }

    @Override public void onDestroy() {
        running = false;
        inst = null;
        if (bubble != null) bubble.hide();
        if (wh != null) wh.removeCallbacksAndMessages(null);
        try { if (vd != null) vd.release(); } catch (Exception ignored) { }
        if (audio != null) audio.stop();
        if (enc != null) enc.stop();
        try { if (mp != null) mp.stop(); } catch (Exception ignored) { }
        rb.clear();
        if (work != null) work.quitSafely();
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }
}
