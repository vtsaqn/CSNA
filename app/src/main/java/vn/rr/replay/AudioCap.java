package vn.rr.replay;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaRecorder;
import android.media.projection.MediaProjection;
import java.nio.ByteBuffer;

/** Thu tiếng (trong máy hoặc micro), nén AAC rồi đẩy vào bộ đệm vòng. */
final class AudioCap {
    private static final int RATE = 48000;
    private final AudioRecord rec;
    private final MediaCodec enc;
    final CodecUtil.Item used;
    private final Thread t;
    private volatile boolean run = true;

    /** mode: 1 = tiếng trong máy, 2 = micro. */

    AudioCap(MediaProjection mp, int mode, java.util.List<CodecUtil.Item> cands, int kbps, RingBuffer rb) throws Exception {
        final int ch = mode == 1 ? 2 : 1;
        int mask = ch == 2 ? AudioFormat.CHANNEL_IN_STEREO : AudioFormat.CHANNEL_IN_MONO;
        AudioFormat af = new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(RATE).setChannelMask(mask).build();
        int min = AudioRecord.getMinBufferSize(RATE, mask, AudioFormat.ENCODING_PCM_16BIT);
        AudioRecord.Builder b = new AudioRecord.Builder().setAudioFormat(af)
                .setBufferSizeInBytes(Math.max(min * 2, 16384));
        if (mode == 1) {
            b.setAudioPlaybackCaptureConfig(new AudioPlaybackCaptureConfiguration.Builder(mp)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN).build());
        } else b.setAudioSource(MediaRecorder.AudioSource.MIC);
        rec = b.build();
        if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
            rec.release();
            throw new IllegalStateException("Không mở được nguồn âm thanh");
        }
        MediaFormat f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, RATE, ch);
        f.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        f.setInteger(MediaFormat.KEY_BIT_RATE, kbps * 1000);
        f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384);
        // Thử lần lượt từng bộ mã hóa (phần cũ/HW trước), lỗi thì sang cái kế tiếp.
        MediaCodec e = null;
        CodecUtil.Item ok = null;
        Exception last = null;
        for (CodecUtil.Item it : cands) {
            MediaCodec c = null;
            try {
                c = MediaCodec.createByCodecName(it.name);
                c.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                c.start();
                e = c;
                ok = it;
                break;
            } catch (Exception x) {
                last = x;
                if (c != null) try { c.release(); } catch (Exception ignored) { }
            }
        }
        if (e == null) {
            rec.release();
            throw last != null ? last : new IllegalStateException("Không có bộ mã hóa AAC");
        }
        enc = e;
        used = ok;
        rec.startRecording();
        t = new Thread(() -> loop(ch, rb), "audio");
        t.start();
    }

    private void loop(int ch, RingBuffer rb) {
        MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
        long frames = 0, t0 = -1;
        try {
            while (run) {
                int idx = enc.dequeueInputBuffer(10_000);
                if (idx >= 0) {
                    ByteBuffer ib = enc.getInputBuffer(idx);
                    ib.clear();
                    int n = rec.read(ib, Math.min(ib.remaining(), 4096 * ch));
                    if (n <= 0) enc.queueInputBuffer(idx, 0, 0, 0, 0);
                    else {
                        long now = System.nanoTime() / 1000, dur = (n / (2 * ch)) * 1_000_000L / RATE;
                        if (t0 < 0) t0 = now - dur;
                        long pts = t0 + frames * 1_000_000L / RATE;
                        if (now - dur - pts > 100_000) { t0 += now - dur - pts; pts = now - dur; } // đồng bộ lại khi nguồn bị ngắt
                        frames += n / (2 * ch);
                        enc.queueInputBuffer(idx, 0, n, pts, 0);
                    }
                }
                int o;
                while ((o = enc.dequeueOutputBuffer(bi, 0)) != MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) rb.setAudioFormat(enc.getOutputFormat());
                    else if (o >= 0) {
                        ByteBuffer ob = enc.getOutputBuffer(o);
                        if (ob != null) rb.onAudio(ob, bi);
                        enc.releaseOutputBuffer(o, false);
                    }
                }
            }
        } catch (Exception ignored) { }
    }

    void stop() {
        run = false;
        try { rec.stop(); } catch (Exception ignored) { }
        try { t.join(1000); } catch (InterruptedException ignored) { }
        try { rec.release(); } catch (Exception ignored) { }
        try { enc.stop(); } catch (Exception ignored) { }
        try { enc.release(); } catch (Exception ignored) { }
    }
}
