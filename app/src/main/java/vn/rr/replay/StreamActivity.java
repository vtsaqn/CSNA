package vn.rr.replay;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.media.projection.MediaProjectionManager;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;
import com.myseng.app.live.CloudflareTunnel;
import com.myseng.app.live.TsLatency;
import java.util.List;

public class StreamActivity extends Activity {
    private TextView info, latTitle, latDesc, cfStatus, cfUrlText, domLabel, tokLabel, cfHint;
    private Button btn, cfToggleBtn, cfLoginBtn;
    private CheckBox cfEnable;
    private EditText cfDomain, cfToken;
    private Spinner cfProto, cfMode;

    private final CloudflareTunnel.Listener tunnelListener = state -> updTunnel(state);

    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density); }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        int p = dp(16);
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.VERTICAL);
        r.setPadding(p, p, p, p);

        TextView t = new TextView(this);
        t.setTextSize(22);
        t.setText("Phát luồng màn hình");
        r.addView(t);

        info = new TextView(this);
        info.setTextIsSelectable(true);
        info.setPadding(0, dp(10), 0, dp(10));
        r.addView(info);

        btn = new Button(this);
        btn.setOnClickListener(v -> toggle());
        r.addView(btn);

        // --- Thanh chỉnh chế độ trễ ---
        View div1 = new View(this);
        div1.setBackgroundColor(0x33888888);
        LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(1));
        divLp.setMargins(0, dp(14), 0, dp(10));
        r.addView(div1, divLp);

        latTitle = new TextView(this);
        latTitle.setTextSize(16);
        r.addView(latTitle);

        SeekBar latBar = new SeekBar(this);
        latBar.setMax(TsLatency.PROFILES.length - 1);
        int curLat = TsLatency.loadLevel(this);
        latBar.setProgress(curLat);
        latBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int prog, boolean fromUser) {
                updLatency(prog);
            }
            @Override public void onStartTrackingTouch(SeekBar sb) { }
            @Override public void onStopTrackingTouch(SeekBar sb) {
                TsLatency.saveLevel(StreamActivity.this, sb.getProgress());
                updLatency(sb.getProgress());
            }
        });
        r.addView(latBar);

        latDesc = new TextView(this);
        latDesc.setPadding(0, dp(2), 0, dp(6));
        r.addView(latDesc);
        updLatency(curLat);

        // --- Cloudflare Tunnel (live.sanq.fun) ---
        View div2 = new View(this);
        div2.setBackgroundColor(0x33888888);
        LinearLayout.LayoutParams divLp2 = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(1));
        divLp2.setMargins(0, dp(12), 0, dp(10));
        r.addView(div2, divLp2);

        TextView cfTitle = new TextView(this);
        cfTitle.setTextSize(18);
        cfTitle.setText("Cloudflare Tunnel (mở port ra ngoài)");
        r.addView(cfTitle);

        CloudflareTunnel.Config cfCfg = CloudflareTunnel.loadConfig(this);
        cfEnable = new CheckBox(this);
        cfEnable.setText("Tự bật Tunnel khi bắt đầu phát");
        cfEnable.setChecked(cfCfg.getEnabled());
        cfEnable.setOnCheckedChangeListener((cb, chk) -> CloudflareTunnel.saveEnabled(this, chk));
        r.addView(cfEnable);

        TextView modeLabel = new TextView(this);
        modeLabel.setText("Chế độ Tunnel:");
        r.addView(modeLabel);

        cfMode = new Spinner(this);
        String[] modeNames = {"Quick (không cần tài khoản)", "Tên miền riêng (Cloudflare Login)", "Token (Zero Trust)"};
        cfMode.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item, modeNames));
        cfMode.setSelection(cfCfg.isQuick() ? 0 : (cfCfg.isLogin() ? 1 : 2));
        cfMode.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> av, View v, int pos, long id) {
                String want = pos == 0 ? CloudflareTunnel.MODE_QUICK
                        : (pos == 1 ? CloudflareTunnel.MODE_LOGIN : CloudflareTunnel.MODE_TOKEN);
                if (!want.equals(CloudflareTunnel.loadConfig(StreamActivity.this).getMode())) {
                    if (CloudflareTunnel.isRunning()) CloudflareTunnel.stop();
                    CloudflareTunnel.saveMode(StreamActivity.this, want);
                }
                updModeUi();
                updTunnel(CloudflareTunnel.currentState());
            }
            @Override public void onNothingSelected(AdapterView<?> av) { }
        });
        r.addView(cfMode);

        domLabel = new TextView(this);
        domLabel.setText("Tên miền Public Hostname:");
        r.addView(domLabel);
        cfDomain = new EditText(this);
        cfDomain.setSingleLine(true);
        cfDomain.setHint(CloudflareTunnel.DEFAULT_DOMAIN);
        cfDomain.setText(cfCfg.getDomain());
        cfDomain.addTextChangedListener(new SimpleWatcher() {
            @Override public void afterTextChanged(Editable s) {
                CloudflareTunnel.saveDomain(StreamActivity.this, s.toString());
                updTunnel(CloudflareTunnel.currentState());
            }
        });
        r.addView(cfDomain);

        tokLabel = new TextView(this);
        tokLabel.setText("Cloudflare Tunnel Token (tự lọc --token nếu dán cả lệnh):");
        r.addView(tokLabel);
        cfToken = new EditText(this);
        cfToken.setSingleLine(true);
        cfToken.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        cfToken.setHint("eyJhIjoi...");
        cfToken.setText(cfCfg.getToken());
        cfToken.addTextChangedListener(new SimpleWatcher() {
            @Override public void afterTextChanged(Editable s) {
                CloudflareTunnel.saveToken(StreamActivity.this, s.toString());
            }
        });
        r.addView(cfToken);

        TextView pLabel = new TextView(this);
        pLabel.setText("Giao thức Tunnel:");
        r.addView(pLabel);
        cfProto = new Spinner(this);
        ArrayAdapter<String> pa = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item, CloudflareTunnel.PROTOCOLS);
        cfProto.setAdapter(pa);
        int pi = 0;
        for (int i = 0; i < CloudflareTunnel.PROTOCOLS.length; i++) {
            if (CloudflareTunnel.PROTOCOLS[i].equals(cfCfg.getProtocol())) pi = i;
        }
        cfProto.setSelection(pi);
        cfProto.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> av, View v, int pos, long id) {
                CloudflareTunnel.saveProtocol(StreamActivity.this, CloudflareTunnel.PROTOCOLS[pos]);
            }
            @Override public void onNothingSelected(AdapterView<?> av) { }
        });
        r.addView(cfProto);

        cfStatus = new TextView(this);
        cfStatus.setPadding(0, dp(8), 0, dp(4));
        r.addView(cfStatus);

        cfUrlText = new TextView(this);
        cfUrlText.setTextIsSelectable(true);
        cfUrlText.setPadding(0, 0, 0, dp(8));
        r.addView(cfUrlText);

        LinearLayout cfBtns = new LinearLayout(this);
        cfBtns.setOrientation(LinearLayout.HORIZONTAL);
        cfToggleBtn = new Button(this);
        cfToggleBtn.setOnClickListener(v -> toggleTunnel());
        cfBtns.addView(cfToggleBtn, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        Button copyBtn = new Button(this);
        copyBtn.setText("Copy URL");
        copyBtn.setOnClickListener(v -> copyPublicUrl());
        cfBtns.addView(copyBtn, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        r.addView(cfBtns);

        cfLoginBtn = new Button(this);
        cfLoginBtn.setText("Mở trang đăng nhập Cloudflare");
        cfLoginBtn.setVisibility(View.GONE);
        cfLoginBtn.setOnClickListener(v -> {
            String u = CloudflareTunnel.currentState().getLoginUrl();
            if (u != null && !u.isEmpty()) {
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(u)));
                } catch (Exception e) {
                    Toast.makeText(this, "Không mở được trình duyệt: " + e.getMessage(), Toast.LENGTH_SHORT).show();
                }
            }
        });
        r.addView(cfLoginBtn);

        cfHint = new TextView(this);
        cfHint.setTextSize(12);
        cfHint.setPadding(0, dp(6), 0, dp(10));
        r.addView(cfHint);
        updModeUi();

        Button set = new Button(this);
        set.setText("Cài đặt hình / âm thanh");
        set.setOnClickListener(v -> startActivity(new Intent(this, ReplayActivity.class)));
        r.addView(set);

        ScrollView sv = new ScrollView(this);
        sv.addView(r);
        sv.setFitsSystemWindows(true);
        setContentView(sv);
    }

    @Override protected void onResume() {
        super.onResume();
        CloudflareTunnel.addListener(tunnelListener);
        upd();
    }

    @Override protected void onPause() {
        CloudflareTunnel.removeListener(tunnelListener);
        super.onPause();
    }

    private void updLatency(int level) {
        TsLatency.Profile pr = TsLatency.get(level);
        latTitle.setText("Chế độ trễ: " + pr.getLabel());
        latDesc.setText(pr.getDesc() + " (áp dụng khi bắt đầu phát lại)");
    }

    private void updModeUi() {
        if (domLabel == null || cfMode == null) return;
        CloudflareTunnel.Config cfg = CloudflareTunnel.loadConfig(this);
        boolean quick = cfg.isQuick();
        int dv = quick ? View.GONE : View.VISIBLE;
        int tv = cfg.getMode().equals(CloudflareTunnel.MODE_TOKEN) ? View.VISIBLE : View.GONE;
        domLabel.setVisibility(dv);
        cfDomain.setVisibility(dv);
        tokLabel.setVisibility(tv);
        cfToken.setVisibility(tv);
        if (cfHint != null) {
            if (quick) {
                cfHint.setText("Quick Tunnel không cần tài khoản hay Zero Trust: mỗi lần bật sẽ tạo URL ngẫu nhiên dạng "
                        + "https://<tên-ngẫu-nhiên>.trycloudflare.com trỏ về cổng " + StreamService.PORT
                        + " của máy. Dùng URL này với ffmpeg/VLC/trình phát.");
            } else if (cfg.isLogin()) {
                cfHint.setText("Lần đầu bấm Bật sẽ mở trang đăng nhập Cloudflare: đăng nhập tài khoản quản lý "
                        + cfg.cleanDomain() + " và cấp quyền. App tự tạo Named Tunnel + DNS CNAME trỏ "
                        + cfg.cleanDomain() + " về cổng " + StreamService.PORT
                        + " (không cần Zero Trust dashboard). Sau đó chỉ cần bật/tắt bình thường.");
            } else {
                cfHint.setText("Cấu hình 1 lần trên Cloudflare Zero Trust → Networks → Tunnels → Public Hostname:\n"
                        + "• Hostname: live.sanq.fun\n• Service: http://localhost:" + StreamService.PORT);
            }
        }
    }

    private void updTunnel(CloudflareTunnel.State state) {
        CloudflareTunnel.Config cfg = CloudflareTunnel.loadConfig(this);
        String pub;
        if (cfg.isQuick()) {
            pub = state.getPublicUrl();
            if (pub == null || pub.isEmpty()) pub = "(chưa có — bật Tunnel để nhận URL)";
        } else {
            pub = cfg.publicTsUrl();
        }
        String binHint = CloudflareTunnel.isBinaryAvailable(this)
                ? "" : "\n(Chú ý: không tìm thấy libcloudflared.so trên thiết bị này)";
        cfStatus.setText("Trạng thái Tunnel: " + state.getMessage() + binHint);
        String loginUrl = state.getLoginUrl();
        String loginLine = (loginUrl != null && !loginUrl.isEmpty())
                ? "\nĐăng nhập Cloudflare (chạm giữ để copy):\n" + loginUrl : "";
        String urlLine = pub.startsWith("http")
                ? "\nffmpeg -i " + pub + " -c copy out.ts" : "";
        cfUrlText.setText("URL ngoài mạng: " + pub + urlLine + loginLine);
        if (cfLoginBtn != null) {
            cfLoginBtn.setVisibility((loginUrl != null && !loginUrl.isEmpty()) ? View.VISIBLE : View.GONE);
        }
        cfToggleBtn.setText(state.isRunning() ? "Tắt Tunnel" : "Bật Tunnel ngay");
    }

    private void toggleTunnel() {
        if (CloudflareTunnel.isRunning()) {
            CloudflareTunnel.stop();
        } else {
            CloudflareTunnel.saveDomain(this, cfDomain.getText().toString());
            CloudflareTunnel.saveToken(this, cfToken.getText().toString());
            CloudflareTunnel.start(this, "screen_ui", StreamService.PORT);
        }
    }

    private void copyPublicUrl() {
        String pub = CloudflareTunnel.loadConfig(this).publicTsUrl();
        ClipboardManager cm = getSystemService(ClipboardManager.class);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("live.ts URL", pub));
            Toast.makeText(this, "Đã copy: " + pub, Toast.LENGTH_SHORT).show();
        }
    }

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
        s.append("\nLưu bằng ffmpeg:\nffmpeg -i ").append(u).append(" -c copy out.ts\n");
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

    private abstract static class SimpleWatcher implements TextWatcher {
        @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
        @Override public void onTextChanged(CharSequence s, int start, int before, int count) { }
    }
}
