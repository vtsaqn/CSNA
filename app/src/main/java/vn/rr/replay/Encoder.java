package vn.rr.replay;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Surface;
import java.io.IOException;
import java.nio.ByteBuffer;

/** Bộ mã hóa phần cứng nhận hình trực tiếp từ GPU qua Surface (không qua CPU). */
final class Encoder {
    final MediaCodec codec;
    final Surface surface;
    private final HandlerThread ht;

    Encoder(CodecUtil.Item it, int w, int h, int fps, int bitrate, Sink rb) throws IOException {
        this(it, w, h, fps, bitrate, rb, 0.5f, 500_000L, false);
    }

    Encoder(CodecUtil.Item it, int w, int h, int fps, int bitrate, Sink rb,
            float iFrameSec, long repeatUs, boolean lowLatency) throws IOException {
        MediaCodecInfo.CodecCapabilities caps = it.info.getCapabilitiesForType(it.mime);
        MediaFormat f = MediaFormat.createVideoFormat(it.mime, w, h);
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        f.setInteger(MediaFormat.KEY_BIT_RATE, caps.getVideoCapabilities().getBitrateRange().clamp(bitrate));
        f.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        f.setFloat(MediaFormat.KEY_I_FRAME_INTERVAL, iFrameSec);
        boolean cbr = caps.getEncoderCapabilities()
                .isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
        f.setInteger(MediaFormat.KEY_BITRATE_MODE, cbr
                ? MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
                : MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR);
        f.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, repeatUs);
        if (lowLatency) {
            f.setInteger(MediaFormat.KEY_PRIORITY, 0);
            try { f.setInteger(MediaFormat.KEY_LATENCY, 0); } catch (Throwable ignored) { }
        }
        try { f.setFloat("max-fps-to-encoder", fps); } catch (Throwable ignored) { }

        codec = MediaCodec.createByCodecName(it.name);
        ht = new HandlerThread("enc");
        ht.start();
        codec.setCallback(new MediaCodec.Callback() {
            @Override public void onInputBufferAvailable(MediaCodec c, int i) { }
            @Override public void onOutputBufferAvailable(MediaCodec c, int i, MediaCodec.BufferInfo info) {
                try {
                    ByteBuffer b = c.getOutputBuffer(i);
                    if (b != null) rb.onFrame(b, info);
                } catch (Exception ignored) {
                } finally {
                    try { c.releaseOutputBuffer(i, false); } catch (Exception ignored) { }
                }
            }
            @Override public void onError(MediaCodec c, MediaCodec.CodecException e) { }
            @Override public void onOutputFormatChanged(MediaCodec c, MediaFormat nf) { rb.setFormat(nf); }
        }, new Handler(ht.getLooper()));
        codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        surface = codec.createInputSurface();
    }

    void start() { codec.start(); }

    void stop() {
        try { codec.stop(); } catch (Exception ignored) { }
        try { codec.release(); } catch (Exception ignored) { }
        try { surface.release(); } catch (Exception ignored) { }
        ht.quitSafely();
        try { ht.join(500); } catch (InterruptedException ignored) { }
    }
}
