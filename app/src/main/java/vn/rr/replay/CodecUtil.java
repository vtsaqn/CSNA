package vn.rr.replay;

import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.os.Build;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

final class CodecUtil {
    static final class Item {
        String name, mime, label;
        boolean hw;
        MediaCodecInfo info;
    }

    static int rank(String m) { return m.equals("video/avc") ? 0 : m.equals("video/hevc") ? 1 : 2; }

    static String shortName(String m) {
        return m.equals("video/avc") ? "H.264" : m.equals("video/hevc") ? "H.265" : "AV1";
    }

    static List<Item> list() {
        ArrayList<Item> out = new ArrayList<>();
        for (MediaCodecInfo i : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (!i.isEncoder()) continue;
            for (String t : i.getSupportedTypes()) {
                boolean ok = t.equals("video/avc") || t.equals("video/hevc")
                        || (Build.VERSION.SDK_INT >= 34 && t.equals("video/av01"));
                if (!ok) continue;
                try {
                    MediaCodecInfo.CodecCapabilities c = i.getCapabilitiesForType(t);
                    boolean surf = false;
                    for (int f : c.colorFormats)
                        if (f == MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface) surf = true;
                    if (!surf || c.getVideoCapabilities() == null) continue;
                    Item it = new Item();
                    it.name = i.getName();
                    it.mime = t;
                    it.info = i;
                    it.hw = i.isHardwareAccelerated() && !i.isSoftwareOnly();
                    it.label = (it.hw ? "[HW] " : "[SW] ") + shortName(t) + " · " + it.name;
                    out.add(it);
                } catch (Exception ignored) { }
            }
        }
        Collections.sort(out, (a, b) -> a.hw != b.hw ? (a.hw ? -1 : 1)
                : Integer.compare(rank(a.mime), rank(b.mime)));
        return out;
    }

    /** Bộ mã hóa AAC, phần cứng xếp trước. */
    static List<Item> audioList() {
        ArrayList<Item> out = new ArrayList<>();
        for (MediaCodecInfo i : new MediaCodecList(MediaCodecList.ALL_CODECS).getCodecInfos()) {
            if (!i.isEncoder()) continue;
            for (String t : i.getSupportedTypes()) {
                if (!t.equals("audio/mp4a-latm")) continue;
                Item it = new Item();
                it.name = i.getName();
                it.mime = t;
                it.info = i;
                it.hw = (i.isHardwareAccelerated() && !i.isSoftwareOnly()) || it.name.contains(".hw.");
                it.label = (it.hw ? "[HW] " : "[SW] ") + "AAC-LC · " + it.name;
                out.add(it);
            }
        }
        Collections.sort(out, (a, b) -> a.hw == b.hw ? 0 : (a.hw ? -1 : 1));
        return out;
    }

    static Item find(List<Item> l, String name) {
        for (Item i : l) if (i.name.equals(name)) return i;
        return null;
    }

    static Item best(List<Item> l) {
        for (Item i : l) if (i.hw && i.mime.equals("video/avc")) return i;
        return l.isEmpty() ? null : l.get(0);
    }
}
