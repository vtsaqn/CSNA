package vn.rr.replay;

import android.app.Activity;
import android.content.Intent;
import android.media.projection.MediaProjectionManager;
import android.os.Bundle;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.List;

public class StreamActivity extends Activity {
    private TextView info;
    private Button btn;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        int p = (int) (16 * getResources().getDisplayMetrics().density);
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.VERTICAL);
        r.setPadding(p, p, p, p);
        TextView t = new TextView(this);
        t.setTextSize(22);
        t.setText("Phát luồng màn hình");
        r.addView(t);
        info = new TextView(this);
        info.setTextIsSelectable(true);
        info.setPadding(0, p, 0, p);
        r.addView(info);
        btn = new Button(this);
        btn.setOnClickListener(v -> toggle());
        r.addView(btn);
        Button set = new Button(this);
        set.setText("Cài đặt hình / âm thanh");
        set.setOnClickListener(v -> startActivity(new Intent(this, ReplayActivity.class)));
        r.addView(set);
        ScrollView sv = new ScrollView(this);
        sv.addView(r);
        sv.setFitsSystemWindows(true);
        setContentView(sv);
    }

    @Override protected void onResume() { super.onResume(); upd(); }

    private void upd() {
        btn.setText(StreamService.running ? "Dừng phát" : "Bắt đầu phát");
        List<String> ips = StreamService.addresses();
        String ip = ips.isEmpty() ? "IP_MÁY" : ips.get(0);
        String u = "http://" + ip + ":" + StreamService.PORT + "/live.ts";
        StreamHub h = StreamService.hubRef;
        StringBuilder s = new StringBuilder();
        s.append(StreamService.running ? "Đang phát" + (h == null ? "" : " · " + h.count() + " máy đang xem") : "Chưa phát").append("\n\n");
        s.append("Địa chỉ (cùng Wi-Fi):\n");
        for (String a : ips) s.append("http://").append(a).append(':').append(StreamService.PORT).append("/live.ts\n");
        s.append("\nLưu bằng ffmpeg:\nffmpeg -i ").append(u).append(" -c copy out.ts\n(đổi out.ts thành out.mkv hoặc out.mp4 cũng được; .ts an toàn nhất nếu mất kết nối)\n");
        s.append("\nQua cáp USB:\nadb forward tcp:").append(StreamService.PORT).append(" tcp:").append(StreamService.PORT)
                .append("\nffmpeg -i http://localhost:").append(StreamService.PORT).append("/live.ts -c copy out.ts\n");
        s.append("\nHình và âm thanh dùng cài đặt của Ghi hồi tưởng. Đổi xong cần dừng rồi phát lại.");
        info.setText(s);
    }

    private void toggle() {
        if (StreamService.running) {
            startService(new Intent(this, StreamService.class).setAction(StreamService.A_STOP));
            btn.postDelayed(this::upd, 500);
        } else {
            startActivityForResult(getSystemService(MediaProjectionManager.class).createScreenCaptureIntent(), 1);
        }
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == 1 && res == RESULT_OK && data != null) {
            startForegroundService(new Intent(this, StreamService.class).setAction(StreamService.A_START)
                    .putExtra("rc", res).putExtra("data", data));
            btn.postDelayed(this::upd, 800);
        }
    }
}
