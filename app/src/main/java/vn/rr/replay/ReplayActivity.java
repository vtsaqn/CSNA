package vn.rr.replay;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;
import java.util.List;
import java.util.function.IntConsumer;

public class ReplayActivity extends Activity {
    static final int[] FPS = {15, 24, 30, 60},
            MBPS = {1, 2, 3, 4, 6, 8, 12, 16, 24}, ABR = {64, 96, 128, 192}, DEFS = {0, 15, 30, 60};

    private List<CodecUtil.Item> codecs;
    private Button btn;
    private TextView info, shz;

    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density); }

    private static int idx(int[] a, int v) {
        for (int i = 0; i < a.length; i++) if (a[i] == v) return i;
        return 0;
    }

    private static String[] strs(int[] a, String suffix) {
        String[] s = new String[a.length];
        for (int i = 0; i < a.length; i++) s[i] = a[i] + suffix;
        return s;
    }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        codecs = CodecUtil.list();
        info = new TextView(this);
        shz = new TextView(this);

        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.VERTICAL);
        int p = dp(16);
        r.setPadding(p, p, p, p);
        ScrollView sv = new ScrollView(this);
        sv.addView(r);
        sv.setFitsSystemWindows(true); // Android 15 vẽ tràn viền
        setContentView(sv);

        TextView t = new TextView(this);
        t.setText("ReplayRec · ghi màn hình hồi tưởng");
        t.setTextSize(20);
        r.addView(t);

        r.addView(button("1. Cấp quyền bong bóng", v -> startActivity(new Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName())))));
        r.addView(button("2. Cấp quyền thông báo", v -> {
            if (Build.VERSION.SDK_INT >= 33) requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 2);
        }));
        r.addView(button("3. (Tuỳ chọn) Cấp quyền qua Shizuku", v -> shizuku()));
        r.addView(shz);
        r.addView(button("4. Bật nhấn âm lượng 3 lần (Trợ năng)", v -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))));

        String[] cl = new String[codecs.size()];
        int cs = 0;
        CodecUtil.Item cur = CodecUtil.find(codecs, Prefs.codec(this));
        if (cur == null) cur = CodecUtil.best(codecs);
        for (int i = 0; i < cl.length; i++) {
            cl[i] = codecs.get(i).label;
            if (codecs.get(i) == cur) cs = i;
        }
        spinner(r, "Codec (HW xếp trước)", cl, cs, i -> getSharedPreferences("cfg", 0).edit().putString("codec", codecs.get(i).name).apply());
        slider(r, "Độ phân giải (so với màn hình)", Prefs.scale(this), v -> Prefs.put(this, "scale", v));
        spinner(r, "Frame rate", strs(FPS, " fps"), idx(FPS, Prefs.fps(this)), i -> Prefs.put(this, "fps", FPS[i]));
        spinner(r, "Bitrate", strs(MBPS, " Mbps"), idx(MBPS, Prefs.mbps(this)), i -> Prefs.put(this, "mbps", MBPS[i]));

        spinner(r, "Nút nổi", new String[]{"Hiện nút nổi", "Ẩn nút nổi (lưu bằng thông báo)"},
                Prefs.bubble(this) ? 0 : 1, i -> Prefs.put(this, "bubble", i == 0 ? 1 : 0));
        spinner(r, "Khi chạm nút nổi", new String[]{"Hỏi mỗi lần", "Lưu 15s ngay", "Lưu 30s ngay", "Lưu 60s ngay"},
                idx(DEFS, Prefs.defSec(this)), i -> Prefs.put(this, "defsec", DEFS[i]));
        spinner(r, "Nhấn giảm âm lượng 3 lần để lưu", new String[]{"Tắt", "Bật"},
                Prefs.volSave(this) ? 1 : 0, i -> Prefs.put(this, "volsave", i));
        spinner(r, "Âm thanh", new String[]{"Tắt", "Âm thanh trong máy", "Micro"}, Prefs.audio(this), i -> {
            Prefs.put(this, "audio", i);
            if (i != 0 && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
                requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 3);
        });
        List<CodecUtil.Item> ac = CodecUtil.audioList();
        String[] al = new String[Math.max(1, ac.size())];
        int as = 0;
        al[0] = "Không có bộ mã hóa AAC";
        for (int i = 0; i < ac.size(); i++) {
            al[i] = ac.get(i).label;
            if (ac.get(i).name.equals(Prefs.acodec(this))) as = i;
        }
        spinner(r, "Codec âm thanh", al, as, i -> {
            if (i < ac.size()) getSharedPreferences("cfg", 0).edit().putString("acodec", ac.get(i).name).apply();
        });
        spinner(r, "Bitrate âm thanh", strs(ABR, " kbps"), idx(ABR, Prefs.abr(this)), i -> Prefs.put(this, "abr", ABR[i]));

        info.setPadding(0, dp(12), 0, dp(12));
        r.addView(info);
        btn = button("", v -> toggle());
        r.addView(btn);
        TextView n = new TextView(this);
        n.setText("Video lưu tại Movies/ReplayRec. Quá 60s thì phần cũ bị xóa. Đổi cài đặt xong cần Dừng rồi Bắt đầu lại.");
        r.addView(n);

        Sh.listen(this::grantThread);
        upd();
    }

    private Button button(String s, View.OnClickListener l) {
        Button x = new Button(this);
        x.setText(s);
        x.setAllCaps(false);
        x.setOnClickListener(l);
        return x;
    }

    /** Thanh trượt 1–100%. */
    private void slider(LinearLayout r, String label, int value, IntConsumer cb) {
        TextView l = new TextView(this);
        l.setPadding(0, dp(12), 0, 0);
        l.setText(label + ": " + value + "%");
        r.addView(l);
        SeekBar s = new SeekBar(this);
        s.setMax(99);
        s.setProgress(Math.max(1, Math.min(100, value)) - 1);
        s.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar b, int p, boolean user) { l.setText(label + ": " + (p + 1) + "%"); }
            @Override public void onStartTrackingTouch(SeekBar b) { }
            @Override public void onStopTrackingTouch(SeekBar b) { cb.accept(b.getProgress() + 1); upd(); }
        });
        r.addView(s);
    }

    private void spinner(LinearLayout r, String label, String[] items, int sel, IntConsumer cb) {
        TextView l = new TextView(this);
        l.setText(label);
        l.setPadding(0, dp(12), 0, 0);
        r.addView(l);
        Spinner s = new Spinner(this);
        ArrayAdapter<String> a = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, items);
        a.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        s.setAdapter(a);
        s.setSelection(sel);
        s.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int i, long id) { cb.accept(i); upd(); }
            @Override public void onNothingSelected(AdapterView<?> p) { }
        });
        r.addView(s);
    }

    private void upd() {
        int mb = Prefs.mbps(this);
        double est = (mb + (Prefs.audio(this) == 0 ? 0 : Prefs.abr(this) / 1000.0)) * 61 / 8.0;
        info.setText(String.format("Giữ 60s gần nhất, chỉ trong RAM: ≈ %.0f MB", est));
        btn.setText(ReplayService.running ? "Dừng ghi" : "Bắt đầu ghi");
        shz.setText(Sh.alive() ? (Sh.granted() ? "Shizuku: sẵn sàng" : "Shizuku: chạy, chưa cấp quyền cho app")
                : "Shizuku: chưa chạy");
    }

    @Override protected void onResume() { super.onResume(); upd(); }

    @Override protected void onDestroy() { Sh.unlisten(); super.onDestroy(); }

    private void toggle() {
        if (ReplayService.running) {
            startService(new Intent(this, ReplayService.class).setAction(ReplayService.A_STOP));
            btn.postDelayed(this::upd, 500);
        } else {
            startActivityForResult(getSystemService(MediaProjectionManager.class).createScreenCaptureIntent(), 1);
        }
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == 1 && res == RESULT_OK) {
            startForegroundService(new Intent(this, ReplayService.class).setAction(ReplayService.A_START)
                    .putExtra("rc", res).putExtra("data", data));
            btn.postDelayed(this::upd, 800);
            moveTaskToBack(true);
        }
    }

    private void shizuku() {
        if (!Sh.alive()) { Toast.makeText(this, "Hãy mở app Shizuku và khởi động nó trước", Toast.LENGTH_LONG).show(); return; }
        if (!Sh.granted()) { Sh.request(); return; }
        grantThread();
    }

    private void grantThread() {
        final Context c = getApplicationContext();
        new Thread(() -> {
            String msg;
            try { Sh.grantAll(c.getPackageName()); msg = "Đã cấp quyền qua Shizuku"; }
            catch (Exception e) { msg = "Shizuku lỗi: " + e.getMessage(); }
            final String m = msg;
            runOnUiThread(() -> { Toast.makeText(c, m, Toast.LENGTH_LONG).show(); upd(); });
        }).start();
    }
}
