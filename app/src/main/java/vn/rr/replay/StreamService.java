package vn.rr.replay;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.content.res.Configuration;
import android.graphics.Rect;
import android.graphics.drawable.Icon;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.MediaCodecInfo;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.widget.Toast;
import com.myseng.app.live.CloudflareTunnel;
import com.myseng.app.live.TsLatency;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Phát màn hình (và âm thanh) thành luồng MPEG-TS qua mạng. Dùng chung cài đặt hình/tiếng với Ghi hồi tưởng. */
public class StreamService extends Service {
    static final String A_START = "vn.st.START", A_STOP = "vn.st.STOP";
    static final int PORT = 8080;
    static volatile boolean running;
    static volatile StreamHub hubRef;

    private final Handler main = new Handler(Looper.getMainLooper());
    private StreamHub hub;
    private MediaProjection mp;
    private VirtualDisplay vd;
    private Encoder enc;
    private AudioCap audio;

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public int onStartCommand(Intent in, int flags, int id) {
        String a = in == null ? null : in.getAction();
        if (A_START.equals(a)) start(in);
        else stopSelf();
        return START_NOT_STICKY;
    }

    static List<String> addresses() {
        ArrayList<String> out = new ArrayList<>();
        try {
            for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!n.isUp() || n.isLoopback()) continue;
                for (InetAddress a : Collections.list(n.getInetAddresses()))
                    if (a instanceof Inet4Address) out.add(a.getHostAddress());
            }
        } catch (Exception ignored) { }
        return out;
    }

    @SuppressWarnings("deprecation")
    private void start(Intent in) {
        if (running) return;
        getSystemService(NotificationManager.class)
                .createNotificationChannel(new NotificationChannel("st", "Phát luồng", NotificationManager.IMPORTANCE_LOW));
        int am = Prefs.audio(this);
        if (am != 0 && checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            am = 0;
            toast("Chưa cấp quyền ghi âm — chỉ phát hình");
        }
        final int audioMode = am;
        startForeground(2, notif(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                | (audioMode == 2 ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE : 0));
        try {
            Intent data = in.getParcelableExtra("data");
            mp = getSystemService(MediaProjectionManager.class).getMediaProjection(in.getIntExtra("rc", 0), data);
            mp.registerCallback(new MediaProjection.Callback() {
                @Override public void onStop() { main.post(() -> stopSelf()); }
            }, main);

            List<CodecUtil.Item> all = CodecUtil.list();
            CodecUtil.Item item = CodecUtil.find(all, Prefs.codec(this));
            if (item == null) item = CodecUtil.best(all);
            if (item == null) throw new IllegalStateException("Không có bộ mã hóa phù hợp");
            if (!item.mime.equals("video/avc") && !item.mime.equals("video/hevc")) {
                CodecUtil.Item fb = null;
                for (CodecUtil.Item c : all)
                    if (c.mime.equals("video/avc") || c.mime.equals("video/hevc")) { fb = c; break; }
                if (fb == null) throw new IllegalStateException("Không có bộ mã hóa H.264/H.265 cho phát luồng");
                toast("Phát luồng chưa hỗ trợ " + CodecUtil.shortName(item.mime) + " — chuyển sang " + CodecUtil.shortName(fb.mime));
                item = fb;
            }
            int fps = Prefs.fps(this);
            Rect b = getSystemService(android.view.WindowManager.class).getMaximumWindowMetrics().getBounds();
            int ls = Math.max(b.width(), b.height()), ss = Math.min(b.width(), b.height());
            boolean land = getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
            int ww = land ? ls : ss, hh = land ? ss : ls;
            MediaCodecInfo.VideoCapabilities vc = item.info.getCapabilitiesForType(item.mime).getVideoCapabilities();
            double s = Prefs.scale(this) / 100.0;
            int w = al(ww * s), h = al(hh * s);
            while (s > 0.1) {
                w = al(ww * s);
                h = al(hh * s);
                if (vc.isSizeSupported(w, h) && vc.areSizeAndRateSupported(w, h, fps)) break;
                s *= 0.9;
            }
            w = Math.max(w, al(vc.getSupportedWidths().getLower()));
            h = Math.max(h, al(vc.getSupportedHeights().getLower())); // phần trăm quá nhỏ thì nâng lên mức codec hỗ trợ
            TsLatency.Profile lat = TsLatency.get(TsLatency.loadLevel(this));
            hub = new StreamHub(PORT, item.mime.equals("video/hevc"), audioMode != 0, lat.getQueueMax());
            enc = new Encoder(item, w, h, fps, Prefs.mbps(this) * 1_000_000, hub,
                    lat.getIFrameSec(), lat.getRepeatUs(), lat.getLowLatencyHint());
            enc.start();
            vd = mp.createVirtualDisplay("st", w, h, getResources().getDisplayMetrics().densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, enc.surface, null, null);
            if (audioMode != 0) {
                try {
                    List<CodecUtil.Item> cands = new ArrayList<>(CodecUtil.audioList());
                    CodecUtil.Item pick = CodecUtil.find(cands, Prefs.acodec(this));
                    if (pick != null) { cands.remove(pick); cands.add(0, pick); }
                    audio = new AudioCap(mp, audioMode, cands, Prefs.abr(this), hub);
                } catch (Exception e) {
                    audio = null;
                    hub.setHasAudio(false);
                    toast("Không phát được âm thanh: " + e.getMessage());
                }
            }
            hub.listen();
            hubRef = hub;
            if (CloudflareTunnel.loadConfig(this).getEnabled()) {
                CloudflareTunnel.start(this, "screen_stream", PORT);
            }
        } catch (Exception e) {
            toast("Không khởi động được: " + e.getMessage());
            stopSelf();
            return;
        }
        running = true;
    }

    private int al(double v) { return Math.max(16, (int) Math.round(v / 16.0) * 16); }

    private void toast(String s) { main.post(() -> Toast.makeText(getApplicationContext(), s, Toast.LENGTH_LONG).show()); }

    private Notification notif() {
        List<String> ips = addresses();
        String url = ips.isEmpty() ? "chưa có mạng" : "http://" + ips.get(0) + ":" + PORT + "/live.ts";
        PendingIntent pi = PendingIntent.getService(this, 9, new Intent(this, StreamService.class).setAction(A_STOP),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new Notification.Builder(this, "st")
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentTitle("Đang phát luồng màn hình")
                .setContentText(url)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(Icon.createWithResource(this, android.R.drawable.ic_media_pause), "Dừng", pi).build())
                .build();
    }

    @Override public void onDestroy() {
        running = false;
        hubRef = null;
        CloudflareTunnel.stopIfOwner("screen_stream");
        if (hub != null) hub.close();
        try { if (vd != null) vd.release(); } catch (Exception ignored) { }
        if (audio != null) audio.stop();
        if (enc != null) enc.stop();
        try { if (mp != null) mp.stop(); } catch (Exception ignored) { }
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }
}
