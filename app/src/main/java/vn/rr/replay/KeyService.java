package vn.rr.replay;

import android.accessibilityservice.AccessibilityService;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityEvent;

/** Nghe phím giảm âm lượng: 3 lần liên tiếp thì lưu video (chỉ khi đang ghi). Không chặn phím. */
public class KeyService extends AccessibilityService {
    private final long[] t = new long[3];

    @Override public void onAccessibilityEvent(AccessibilityEvent e) { }

    @Override public void onInterrupt() { }

    @Override protected boolean onKeyEvent(KeyEvent e) {
        if (e.getKeyCode() != KeyEvent.KEYCODE_VOLUME_DOWN || e.getAction() != KeyEvent.ACTION_DOWN
                || e.getRepeatCount() != 0) return false;
        ReplayService s = ReplayService.inst;
        if (s == null || !Prefs.volSave(this)) return false;
        long now = e.getEventTime();
        t[0] = t[1]; t[1] = t[2]; t[2] = now;
        if (t[0] != 0 && now - t[0] <= 1500) {
            t[0] = t[1] = t[2] = 0;
            int sec = Prefs.defSec(this);
            s.save(sec != 0 ? sec : Prefs.buf(this));
        }
        return false;
    }
}
