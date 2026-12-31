package vn.rr.replay;

import android.media.MediaCodec;
import android.media.MediaFormat;
import java.nio.ByteBuffer;

/** Nơi nhận hình/tiếng đã mã hóa: bộ đệm hồi tưởng hoặc máy chủ luồng. */
interface Sink {
    void setFormat(MediaFormat f);
    void onFrame(ByteBuffer b, MediaCodec.BufferInfo i);
    void setAudioFormat(MediaFormat f);
    void onAudio(ByteBuffer b, MediaCodec.BufferInfo i);
}
