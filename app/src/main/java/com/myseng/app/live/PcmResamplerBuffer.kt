package com.myseng.app.live

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Bộ đệm vòng PCM 16-bit có resample tuyến tính nhẹ để lấy âm thanh từ bất kỳ luồng RTSP/HLS/TS nào
 * rồi đưa vào bộ mã hóa AAC ở tần số cố định (44.1 / 48 kHz).
 */
class PcmResamplerBuffer(
    private val outSampleRate: Int,
    private val outChannels: Int,
    maxSeconds: Float = 2f
) {
    private val capacitySamples = (outSampleRate * outChannels * maxSeconds).toInt().coerceAtLeast(8192)
    private val ring = ShortArray(capacitySamples)
    private var readIdx = 0
    private var writeIdx = 0
    private var size = 0

    @Volatile
    private var inRate = outSampleRate
    @Volatile
    private var inCh = outChannels
    private var srcPos = 0.0

    @Synchronized
    fun configure(sampleRate: Int, channels: Int) {
        if (sampleRate <= 0 || channels <= 0) return
        if (inRate != sampleRate || inCh != channels) {
            inRate = sampleRate
            inCh = channels
            srcPos = 0.0
        }
    }

    @Synchronized
    fun clear() {
        readIdx = 0
        writeIdx = 0
        size = 0
        srcPos = 0.0
    }

    @Synchronized
    fun writePcm16(buffer: ByteBuffer) {
        val dup = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val totalShorts = dup.remaining() / 2
        val framesIn = totalShorts / inCh
        if (framesIn <= 0) return

        val inSamples = ShortArray(totalShorts)
        dup.asShortBuffer().get(inSamples)

        if (inRate == outSampleRate && inCh == outChannels) {
            pushBulk(inSamples, inSamples.size)
            return
        }

        val step = inRate.toDouble() / outSampleRate.toDouble()
        var pos = srcPos
        val maxIdx = framesIn - 1
        while (pos < framesIn) {
            val i0 = pos.toInt().coerceIn(0, maxIdx)
            val i1 = (i0 + 1).coerceAtMost(maxIdx)
            val frac = (pos - i0).toFloat()

            if (outChannels == 1) {
                val s0 = frameMono(inSamples, i0, inCh)
                val s1 = frameMono(inSamples, i1, inCh)
                pushSample((s0 + (s1 - s0) * frac).toInt().coerceIn(-32768, 32767).toShort())
            } else {
                val l0 = inSamples[i0 * inCh].toFloat()
                val l1 = inSamples[i1 * inCh].toFloat()
                val r0 = if (inCh >= 2) inSamples[i0 * inCh + 1].toFloat() else l0
                val r1 = if (inCh >= 2) inSamples[i1 * inCh + 1].toFloat() else l1
                pushSample((l0 + (l1 - l0) * frac).toInt().coerceIn(-32768, 32767).toShort())
                pushSample((r0 + (r1 - r0) * frac).toInt().coerceIn(-32768, 32767).toShort())
            }
            pos += step
        }
        srcPos = pos - framesIn
        if (srcPos < 0.0 || srcPos >= 1.0) srcPos = 0.0
    }

    private fun frameMono(samples: ShortArray, frame: Int, ch: Int): Float {
        var sum = 0f
        val base = frame * ch
        for (c in 0 until ch) sum += samples[base + c].toFloat()
        return sum / ch
    }

    private fun pushBulk(src: ShortArray, count: Int) {
        for (i in 0 until count) pushSample(src[i])
    }

    private fun pushSample(s: Short) {
        ring[writeIdx] = s
        writeIdx = (writeIdx + 1) % capacitySamples
        if (size < capacitySamples) {
            size++
        } else {
            // Tràn bộ đệm -> bỏ mẫu cũ để tránh trễ âm thanh
            readIdx = (readIdx + 1) % capacitySamples
        }
    }

    /** Đọc tối đa dst.size mẫu; trả về số mẫu thực tế đã đọc. */
    @Synchronized
    fun readInto(dst: ShortArray, count: Int): Int {
        val take = minOf(count, size)
        for (i in 0 until take) {
            dst[i] = ring[readIdx]
            readIdx = (readIdx + 1) % capacitySamples
        }
        size -= take
        return take
    }

    @Synchronized
    fun available(): Int = size
}
