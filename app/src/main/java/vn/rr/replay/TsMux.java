package vn.rr.replay;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;

/** Đóng gói MPEG-TS (H.264/H.265 + AAC ADTS) để ffmpeg/VLC đọc trực tiếp. */
final class TsMux {
    private static final int PMT = 0x1000, VID = 0x100, AUD = 0x101;
    private static final int[] RATES = {96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000};
    private final int[] cc = new int[0x2000];
    private final boolean hevc;
    private volatile boolean hasAudio;
    private long t0 = Long.MIN_VALUE;

    TsMux(boolean hevc, boolean hasAudio) { this.hevc = hevc; this.hasAudio = hasAudio; }

    void setHasAudio(boolean hasAudio) { this.hasAudio = hasAudio; }

    private long ts(long us) {
        if (t0 == Long.MIN_VALUE) t0 = us;
        return (Math.max(0, (us - t0) * 9 / 100 + 90000)) & 0x1FFFFFFFFL;
    }

    byte[] video(byte[] es, long us, boolean key) {
        long pts = ts(us);
        ByteArrayOutputStream o = new ByteArrayOutputStream(es.length + es.length / 40 + 600);
        if (key) { section(o, 0, pat()); section(o, PMT, pmt()); }
        packets(o, VID, pes(0xE0, es, pts, true), true, Math.max(0, pts - 4500));
        return o.toByteArray();
    }

    byte[] audio(byte[] aac, int rate, int ch, long us) {
        int fi = 3;
        for (int i = 0; i < RATES.length; i++) if (RATES[i] == rate) fi = i;
        int len = aac.length + 7;
        byte[] a = new byte[len];
        a[0] = (byte) 0xFF; a[1] = (byte) 0xF1;
        a[2] = (byte) ((1 << 6) | (fi << 2) | ((ch >> 2) & 1));
        a[3] = (byte) (((ch & 3) << 6) | ((len >> 11) & 3));
        a[4] = (byte) (len >> 3);
        a[5] = (byte) (((len & 7) << 5) | 0x1F);
        a[6] = (byte) 0xFC;
        System.arraycopy(aac, 0, a, 7, aac.length);
        ByteArrayOutputStream o = new ByteArrayOutputStream(len + 400);
        packets(o, AUD, pes(0xC0, a, ts(us), false), false, 0);
        return o.toByteArray();
    }

    private static byte[] pes(int sid, byte[] d, long pts, boolean unbounded) {
        byte[] p = new byte[14 + d.length];
        p[2] = 1; p[3] = (byte) sid;
        int len = unbounded || 8 + d.length > 65535 ? 0 : 8 + d.length;
        p[4] = (byte) (len >> 8); p[5] = (byte) len;
        p[6] = (byte) 0x80; p[7] = (byte) 0x80; p[8] = 5;
        p[9] = (byte) (0x21 | (((pts >> 30) & 7) << 1));
        p[10] = (byte) (pts >> 22);
        p[11] = (byte) ((((pts >> 15) & 0x7F) << 1) | 1);
        p[12] = (byte) (pts >> 7);
        p[13] = (byte) (((pts & 0x7F) << 1) | 1);
        System.arraycopy(d, 0, p, 14, d.length);
        return p;
    }

    private void packets(ByteArrayOutputStream o, int pid, byte[] pes, boolean pcr, long pcrBase) {
        int off = 0;
        boolean first = true;
        while (off < pes.length) {
            boolean af = first && pcr;
            int room = 184 - (af ? 8 : 0);
            int n = Math.min(room, pes.length - off), pad = room - n;
            byte[] p = new byte[188];
            p[0] = 0x47; p[1] = (byte) ((first ? 0x40 : 0) | (pid >> 8)); p[2] = (byte) pid;
            p[3] = (byte) (((af || pad > 0) ? 0x30 : 0x10) | (cc[pid]++ & 15));
            int pos = 4;
            if (af) {
                p[pos++] = (byte) (7 + pad); p[pos++] = 0x10;
                p[pos++] = (byte) (pcrBase >> 25); p[pos++] = (byte) (pcrBase >> 17);
                p[pos++] = (byte) (pcrBase >> 9); p[pos++] = (byte) (pcrBase >> 1);
                p[pos++] = (byte) (((pcrBase & 1) << 7) | 0x7E); p[pos++] = 0;
                for (int k = 0; k < pad; k++) p[pos++] = (byte) 0xFF;
            } else if (pad > 0) {
                p[pos++] = (byte) (pad - 1);
                if (pad > 1) { p[pos++] = 0; for (int k = 0; k < pad - 2; k++) p[pos++] = (byte) 0xFF; }
            }
            System.arraycopy(pes, off, p, pos, n);
            o.write(p, 0, 188);
            off += n;
            first = false;
        }
    }

    private void section(ByteArrayOutputStream o, int pid, byte[] sec) {
        byte[] p = new byte[188];
        Arrays.fill(p, (byte) 0xFF);
        p[0] = 0x47; p[1] = (byte) (0x40 | (pid >> 8)); p[2] = (byte) pid;
        p[3] = (byte) (0x10 | (cc[pid]++ & 15)); p[4] = 0;
        System.arraycopy(sec, 0, p, 5, sec.length);
        o.write(p, 0, 188);
    }

    private static byte[] pat() {
        byte[] b = new byte[16];
        byte[] h = {0x00, (byte) 0xB0, 0x0D, 0x00, 0x01, (byte) 0xC1, 0, 0, 0x00, 0x01, (byte) (0xE0 | (PMT >> 8)), (byte) PMT};
        System.arraycopy(h, 0, b, 0, 12);
        return crc(b);
    }

    private byte[] pmt() {
        int n = hasAudio ? 2 : 1, len = 9 + 5 * n + 4;
        byte[] b = new byte[3 + len];
        byte[] h = {0x02, (byte) (0xB0 | (len >> 8)), (byte) len, 0x00, 0x01, (byte) 0xC1, 0, 0,
                (byte) (0xE0 | (VID >> 8)), (byte) VID, (byte) 0xF0, 0x00};
        System.arraycopy(h, 0, b, 0, 12);
        int pos = 12;
        b[pos++] = (byte) (hevc ? 0x24 : 0x1B); b[pos++] = (byte) (0xE0 | (VID >> 8)); b[pos++] = (byte) VID;
        b[pos++] = (byte) 0xF0; b[pos++] = 0;
        if (hasAudio) {
            b[pos++] = 0x0F; b[pos++] = (byte) (0xE0 | (AUD >> 8)); b[pos++] = (byte) AUD;
            b[pos++] = (byte) 0xF0; b[pos] = 0;
        }
        return crc(b);
    }

    /** CRC32 MPEG-2 điền vào 4 byte cuối. */
    private static byte[] crc(byte[] b) {
        int c = 0xFFFFFFFF;
        for (int i = 0; i < b.length - 4; i++) {
            c ^= (b[i] & 0xFF) << 24;
            for (int k = 0; k < 8; k++) c = (c & 0x80000000) != 0 ? (c << 1) ^ 0x04C11DB7 : c << 1;
        }
        for (int i = 0; i < 4; i++) b[b.length - 4 + i] = (byte) (c >> (24 - 8 * i));
        return b;
    }
}
