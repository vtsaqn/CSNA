package com.myseng.app.live

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Bộ mã hóa âm thanh AAC-LC chạy liên tục theo đồng hồ cố định (monotonic).
 * Dù mất Micro, mất quyền hệ thống hay mất luồng, vẫn đẩy âm thanh im lặng đều đặn
 * để luồng livestream RTMP/TS không bao giờ bị đứt tiếng hoặc lệch hình.
 */
class LiveAudioEngine(
    private val sampleRate: Int,
    private val channels: Int,
    private val bitrateKbps: Int,
    private val preferredCodec: String,
    private val streamBufferProvider: () -> Pair<PcmResamplerBuffer?, Float>,
    private val backgroundBufferProvider: () -> List<Pair<PcmResamplerBuffer, Float>>,
    private val modeProvider: () -> AudioSourceMode,
    private val micVolumeProvider: () -> Float,
    private val streamVolumeProvider: () -> Float,
    private val hasMicPermission: () -> Boolean,
    private val mediaProjectionProvider: () -> MediaProjection?,
    private val onFormat: (MediaFormat) -> Unit,
    private val onEncoded: (ByteBuffer, MediaCodec.BufferInfo) -> Unit,
    private val onActiveLabel: (String) -> Unit
) {
    private var codec: MediaCodec? = null
    private var micRecord: AudioRecord? = null
    private var sysRecord: AudioRecord? = null
    private var sysProjectionRef: MediaProjection? = null
    private var thread: Thread? = null
    @Volatile
    private var running = false
    private var activeCodecName = ""

    fun start() {
        if (running) return
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrateKbps * 1000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        val candidates = LiveCodecUtil.orderedAudioEncoders(preferredCodec)
        var picked: MediaCodec? = null
        var lastErr: Exception? = null
        for (opt in candidates) {
            var c: MediaCodec? = null
            try {
                c = MediaCodec.createByCodecName(opt.name)
                c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                c.start()
                picked = c
                activeCodecName = opt.name
                break
            } catch (e: Exception) {
                lastErr = e
                runCatching { c?.release() }
            }
        }
        if (picked == null) throw (lastErr ?: IllegalStateException("Không có bộ mã hóa AAC"))
        codec = picked
        running = true
        thread = Thread(::pumpLoop, "live-audio").apply { start() }
    }

    private fun pumpLoop() {
        val enc = codec ?: return
        val samplesPerFrame = 1024
        val totalSamples = samplesPerFrame * channels
        val pcmBytes = totalSamples * 2
        val frameDurNs = (samplesPerFrame * 1_000_000_000L) / sampleRate
        val mixBuf = IntArray(totalSamples)
        val micBuf = ShortArray(totalSamples)
        val sysBuf = ShortArray(totalSamples)
        val strBuf = ShortArray(totalSamples)
        val bgBuf = ShortArray(totalSamples)
        val outShort = ShortArray(totalSamples)
        val outBytes = ByteArray(pcmBytes)
        val bi = MediaCodec.BufferInfo()

        val startNs = System.nanoTime()
        var frameIdx = 0L
        var lastLabel = ""

        try {
            while (running) {
                val targetNs = startNs + frameIdx * frameDurNs
                val waitNs = targetNs - System.nanoTime()
                if (waitNs > 1_000_000L) {
                    Thread.sleep(waitNs / 1_000_000L, (waitNs % 1_000_000L).toInt())
                }

                val mode = modeProvider()
                val wantMic = mode == AudioSourceMode.MIC || mode == AudioSourceMode.MIX_STREAM_MIC
                val wantSys = mode == AudioSourceMode.SYSTEM
                val wantStream = mode == AudioSourceMode.STREAM || mode == AudioSourceMode.MIX_STREAM_MIC
                val wantBackground = mode != AudioSourceMode.NONE

                ensureMic(wantMic)
                ensureSystemAudio(wantSys)

                mixBuf.fill(0)
                var gotAny = false
                val labelParts = mutableListOf<String>()

                if (wantMic) {
                    val rec = micRecord
                    if (rec != null) {
                        val read = runCatching { rec.read(micBuf, 0, totalSamples, AudioRecord.READ_NON_BLOCKING) }
                            .getOrDefault(0)
                        if (read > 0) {
                            val vol = micVolumeProvider().coerceIn(0f, 2f)
                            for (i in 0 until read) mixBuf[i] += (micBuf[i] * vol).toInt()
                            gotAny = true
                            labelParts += "Mic"
                        }
                    }
                }

                if (wantSys) {
                    val rec = sysRecord
                    if (rec != null) {
                        val read = runCatching { rec.read(sysBuf, 0, totalSamples, AudioRecord.READ_NON_BLOCKING) }
                            .getOrDefault(0)
                        if (read > 0) {
                            val vol = streamVolumeProvider().coerceIn(0f, 2f)
                            for (i in 0 until read) mixBuf[i] += (sysBuf[i] * vol).toInt()
                            gotAny = true
                            labelParts += "Hệ thống"
                        }
                    }
                }

                if (wantStream) {
                    val (ring, layerVol) = streamBufferProvider()
                    if (ring != null) {
                        val read = ring.readInto(strBuf, totalSamples)
                        if (read > 0) {
                            val vol = (streamVolumeProvider() * layerVol).coerceIn(0f, 2.5f)
                            for (i in 0 until read) mixBuf[i] += (strBuf[i] * vol).toInt()
                            gotAny = true
                            labelParts += "Luồng"
                        }
                    }
                }

                if (wantBackground) {
                    var bgAny = false
                    val rings = backgroundBufferProvider()
                    for ((ring, layerVol) in rings) {
                        bgBuf.fill(0)
                        val read = ring.readInto(bgBuf, totalSamples)
                        if (read > 0) {
                            val vol = layerVol.coerceIn(0f, 2.5f)
                            for (i in 0 until read) mixBuf[i] += (bgBuf[i] * vol).toInt()
                            bgAny = true
                        }
                    }
                    if (bgAny) {
                        gotAny = true
                        labelParts += "Nhạc nền"
                    }
                }

                val label = when {
                    mode == AudioSourceMode.NONE -> "Tắt tiếng"
                    gotAny -> labelParts.joinToString(" + ")
                    else -> "${mode.label} (im lặng)"
                }
                if (label != lastLabel) {
                    lastLabel = label
                    onActiveLabel(label)
                }

                for (i in 0 until totalSamples) {
                    outShort[i] = mixBuf[i].coerceIn(-32768, 32767).toShort()
                }
                ByteBuffer.wrap(outBytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(outShort)

                val inIdx = enc.dequeueInputBuffer(10_000)
                if (inIdx >= 0) {
                    val ib = enc.getInputBuffer(inIdx)
                    if (ib != null) {
                        ib.clear()
                        ib.put(outBytes)
                        val ptsUs = (frameIdx * samplesPerFrame * 1_000_000L) / sampleRate
                        enc.queueInputBuffer(inIdx, 0, pcmBytes, ptsUs, 0)
                    }
                }

                var outIdx = enc.dequeueOutputBuffer(bi, 0)
                while (outIdx != MediaCodec.INFO_TRY_AGAIN_LATER) {
                    when {
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> onFormat(enc.outputFormat)
                        outIdx >= 0 -> {
                            val ob = enc.getOutputBuffer(outIdx)
                            if (ob != null) onEncoded(ob, bi)
                            enc.releaseOutputBuffer(outIdx, false)
                        }
                    }
                    outIdx = enc.dequeueOutputBuffer(bi, 0)
                }
                frameIdx++
            }
        } catch (_: Exception) {
        } finally {
            releaseMic()
            releaseSystemAudio()
        }
    }

    @SuppressLint("MissingPermission")
    private fun ensureMic(want: Boolean) {
        if (!want || !hasMicPermission()) {
            releaseMic()
            return
        }
        if (micRecord != null) return
        val mask = if (channels == 2) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO
        val min = AudioRecord.getMinBufferSize(sampleRate, mask, AudioFormat.ENCODING_PCM_16BIT)
            .coerceAtLeast(8192)
        runCatching {
            val rec = AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.MIC)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(mask)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(min * 2, 16384))
                .build()
            if (rec.state == AudioRecord.STATE_INITIALIZED) {
                rec.startRecording()
                micRecord = rec
            } else {
                rec.release()
            }
        }
    }

    private fun releaseMic() {
        val r = micRecord ?: return
        micRecord = null
        runCatching { r.stop() }
        runCatching { r.release() }
    }

    @SuppressLint("MissingPermission")
    private fun ensureSystemAudio(want: Boolean) {
        val mp = mediaProjectionProvider()
        if (!want || mp == null || !hasMicPermission()) {
            releaseSystemAudio()
            return
        }
        if (sysRecord != null && sysProjectionRef === mp) return
        releaseSystemAudio()
        val mask = if (channels == 2) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO
        val min = AudioRecord.getMinBufferSize(sampleRate, mask, AudioFormat.ENCODING_PCM_16BIT)
            .coerceAtLeast(8192)
        runCatching {
            val cfg = AudioPlaybackCaptureConfiguration.Builder(mp)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            val rec = AudioRecord.Builder()
                .setAudioPlaybackCaptureConfig(cfg)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(mask)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(min * 2, 16384))
                .build()
            if (rec.state == AudioRecord.STATE_INITIALIZED) {
                rec.startRecording()
                sysRecord = rec
                sysProjectionRef = mp
            } else {
                rec.release()
            }
        }
    }

    private fun releaseSystemAudio() {
        val r = sysRecord ?: return
        sysRecord = null
        sysProjectionRef = null
        runCatching { r.stop() }
        runCatching { r.release() }
    }

    fun stop() {
        running = false
        runCatching { thread?.join(1200) }
        thread = null
        releaseMic()
        releaseSystemAudio()
        val c = codec
        codec = null
        if (c != null) {
            runCatching { c.stop() }
            runCatching { c.release() }
        }
    }
}
