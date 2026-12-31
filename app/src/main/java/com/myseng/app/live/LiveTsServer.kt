package com.myseng.app.live

import android.media.MediaCodec
import android.media.MediaFormat
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.Arrays
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue

/**
 * Máy chủ phát luồng MPEG-TS cục bộ (http://IP:PORT/live.ts) hỗ trợ H.264/H.265 + AAC ADTS.
 * Cho phép VLC / FFmpeg / OBS kéo luồng trực tiếp qua Wi-Fi hoặc adb forward.
 */
class LiveTsServer(
    private val port: Int,
    private val hevc: Boolean,
    hasAudio: Boolean,
    private val queueMax: Int = 240
) {
    private val clients = CopyOnWriteArrayList<Client>()
    private val mux = MpegTsMux(hevc, hasAudio)
    private var serverSocket: ServerSocket? = null
    @Volatile
    private var closed = false
    private var csd = ByteArray(0)
    private var sampleRate = 48000
    private var channels = 2
    private var audioReady = false

    val clientCount: Int get() = clients.size

    fun start() {
        val ss = ServerSocket()
        ss.reuseAddress = true
        ss.bind(InetSocketAddress(port))
        serverSocket = ss
        Thread({
            while (!closed && !ss.isClosed) {
                try {
                    Client(ss.accept()).start()
                } catch (_: IOException) {
                    break
                }
            }
        }, "live-ts-accept").start()
    }

    fun close() {
        closed = true
        runCatching { serverSocket?.close() }
        clients.forEach { it.close() }
        clients.clear()
    }

    @Synchronized
    fun setVideoFormat(format: MediaFormat) {
        val out = ByteArrayOutputStream()
        for (k in arrayOf("csd-0", "csd-1", "csd-2")) {
            val buf = format.getByteBuffer(k) ?: continue
            val d = ByteArray(buf.remaining())
            buf.duplicate().get(d)
            out.write(d)
        }
        csd = out.toByteArray()
    }

    @Synchronized
    fun setAudioFormat(format: MediaFormat) {
        sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        audioReady = true
        mux.hasAudio = true
    }

    @Synchronized
    fun pushVideo(buf: ByteBuffer, info: MediaCodec.BufferInfo) {
        if (closed || clients.isEmpty() || info.size <= 0) return
        if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) return
        val key = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
        val pre = if (key) csd.size else 0
        val es = ByteArray(pre + info.size)
        if (pre > 0) System.arraycopy(csd, 0, es, 0, pre)
        val dup = buf.duplicate()
        dup.position(info.offset)
        dup.limit(info.offset + info.size)
        dup.get(es, pre, info.size)
        val chunk = mux.video(es, info.presentationTimeUs, key)
        for (c in clients) c.offer(chunk, key)
    }

    @Synchronized
    fun pushAudio(buf: ByteBuffer, info: MediaCodec.BufferInfo) {
        if (closed || !audioReady || clients.isEmpty() || info.size <= 0) return
        if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) return
        val data = ByteArray(info.size)
        val dup = buf.duplicate()
        dup.position(info.offset)
        dup.limit(info.offset + info.size)
        dup.get(data)
        val chunk = mux.audio(data, sampleRate, channels, info.presentationTimeUs)
        for (c in clients) c.offer(chunk, false)
    }

    private inner class Client(private val s: Socket) : Thread("live-ts-client") {
        private val q = LinkedBlockingQueue<ByteArray>(queueMax.coerceAtLeast(25))
        @Volatile
        private var started = false

        fun offer(chunk: ByteArray, key: Boolean) {
            if (!started) {
                if (!key) return
                started = true
            }
            if (!q.offer(chunk)) {
                q.clear()
                started = false
            }
        }

        fun close() {
            interrupt()
            runCatching { s.close() }
        }

        override fun run() {
            try {
                s.tcpNoDelay = true
                s.soTimeout = 1500
                var isHttp = false
                try {
                    val buf = ByteArray(2048)
                    val n = s.getInputStream().read(buf)
                    if (n < 0) return
                    isHttp = n > 0 && String(buf, 0, n, Charsets.ISO_8859_1).startsWith("GET")
                } catch (_: SocketTimeoutException) {
                }
                s.soTimeout = 0
                val out = s.getOutputStream()
                if (isHttp) {
                    out.write(
                        ("HTTP/1.1 200 OK\r\n" +
                            "Content-Type: video/mp2t\r\n" +
                            "Cache-Control: no-cache, no-store, must-revalidate\r\n" +
                            "Pragma: no-cache\r\n" +
                            "X-Accel-Buffering: no\r\n" +
                            "Connection: close\r\n\r\n")
                            .toByteArray(Charsets.ISO_8859_1)
                    )
                }
                if (closed) return
                clients.add(this)
                while (!isInterrupted && !closed) {
                    out.write(q.take())
                }
            } catch (_: Exception) {
            } finally {
                clients.remove(this)
                close()
            }
        }
    }

    private class MpegTsMux(private val hevc: Boolean, @Volatile var hasAudio: Boolean) {
        private val cc = IntArray(0x2000)
        private var t0 = Long.MIN_VALUE

        private fun ts(us: Long): Long {
            if (t0 == Long.MIN_VALUE) t0 = us
            return (maxOf(0L, (us - t0) * 9L / 100L + 90000L)) and 0x1FFFFFFFFL
        }

        fun video(es: ByteArray, us: Long, key: Boolean): ByteArray {
            val pts = ts(us)
            val o = ByteArrayOutputStream(es.size + es.size / 40 + 600)
            if (key) {
                section(o, 0, pat())
                section(o, PMT, pmt())
            }
            packets(o, VID, pes(0xE0, es, pts, true), true, maxOf(0L, pts - 4500L))
            return o.toByteArray()
        }

        fun audio(aac: ByteArray, rate: Int, ch: Int, us: Long): ByteArray {
            var fi = 3
            for (i in RATES.indices) if (RATES[i] == rate) fi = i
            val len = aac.size + 7
            val a = ByteArray(len)
            a[0] = 0xFF.toByte()
            a[1] = 0xF1.toByte()
            a[2] = ((1 shl 6) or (fi shl 2) or ((ch shr 2) and 1)).toByte()
            a[3] = (((ch and 3) shl 6) or ((len shr 11) and 3)).toByte()
            a[4] = (len shr 3).toByte()
            a[5] = (((len and 7) shl 5) or 0x1F).toByte()
            a[6] = 0xFC.toByte()
            System.arraycopy(aac, 0, a, 7, aac.size)
            val o = ByteArrayOutputStream(len + 400)
            packets(o, AUD, pes(0xC0, a, ts(us), false), false, 0L)
            return o.toByteArray()
        }

        private fun pes(sid: Int, d: ByteArray, pts: Long, unbounded: Boolean): ByteArray {
            val p = ByteArray(14 + d.size)
            p[2] = 1
            p[3] = sid.toByte()
            val len = if (unbounded || 8 + d.size > 65535) 0 else 8 + d.size
            p[4] = (len shr 8).toByte()
            p[5] = len.toByte()
            p[6] = 0x80.toByte()
            p[7] = 0x80.toByte()
            p[8] = 5
            p[9] = (0x21 or (((pts shr 30) and 7L).toInt() shl 1)).toByte()
            p[10] = (pts shr 22).toByte()
            p[11] = ((((pts shr 15) and 0x7FL).toInt() shl 1) or 1).toByte()
            p[12] = (pts shr 7).toByte()
            p[13] = (((pts and 0x7FL).toInt() shl 1) or 1).toByte()
            System.arraycopy(d, 0, p, 14, d.size)
            return p
        }

        private fun packets(o: ByteArrayOutputStream, pid: Int, pes: ByteArray, pcr: Boolean, pcrBase: Long) {
            var off = 0
            var first = true
            while (off < pes.size) {
                val af = first && pcr
                val room = 184 - if (af) 8 else 0
                val n = minOf(room, pes.size - off)
                val pad = room - n
                val p = ByteArray(188)
                p[0] = 0x47
                p[1] = ((if (first) 0x40 else 0) or (pid shr 8)).toByte()
                p[2] = pid.toByte()
                p[3] = ((if (af || pad > 0) 0x30 else 0x10) or (cc[pid]++ and 15)).toByte()
                var pos = 4
                if (af) {
                    p[pos++] = (7 + pad).toByte()
                    p[pos++] = 0x10
                    p[pos++] = (pcrBase shr 25).toByte()
                    p[pos++] = (pcrBase shr 17).toByte()
                    p[pos++] = (pcrBase shr 9).toByte()
                    p[pos++] = (pcrBase shr 1).toByte()
                    p[pos++] = (((pcrBase and 1L) shl 7) or 0x7EL).toByte()
                    p[pos++] = 0
                    repeat(pad) { p[pos++] = 0xFF.toByte() }
                } else if (pad > 0) {
                    p[pos++] = (pad - 1).toByte()
                    if (pad > 1) {
                        p[pos++] = 0
                        repeat(pad - 2) { p[pos++] = 0xFF.toByte() }
                    }
                }
                System.arraycopy(pes, off, p, pos, n)
                o.write(p, 0, 188)
                off += n
                first = false
            }
        }

        private fun section(o: ByteArrayOutputStream, pid: Int, sec: ByteArray) {
            val p = ByteArray(188)
            Arrays.fill(p, 0xFF.toByte())
            p[0] = 0x47
            p[1] = (0x40 or (pid shr 8)).toByte()
            p[2] = pid.toByte()
            p[3] = (0x10 or (cc[pid]++ and 15)).toByte()
            p[4] = 0
            System.arraycopy(sec, 0, p, 5, sec.size)
            o.write(p, 0, 188)
        }

        private fun pat(): ByteArray {
            val b = ByteArray(16)
            val h = byteArrayOf(
                0x00, 0xB0.toByte(), 0x0D, 0x00, 0x01, 0xC1.toByte(), 0, 0,
                0x00, 0x01, (0xE0 or (PMT shr 8)).toByte(), PMT.toByte()
            )
            System.arraycopy(h, 0, b, 0, 12)
            return crc(b)
        }

        private fun pmt(): ByteArray {
            val n = if (hasAudio) 2 else 1
            val len = 9 + 5 * n + 4
            val b = ByteArray(3 + len)
            val h = byteArrayOf(
                0x02, (0xB0 or (len shr 8)).toByte(), len.toByte(), 0x00, 0x01, 0xC1.toByte(), 0, 0,
                (0xE0 or (VID shr 8)).toByte(), VID.toByte(), 0xF0.toByte(), 0x00
            )
            System.arraycopy(h, 0, b, 0, 12)
            var pos = 12
            b[pos++] = (if (hevc) 0x24 else 0x1B).toByte()
            b[pos++] = (0xE0 or (VID shr 8)).toByte()
            b[pos++] = VID.toByte()
            b[pos++] = 0xF0.toByte()
            b[pos++] = 0
            if (hasAudio) {
                b[pos++] = 0x0F
                b[pos++] = (0xE0 or (AUD shr 8)).toByte()
                b[pos++] = AUD.toByte()
                b[pos++] = 0xF0.toByte()
                b[pos] = 0
            }
            return crc(b)
        }

        private fun crc(b: ByteArray): ByteArray {
            var c = -1
            for (i in 0 until b.size - 4) {
                c = c xor ((b[i].toInt() and 0xFF) shl 24)
                repeat(8) { c = if (c and Int.MIN_VALUE != 0) (c shl 1) xor 0x04C11DB7 else c shl 1 }
            }
            for (i in 0 until 4) b[b.size - 4 + i] = (c shr (24 - 8 * i)).toByte()
            return b
        }

        companion object {
            private const val PMT = 0x1000
            private const val VID = 0x100
            private const val AUD = 0x101
            private val RATES = intArrayOf(
                96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000
            )
        }
    }

    companion object {
        fun localIpv4Addresses(): List<String> = runCatching {
            val out = mutableListOf<String>()
            for (iface in Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!iface.isUp || iface.isLoopback) continue
                for (addr in Collections.list(iface.inetAddresses)) {
                    if (addr is Inet4Address) addr.hostAddress?.let(out::add)
                }
            }
            out
        }.getOrDefault(emptyList())
    }
}
