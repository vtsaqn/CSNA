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
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Bộ đệm vòng chứa dữ liệu ĐÃ NÉN (H.264/H.265), chia theo GOP (mỗi GOP bắt đầu bằng keyframe).
 * GOP mới nhất ở RAM; vượt hạn mức RAM thì GOP cũ được đẩy xuống file cache.
 */
final class RingBuffer {
    static final class Gop {
        volatile byte[] data = new byte[128 * 1024];
        volatile File file;
        int len, n;
        long[] pts = new long[64];
        int[] sz = new int[64], fl = new int[64];
        long start, end;
        boolean inRam = true;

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

        byte[] bytes() throws IOException {
            byte[] d = data;
            if (d != null) return d;
            byte[] r = new byte[len];
            try (FileInputStream in = new FileInputStream(file)) {
                int o = 0, k;
                while (o < len && (k = in.read(r, o, len - o)) > 0) o += k;
            }
            return r;
        }
    }

    private final ArrayList<Gop> q = new ArrayList<>();
    private Gop cur;
    private MediaFormat fmt;
    private long bufUs = 31_000_000L, ramLimit = 64L << 20, lastPts;
    private File dir;
    private boolean hold;
    private int seq;

    synchronized void config(int bufSec, int ramMb, File cacheDir) {
        bufUs = bufSec * 1_000_000L;
        ramLimit = ramMb * 1024L * 1024L;
        dir = cacheDir;
        File[] old = dir.listFiles();
        if (old != null) for (File f : old) if (f.getName().startsWith("g")) f.delete();
    }

    synchronized void setFormat(MediaFormat f) { fmt = f; }

    synchronized void onFrame(ByteBuffer b, MediaCodec.BufferInfo i) {
        if ((i.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0 || i.size <= 0) return;
        boolean key = (i.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
        if (key && cur != null && cur.n > 0) finish();
        if (cur == null) {
            if (!key) return;
            cur = new Gop();
        }
        cur.add(b, i);
        lastPts = i.presentationTimeUs;
    }

    private void finish() {
        cur.trim();
        q.add(cur);
        cur = null;
        spill();
        evict();
    }

    private void spill() {
        long ram = 0;
        for (Gop g : q) if (g.inRam) ram += g.len;
        for (int k = 0; k < q.size() - 1 && ram > ramLimit; k++) {
            Gop g = q.get(k);
            if (!g.inRam) continue;
            File f = new File(dir, "g" + (seq++) + ".bin");
            try (FileOutputStream o = new FileOutputStream(f)) {
                o.write(g.data, 0, g.len);
            } catch (IOException e) { break; }
            g.file = f;
            g.inRam = false;
            g.data = null;
            ram -= g.len;
        }
    }

    private void evict() {
        if (hold) return;
        while (q.size() >= 2 && lastPts - q.get(1).start >= bufUs) drop(q.remove(0));
    }

    private void drop(Gop g) { if (g.file != null) g.file.delete(); }

    synchronized void clear() {
        for (Gop g : q) drop(g);
        q.clear();
        cur = null;
    }

    /** Lưu `sec` giây gần nhất ra Movies/ReplayRec. Trả về null nếu chưa có dữ liệu. */
    Uri save(ContentResolver cr, int sec) throws Exception {
        List<Gop> list;
        MediaFormat f;
        long last;
        synchronized (this) {
            if (fmt == null) return null;
            list = new ArrayList<>(q);
            if (cur != null && cur.n > 0) list.add(cur.copy());
            if (list.isEmpty()) return null;
            hold = true;
            f = fmt;
            last = lastPts;
        }
        try {
            long cutoff = last - sec * 1_000_000L;
            int first = list.size() - 1;
            while (first > 0 && list.get(first).start > cutoff) first--;
            return mux(cr, f, list.subList(first, list.size()));
        } finally {
            synchronized (this) { hold = false; evict(); }
        }
    }

    private Uri mux(ContentResolver cr, MediaFormat f, List<Gop> gops) throws Exception {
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
                m.start();
                long base = gops.get(0).start;
                MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
                for (Gop g : gops) {
                    byte[] d = g.bytes();
                    ByteBuffer bb = ByteBuffer.wrap(d);
                    int off = 0;
                    for (int k = 0; k < g.n; k++) {
                        bi.set(off, g.sz[k], g.pts[k] - base,
                                (g.fl[k] & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0 ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
                        m.writeSampleData(tr, bb, bi);
                        off += g.sz[k];
                    }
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
