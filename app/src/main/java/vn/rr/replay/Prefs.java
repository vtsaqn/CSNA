package vn.rr.replay;

import android.content.Context;
import android.content.SharedPreferences;

final class Prefs {
    static SharedPreferences sp(Context c) { return c.getSharedPreferences("cfg", 0); }
    static String codec(Context c) { return sp(c).getString("codec", ""); }
    static int scale(Context c) { return sp(c).getInt("scale", 75); }
    static int fps(Context c) { return sp(c).getInt("fps", 30); }
    static int mbps(Context c) { return sp(c).getInt("mbps", 6); }
    static int buf(Context c) { return sp(c).getInt("buf", 30); }
    static int ram(Context c) { return sp(c).getInt("ram", 64); }
    static void put(Context c, String k, int v) { sp(c).edit().putInt(k, v).apply(); }
}
