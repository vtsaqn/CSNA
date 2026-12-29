package vn.rr.replay;

import android.content.Context;
import android.content.SharedPreferences;

final class Prefs {
    static SharedPreferences sp(Context c) { return c.getSharedPreferences("cfg", 0); }
    static String codec(Context c) { return sp(c).getString("codec", ""); }
    static int scale(Context c) { return sp(c).getInt("scale", 75); }
    static int fps(Context c) { return sp(c).getInt("fps", 30); }
    static int mbps(Context c) { return sp(c).getInt("mbps", 6); }
    static int buf(Context c) { return 60; } // cố định 60 giây, chỉ trong RAM
    static int audio(Context c) { return sp(c).getInt("audio", 1); } // 0 tắt, 1 trong máy, 2 micro
    static String acodec(Context c) { return sp(c).getString("acodec", ""); }
    static int abr(Context c) { return sp(c).getInt("abr", 128); }
    static boolean bubble(Context c) { return sp(c).getInt("bubble", 1) == 1; }
    static boolean volSave(Context c) { return sp(c).getInt("volsave", 1) == 1; }
    static int defSec(Context c) { return sp(c).getInt("defsec", 0); } // 0 = hỏi mỗi lần
    static void put(Context c, String k, int v) { sp(c).edit().putInt(k, v).apply(); }
}
