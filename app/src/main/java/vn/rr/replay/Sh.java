package vn.rr.replay;

import android.content.pm.PackageManager;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import rikka.shizuku.Shizuku;

/** Cầu nối Shizuku: cấp quyền bằng lệnh shell (appops/pm) để bỏ bớt hộp thoại. */
final class Sh {
    private static Shizuku.OnRequestPermissionResultListener L;

    static boolean alive() { try { return Shizuku.pingBinder(); } catch (Throwable t) { return false; } }

    static boolean granted() {
        try { return Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED; }
        catch (Throwable t) { return false; }
    }

    static void request() { try { Shizuku.requestPermission(1); } catch (Throwable ignored) { } }

    static void listen(Runnable onGranted) {
        try {
            L = (code, res) -> { if (res == PackageManager.PERMISSION_GRANTED) onGranted.run(); };
            Shizuku.addRequestPermissionResultListener(L);
        } catch (Throwable ignored) { }
    }

    static void unlisten() {
        try { if (L != null) Shizuku.removeRequestPermissionResultListener(L); } catch (Throwable ignored) { }
    }

    static String exec(String cmd) throws Exception {
        Method m = Shizuku.class.getDeclaredMethod("newProcess", String[].class, String[].class, String.class);
        m.setAccessible(true);
        Process p = (Process) m.invoke(null, new String[]{"sh", "-c", cmd + " 2>&1"}, null, null);
        StringBuilder sb = new StringBuilder();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
            String s;
            while ((s = r.readLine()) != null) sb.append(s).append('\n');
        }
        p.waitFor();
        return sb.toString();
    }

    static String grantAll(String pkg) throws Exception {
        return exec("appops set " + pkg + " PROJECT_MEDIA allow;"
                + "appops set " + pkg + " SYSTEM_ALERT_WINDOW allow;"
                + "pm grant " + pkg + " android.permission.POST_NOTIFICATIONS;"
                + "pm grant " + pkg + " android.permission.RECORD_AUDIO;"
                + "dumpsys deviceidle whitelist +" + pkg);
    }
}
