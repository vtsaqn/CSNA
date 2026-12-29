package vn.rr.replay;

import android.content.Context;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Bong bóng nổi: chạm để lưu (hoặc mở menu nếu chưa chọn mặc định), kéo để di chuyển. */
final class Bubble {
    private final ReplayService svc;
    private final WindowManager wm;
    private final LinearLayout root, menu;
    private final TextView dot;
    private final WindowManager.LayoutParams lp;

    Bubble(ReplayService s) {
        svc = s;
        wm = s.getSystemService(WindowManager.class);
        root = new LinearLayout(s);
        root.setOrientation(LinearLayout.VERTICAL);
        dot = btn("●", 0xAAE53935);
        menu = new LinearLayout(s);
        menu.setOrientation(LinearLayout.VERTICAL);
        menu.setVisibility(View.GONE);
        int buf = Prefs.buf(s);
        add("15s", 0xCC1565C0, () -> svc.save(15));
        if (buf >= 30) add("30s", 0xCC2E7D32, () -> svc.save(30));
        if (buf >= 60) add("60s", 0xCC6A1B9A, () -> svc.save(60));
        add("■", 0xCC424242, () -> svc.stopSelf());
        root.addView(dot);
        root.addView(menu);

        lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.x = Prefs.sp(s).getInt("bx", 0);
        lp.y = Prefs.sp(s).getInt("by", dp(200));

        final int slop = ViewConfiguration.get(s).getScaledTouchSlop();
        dot.setOnTouchListener(new View.OnTouchListener() {
            float dx, dy;
            int sx, sy;
            boolean moved;
            boolean longFired;
            final Runnable longPress = () -> { longFired = true; toggle(); };
            @Override public boolean onTouch(View v, MotionEvent e) {
                switch (e.getAction()) {
                    case MotionEvent.ACTION_DOWN:
                        sx = lp.x; sy = lp.y; dx = e.getRawX(); dy = e.getRawY(); moved = false;
                        longFired = false;
                        if (Prefs.defSec(svc) != 0) dot.postDelayed(longPress, ViewConfiguration.getLongPressTimeout());
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        float mx = e.getRawX() - dx, my = e.getRawY() - dy;
                        if (Math.abs(mx) > slop || Math.abs(my) > slop) { moved = true; dot.removeCallbacks(longPress); }
                        if (moved) {
                            lp.x = sx + (int) mx;
                            lp.y = sy + (int) my;
                            wm.updateViewLayout(root, lp);
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                        dot.removeCallbacks(longPress);
                        if (!moved) { if (!longFired) tap(); }
                        else Prefs.put(svc, "bx", lp.x);
                        if (moved) Prefs.put(svc, "by", lp.y);
                        return true;
                }
                return false;
            }
        });
    }

    /** Đã chọn sẵn thời lượng thì chạm là lưu luôn; chạm giữ để mở menu. Chưa chọn thì chạm mở menu. */
    private void tap() {
        int def = Prefs.defSec(svc);
        if (def != 0) svc.save(def);
        else toggle();
    }

    private int dp(int v) { return (int) (v * svc.getResources().getDisplayMetrics().density); }

    private TextView btn(String t, int color) {
        TextView v = new TextView(svc);
        v.setText(t);
        v.setTextColor(0xFFFFFFFF);
        v.setTextSize(12);
        v.setGravity(Gravity.CENTER);
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(color);
        v.setBackground(g);
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(dp(44), dp(44));
        p.topMargin = dp(4);
        v.setLayoutParams(p);
        return v;
    }

    private void add(String t, int color, Runnable r) {
        TextView v = btn(t, color);
        v.setOnClickListener(x -> { toggle(); r.run(); });
        menu.addView(v);
    }

    private void toggle() {
        menu.setVisibility(menu.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE);
        try { wm.updateViewLayout(root, lp); } catch (Exception ignored) { }
    }

    void flash(boolean ok) {
        dot.setText(ok ? "✓" : "!");
        dot.postDelayed(() -> dot.setText("●"), 1200);
    }

    void show() { try { wm.addView(root, lp); } catch (Exception ignored) { } }

    void hide() { try { wm.removeView(root); } catch (Exception ignored) { } }
}
