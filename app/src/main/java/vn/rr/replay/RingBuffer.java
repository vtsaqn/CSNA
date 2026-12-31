package vn.rr.replay;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.net.Uri;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Bộ đệm vòng chỉ nằm trong RAM, giữ 60 giây gần nhất của hình (chia theo GOP) và tiếng.
 * Phần cũ hơn bị xóa hẳn, không ghi xuống bộ nhớ.
 */
final class RingBuffer implements Sink {
    static final class Gop {
        byte[] data = new byte[128 * 1024];
        int len, n;
        long[] pts = new long[64];
        int[] sz = new int[64], fl = new int[64];
        long start, end;

        void add(ByteBuffer b, MediaCodec.BufferInfo i) {
            if (len + i.size > data.length) data = Arrays.copyOf(data, Math.max(data.length * 2, len + i.size));
            if (n == pts.length) {
                pts = Arrays.copyOf(pts, n * 2);
                sz = Arrays.copyOf(sz, n * 2);
                fl = Arrays.copyOf(fl, n * 2);
            }
            b.position(i.offset);
            b.limit(i.offset + i.size);
            b.get(data, len, i.size);
            pts[n] = i.presentationTimeUs;
            sz[n] = i.size;
            fl[n] = i.flags;
            if (n == 0) start = i.presentationTimeUs;
            end = i.presentationTimeUs;
            n++;
            len += i.size;
        }

        void trim() { data = Arrays.copyOf(data, len); }

        Gop copy() {
            Gop g = new Gop();
            g.data = Arrays.copyOf(data, len);
            g.len = len; g.n = n; g.start = start; g.end = end;
            g.pts = Arrays.copyOf(pts, n);
            g.sz = Arrays.copyOf(sz, n);
            g.fl = Arrays.copyOf(fl, n);
            return g;
        }
    }

    private static final class Au {
        final byte[] d;
        final long pts;
        Au(byte[] d, long pts) { this.d = d; this.pts = pts; }
    }

    static final long KEEP_US = 60_000_000L;

    private final ArrayList<Gop> q = new ArrayList<>();
    private final ArrayList<Au> aq = new ArrayList<>();
    private Gop cur;
    private MediaFormat fmt, afmt;
    private long lastPts;

    @Override public synchronized void setFormat(MediaFormat f) { fmt = f; }

    @Override public synchronized void setAudioFormat(MediaFormat f) { afmt = f; }

    @Override public synchronized void onFrame(ByteBuffer b, MediaCodec.BufferInfo i) {
        if ((i.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0 || i.size <= 0) return;
        boolean key = (i.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
        if (key && cur != null && cur.n > 0) {
            cur.trim();
            q.add(cur);
            cur = null;
            while (q.size() >= 2 && lastPts - q.get(1).start >= KEEP_US) q.remove(0);
            dropOldAudio();
        }
        if (cur == null) {
            if (!key) return;
            cur = new Gop();
        }
        cur.add(b, i);
        lastPts = i.presentationTimeUs;
    }

    @Override public synchronized void onAudio(ByteBuffer b, MediaCodec.BufferInfo i) {
        if ((i.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0 || i.size <= 0) return;
        byte[] d = new byte[i.size];
        b.position(i.offset);
        b.limit(i.offset + i.size);
        b.get(d);
        aq.add(new Au(d, i.presentationTimeUs));
        if (aq.size() > 3000) aq.remove(0); // chưa có hình thì vẫn chặn phình RAM
    }

    // Tiếng cũ hơn GOP cũ nhất của hình không bao giờ được dùng đến.
    private void dropOldAudio() {
        if (q.isEmpty()) return;
        long min = q.get(0).start;
        int k = 0;
        while (k < aq.size() && aq.get(k).pts < min) k++;
        if (k > 0) aq.subList(0, k).clear();
    }

    synchronized void clear() {
        q.clear();
        aq.clear();
        cur = null;
    }

    /** Lưu `sec` giây gần nhất ra Movies/ReplayRec. Trả về null nếu chưa có dữ liệu. */
    Uri save(ContentResolver cr, int sec) throws Exception {
        List<Gop> list;
        List<Au> audio;
        MediaFormat f, af;
        long last;
        synchronized (this) {
            if (fmt == null) return null;
            list = new ArrayList<>(q);
            if (cur != null && cur.n > 0) list.add(cur.copy());
            if (list.isEmpty()) return null;
            audio = new ArrayList<>(aq);
            f = fmt;
            af = afmt;
            last = lastPts;
        }
        long cutoff = last - sec * 1_000_000L;
        int first = list.size() - 1;
        while (first > 0 && list.get(first).start > cutoff) first--;
        List<Gop> selected = list.subList(first, list.size());
        long base = selected.get(0).start;
        ArrayList<Au> selectedAudio = new ArrayList<>();
        for (Au a : audio) if (a.pts >= base && a.pts <= last) selectedAudio.add(a);
        return mux(cr, f, af, selected, selectedAudio);
    }

    private Uri mux(ContentResolver cr, MediaFormat f, MediaFormat af, List<Gop> gops, List<Au> audio) throws Exception {
        String name = "Replay_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + ".mp4";
        ContentValues v = new ContentValues();
        v.put(MediaStore.Video.Media.DISPLAY_NAME, name);
        v.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
        v.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/ReplayRec");
        v.put(MediaStore.Video.Media.IS_PENDING, 1);
        Uri u = cr.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), v);
        if (u == null) throw new IOException("Không tạo được file");
        try {
            try (ParcelFileDescriptor pfd = cr.openFileDescriptor(u, "rw")) {
                MediaMuxer m = new MediaMuxer(pfd.getFileDescriptor(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
                int tr = m.addTrack(f);
                boolean withAudio = af != null && !audio.isEmpty();
                int at = withAudio ? m.addTrack(af) : -1;
                m.start();
                long base = gops.get(0).start;
                MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
                for (Gop g : gops) {
                    ByteBuffer bb = ByteBuffer.wrap(g.data);
                    int off = 0;
                    for (int k = 0; k < g.n; k++) {
                        bi.set(off, g.sz[k], g.pts[k] - base,
                                (g.fl[k] & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0 ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
                        m.writeSampleData(tr, bb, bi);
                        off += g.sz[k];
                    }
                }
                if (withAudio) for (Au a : audio) {
                    if (a.pts < base) continue;
                    bi.set(0, a.d.length, a.pts - base, 0);
                    m.writeSampleData(at, ByteBuffer.wrap(a.d), bi);
                }
                m.stop();
                m.release();
            }
            v.clear();
            v.put(MediaStore.Video.Media.IS_PENDING, 0);
            cr.update(u, v, null, null);
            return u;
        } catch (Exception e) {
            cr.delete(u, null, null);
            throw e;
        }
    }
}
