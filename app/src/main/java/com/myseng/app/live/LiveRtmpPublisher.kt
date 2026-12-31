package com.myseng.app.live

import android.media.MediaCodec
import android.media.MediaFormat
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Bộ phát RTMP tối giản, tự chủ (không phụ thuộc thư viện nặng).
 * - Hỗ trợ chuẩn RTMP H.264 (AVC) + AAC và Enhanced RTMP H.265 (HEVC / hvc1).
 * - Hàng đợi giới hạn tự bỏ khung thường khi mạng chập chờn để không nghẽn bộ mã hóa.
 * - Tự động kết nối lại nền nếu rớt mạng trong khi đang Live.
 */
class LiveRtmpPublisher(
    private val url: String,
    private val width: Int,
    private val height: Int,
    private val fps: Int,
    private val videoBitrateKbps: Int,
    private val audioBitrateKbps: Int,
    private val audioSampleRate: Int,
    private val audioChannels: Int,
    private val hevc: Boolean,
    private val autoReconnect: Boolean,
    private val onState: (connected: Boolean, label: String, error: String?) -> Unit
) {
    private class Packet(val isVideo: Boolean, val isKey: Boolean, val tsMs: Long, val payload: ByteArray)

    private val queue = LinkedBlockingQueue<Packet>(180)
    private val bytesSent = AtomicLong(0L)
    val droppedFrames = AtomicLong(0L)
    val reconnectCount = AtomicInteger(0)

    @Volatile
    private var running = false
    @Volatile
    var connected = false
        private set

    private var worker: Thread? = null
    private var socket: Socket? = null

    @Volatile
    private var videoSeqHeader: ByteArray? = null
    @Volatile
    private var audioSeqHeader: ByteArray? = null
    @Volatile
    private var seqDirty = false

    private var basePtsUs = Long.MIN_VALUE
    private var chunkSize = 128

    fun consumeBytesSent(): Long = bytesSent.getAndSet(0L)

    fun start() {
        if (running) return
        running = true
        worker = Thread(::runLoop, "live-rtmp").apply { start() }
    }

    fun stop() {
        running = false
        connected = false
        runCatching { socket?.close() }
        worker?.interrupt()
        runCatching { worker?.join(1500) }
        worker = null
        queue.clear()
    }

    fun setVideoFormat(format: MediaFormat) {
        val header = if (hevc) buildHevcSeqHeader(format) else buildAvcSeqHeader(format)
        if (header != null) {
            videoSeqHeader = header
            seqDirty = true
        }
    }

    fun setAudioFormat(format: MediaFormat) {
        val csd = format.getByteBuffer("csd-0")
        val asc = if (csd != null) {
            val d = ByteArray(csd.remaining())
            csd.duplicate().get(d)
            d
        } else {
            synthAacAsc(audioSampleRate, audioChannels)
        }
        val out = ByteArray(2 + asc.size)
        out[0] = 0xAF.toByte() // AAC, 44kHz flag, 16-bit, stereo (actual params in ASC)
        out[1] = 0x00 // AAC sequence header
        System.arraycopy(asc, 0, out, 2, asc.size)
        audioSeqHeader = out
        seqDirty = true
    }

    fun pushVideo(buf: ByteBuffer, info: MediaCodec.BufferInfo) {
        if (!running || info.size <= 0) return
        if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) return
        val key = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
        val raw = ByteArray(info.size)
        val dup = buf.duplicate()
        dup.position(info.offset)
        dup.limit(info.offset + info.size)
        dup.get(raw)

        val avcc = annexBToLengthPrefixed(raw)
        if (avcc.isEmpty()) return

        val payload = if (hevc) {
            // Enhanced RTMP PacketTypeCodedFramesX (3) with fourCC 'hvc1'
            val p = ByteArray(5 + avcc.size)
            val ft = if (key) 1 else 2
            p[0] = (0x80 or (ft shl 4) or 3).toByte()
            p[1] = 'h'.code.toByte(); p[2] = 'v'.code.toByte(); p[3] = 'c'.code.toByte(); p[4] = '1'.code.toByte()
            System.arraycopy(avcc, 0, p, 5, avcc.size)
            p
        } else {
            val p = ByteArray(5 + avcc.size)
            p[0] = (if (key) 0x17 else 0x27).toByte()
            p[1] = 0x01 // AVC NALU
            p[2] = 0; p[3] = 0; p[4] = 0 // CTS = 0
            System.arraycopy(avcc, 0, p, 5, avcc.size)
            p
        }
        enqueue(Packet(true, key, toTsMs(info.presentationTimeUs), payload))
    }

    fun pushAudio(buf: ByteBuffer, info: MediaCodec.BufferInfo) {
        if (!running || info.size <= 0) return
        if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) return
        val p = ByteArray(2 + info.size)
        p[0] = 0xAF.toByte()
        p[1] = 0x01 // raw AAC frame
        val dup = buf.duplicate()
        dup.position(info.offset)
        dup.limit(info.offset + info.size)
        dup.get(p, 2, info.size)
        enqueue(Packet(false, false, toTsMs(info.presentationTimeUs), p))
    }

    private fun toTsMs(ptsUs: Long): Long {
        if (basePtsUs == Long.MIN_VALUE) basePtsUs = ptsUs
        return ((ptsUs - basePtsUs) / 1000L).coerceAtLeast(0L)
    }

    private fun enqueue(pkt: Packet) {
        if (!queue.offer(pkt)) {
            // Bỏ khung video không phải keyframe để giảm nghẽn mà không vỡ luồng
            if (pkt.isVideo && !pkt.isKey) {
                droppedFrames.incrementAndGet()
                return
            }
            queue.poll()
            droppedFrames.incrementAndGet()
            queue.offer(pkt)
        }
    }

    private fun runLoop() {
        val parsed = parseRtmpUrl(url)
        if (parsed == null) {
            onState(false, "URL RTMP không hợp lệ", "Hãy dùng dạng rtmp://server/app/stream_key")
            return
        }
        var attempt = 0
        while (running) {
            try {
                attempt++
                if (attempt > 1) reconnectCount.incrementAndGet()
                onState(false, if (attempt == 1) "Đang kết nối RTMP…" else "Kết nối lại RTMP (#$attempt)…", null)
                val sock = Socket()
                socket = sock
                sock.tcpNoDelay = true
                sock.sendBufferSize = 256 * 1024
                sock.soTimeout = 10_000
                sock.connect(InetSocketAddress(parsed.host, parsed.port), 8000)

                val input = BufferedInputStream(sock.getInputStream(), 16 * 1024)
                val output = BufferedOutputStream(sock.getOutputStream(), 64 * 1024)
                chunkSize = 128
                inChunkSize = 128
                inLastHeader.clear()

                handshake(input, output)
                val tcUrl = "rtmp://${parsed.host}:${parsed.port}/${parsed.app}"
                sendSetChunkSize(output, 4096)
                chunkSize = 4096
                sendConnect(output, parsed.app, tcUrl)
                waitForResult(input, output)

                sendCreateStream(output)
                val streamId = waitForCreateStreamResult(input, output)

                sendPublish(output, streamId, parsed.streamKey)
                waitForPublishReady(input, output)

                sendMetaData(output, streamId)
                connected = true
                onState(true, "Đang phát RTMP", null)

                // Đảm bảo gửi sequence headers mới ngay sau khi kết nối
                var sentVidSeq = false
                var sentAudSeq = false
                var waitingKeyframe = true
                var prevVidTs = 0L
                var prevAudTs = 0L
                sock.soTimeout = 5000

                while (running) {
                    if (seqDirty) {
                        sentVidSeq = false
                        sentAudSeq = false
                        seqDirty = false
                    }
                    if (!sentVidSeq) {
                        videoSeqHeader?.let {
                            writeChunk(output, csid = 6, ts = 0L, msgType = 9, streamId = streamId, data = it)
                            output.flush()
                            sentVidSeq = true
                        }
                    }
                    if (!sentAudSeq) {
                        audioSeqHeader?.let {
                            writeChunk(output, csid = 4, ts = 0L, msgType = 8, streamId = streamId, data = it)
                            output.flush()
                            sentAudSeq = true
                        }
                    }

                    val pkt = queue.poll(100, TimeUnit.MILLISECONDS) ?: continue
                    if (pkt.isVideo) {
                        if (!sentVidSeq) continue
                        if (waitingKeyframe) {
                            if (!pkt.isKey) continue
                            waitingKeyframe = false
                        }
                        val ts = if (pkt.tsMs < prevVidTs) prevVidTs else pkt.tsMs
                        prevVidTs = ts
                        writeChunk(output, csid = 6, ts = ts, msgType = 9, streamId = streamId, data = pkt.payload)
                    } else {
                        if (!sentAudSeq) continue
                        val ts = if (pkt.tsMs < prevAudTs) prevAudTs else pkt.tsMs
                        prevAudTs = ts
                        writeChunk(output, csid = 4, ts = ts, msgType = 8, streamId = streamId, data = pkt.payload)
                    }
                    if (queue.size < 3) output.flush()
                }
            } catch (e: Exception) {
                connected = false
                if (!running) break
                val msg = e.message ?: "Mất kết nối RTMP"
                if (!autoReconnect) {
                    onState(false, "RTMP ngắt kết nối", msg)
                    break
                }
                onState(false, "RTMP đứt — tự kết nối lại…", msg)
                runCatching { socket?.close() }
                socket = null
                queue.clear()
                try {
                    Thread.sleep(2500L)
                } catch (_: InterruptedException) {
                    break
                }
            } finally {
                connected = false
                runCatching { socket?.close() }
                socket = null
            }
        }
    }

    private fun handshake(input: InputStream, output: OutputStream) {
        output.write(3) // C0
        val c1 = ByteArray(1536)
        val ts = (System.currentTimeMillis() / 1000L).toInt()
        c1[0] = (ts shr 24).toByte(); c1[1] = (ts shr 16).toByte()
        c1[2] = (ts shr 8).toByte(); c1[3] = ts.toByte()
        output.write(c1)
        output.flush()

        val s0 = input.read()
        if (s0 < 0) throw IOException("Server đóng kết nối khi handshake")
        val s1 = readFully(input, 1536)
        output.write(s1) // C2 = echo S1
        output.flush()
        readFully(input, 1536) // S2
    }

    private fun sendSetChunkSize(output: OutputStream, size: Int) {
        val b = byteArrayOf(
            (size shr 24).toByte(),
            (size shr 16).toByte(),
            (size shr 8).toByte(),
            size.toByte()
        )
        writeChunk(output, csid = 2, ts = 0L, msgType = 1, streamId = 0, data = b)
        output.flush()
    }

    private fun sendConnect(output: OutputStream, app: String, tcUrl: String) {
        val out = ByteArrayOutputStream()
        writeAmfString(out, "connect")
        writeAmfNumber(out, 1.0)
        out.write(0x03) // AMF0 object
        writeAmfProp(out, "app") { writeAmfString(it, app) }
        writeAmfProp(out, "type") { writeAmfString(it, "nonprivate") }
        writeAmfProp(out, "tcUrl") { writeAmfString(it, tcUrl) }
        writeAmfProp(out, "flashVer") { writeAmfString(it, "FMLE/3.0") }
        if (hevc) {
            // Enhanced RTMP fourCcList: ["hvc1"]
            writeAmfProp(out, "fourCcList") {
                it.write(0x0A) // strict array
                writeBe32(it, 1)
                writeAmfString(it, "hvc1")
            }
        }
        out.write(0x00); out.write(0x00); out.write(0x09) // object end
        writeChunk(output, csid = 3, ts = 0L, msgType = 20, streamId = 0, data = out.toByteArray())
        output.flush()
    }

    private fun sendCreateStream(output: OutputStream) {
        val out = ByteArrayOutputStream()
        writeAmfString(out, "createStream")
        writeAmfNumber(out, 2.0)
        out.write(0x05) // null
        writeChunk(output, csid = 3, ts = 0L, msgType = 20, streamId = 0, data = out.toByteArray())
        output.flush()
    }

    private fun sendPublish(output: OutputStream, streamId: Int, key: String) {
        val out = ByteArrayOutputStream()
        writeAmfString(out, "publish")
        writeAmfNumber(out, 0.0)
        out.write(0x05) // null
        writeAmfString(out, key)
        writeAmfString(out, "live")
        writeChunk(output, csid = 8, ts = 0L, msgType = 20, streamId = streamId, data = out.toByteArray())
        output.flush()
    }

    private fun sendMetaData(output: OutputStream, streamId: Int) {
        val out = ByteArrayOutputStream()
        writeAmfString(out, "@setDataFrame")
        writeAmfString(out, "onMetaData")
        out.write(0x08) // ECMA array
        writeBe32(out, 9)
        writeAmfProp(out, "width") { writeAmfNumber(it, width.toDouble()) }
        writeAmfProp(out, "height") { writeAmfNumber(it, height.toDouble()) }
        writeAmfProp(out, "framerate") { writeAmfNumber(it, fps.toDouble()) }
        writeAmfProp(out, "videodatarate") { writeAmfNumber(it, videoBitrateKbps.toDouble()) }
        writeAmfProp(out, "videocodecid") {
            if (hevc) writeAmfString(it, "hvc1") else writeAmfNumber(it, 7.0)
        }
        writeAmfProp(out, "audiodatarate") { writeAmfNumber(it, audioBitrateKbps.toDouble()) }
        writeAmfProp(out, "audiosamplerate") { writeAmfNumber(it, audioSampleRate.toDouble()) }
        writeAmfProp(out, "stereo") { it.write(0x01); it.write(if (audioChannels >= 2) 1 else 0) }
        writeAmfProp(out, "audiocodecid") { writeAmfNumber(it, 10.0) }
        out.write(0x00); out.write(0x00); out.write(0x09)
        writeChunk(output, csid = 4, ts = 0L, msgType = 18, streamId = streamId, data = out.toByteArray())
        output.flush()
    }

    private class RtmpMsg(val msgType: Int, val payload: ByteArray)
    private var inChunkSize = 128
    private val inLastHeader = HashMap<Int, IntArray>() // csid -> [len, type, streamId]

    private fun readMessage(input: InputStream, output: OutputStream): RtmpMsg {
        val assembling = HashMap<Int, ByteArrayOutputStream>()
        while (true) {
            val basic = input.read()
            if (basic < 0) throw IOException("Server đóng kết nối")
            val fmt = (basic shr 6) and 0x03
            var csid = basic and 0x3F
            if (csid == 0) {
                csid = input.read() + 64
            } else if (csid == 1) {
                val b1 = input.read()
                val b2 = input.read()
                csid = b2 * 256 + b1 + 64
            }
            val prev = inLastHeader[csid] ?: IntArray(3)
            var len = prev[0]
            var type = prev[1]
            var sid = prev[2]
            var extTs = false
            when (fmt) {
                0 -> {
                    val h = readFully(input, 11)
                    val ts = ((h[0].toInt() and 0xFF) shl 16) or ((h[1].toInt() and 0xFF) shl 8) or (h[2].toInt() and 0xFF)
                    extTs = ts == 0xFFFFFF
                    len = ((h[3].toInt() and 0xFF) shl 16) or ((h[4].toInt() and 0xFF) shl 8) or (h[5].toInt() and 0xFF)
                    type = h[6].toInt() and 0xFF
                    sid = (h[7].toInt() and 0xFF) or ((h[8].toInt() and 0xFF) shl 8) or
                        ((h[9].toInt() and 0xFF) shl 16) or ((h[10].toInt() and 0xFF) shl 24)
                }
                1 -> {
                    val h = readFully(input, 7)
                    val ts = ((h[0].toInt() and 0xFF) shl 16) or ((h[1].toInt() and 0xFF) shl 8) or (h[2].toInt() and 0xFF)
                    extTs = ts == 0xFFFFFF
                    len = ((h[3].toInt() and 0xFF) shl 16) or ((h[4].toInt() and 0xFF) shl 8) or (h[5].toInt() and 0xFF)
                    type = h[6].toInt() and 0xFF
                }
                2 -> {
                    val h = readFully(input, 3)
                    val ts = ((h[0].toInt() and 0xFF) shl 16) or ((h[1].toInt() and 0xFF) shl 8) or (h[2].toInt() and 0xFF)
                    extTs = ts == 0xFFFFFF
                }
            }
            if (extTs) readFully(input, 4)
            inLastHeader[csid] = intArrayOf(len, type, sid)
            val baos = assembling.getOrPut(csid) { ByteArrayOutputStream(len) }
            val remain = len - baos.size()
            val take = minOf(remain, inChunkSize)
            if (take > 0) baos.write(readFully(input, take))
            if (baos.size() >= len) {
                assembling.remove(csid)
                val data = baos.toByteArray()
                if (type == 1 && data.size >= 4) {
                    inChunkSize = ((data[0].toInt() and 0xFF) shl 24) or ((data[1].toInt() and 0xFF) shl 16) or
                        ((data[2].toInt() and 0xFF) shl 8) or (data[3].toInt() and 0xFF)
                    continue
                }
                if (type == 4 && data.size >= 6) {
                    // User Control PingRequest -> respond PingResponse
                    val evt = ((data[0].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF)
                    if (evt == 6) {
                        val resp = data.copyOf()
                        resp[1] = 7
                        writeChunk(output, csid = 2, ts = 0L, msgType = 4, streamId = 0, data = resp)
                        output.flush()
                    }
                    continue
                }
                if (type == 5 || type == 6 || type == 3) continue
                return RtmpMsg(type, data)
            }
        }
    }

    private fun waitForResult(input: InputStream, output: OutputStream) {
        repeat(20) {
            val m = readMessage(input, output)
            if (m.msgType == 20) {
                val txt = String(m.payload, Charsets.ISO_8859_1)
                if (txt.contains("_result")) return
                if (txt.contains("_error")) throw IOException("RTMP connect bị từ chối")
            }
        }
    }

    private fun waitForCreateStreamResult(input: InputStream, output: OutputStream): Int {
        repeat(20) {
            val m = readMessage(input, output)
            if (m.msgType == 20) {
                val txt = String(m.payload, Charsets.ISO_8859_1)
                if (txt.contains("_result")) {
                    // Extract last 8-byte IEEE double if present
                    val p = m.payload
                    for (i in p.size - 9 downTo 0) {
                        if (p[i].toInt() == 0x00) {
                            val v = ByteBuffer.wrap(p, i + 1, 8).double
                            if (v in 1.0..1000.0) return v.toInt()
                        }
                    }
                    return 1
                }
                if (txt.contains("_error")) throw IOException("createStream thất bại")
            }
        }
        return 1
    }

    private fun waitForPublishReady(input: InputStream, output: OutputStream) {
        repeat(20) {
            val m = readMessage(input, output)
            if (m.msgType == 20) {
                val txt = String(m.payload, Charsets.ISO_8859_1)
                if (txt.contains("NetStream.Publish.Start")) return
                if (txt.contains("BadName") || txt.contains("Failed") || txt.contains("_error")) {
                    throw IOException("Server từ chối stream key")
                }
            }
        }
    }

    private fun writeChunk(output: OutputStream, csid: Int, ts: Long, msgType: Int, streamId: Int, data: ByteArray) {
        val extTs = ts >= 0xFFFFFFL
        val tsField = if (extTs) 0xFFFFFFL else ts
        // Header fmt 0
        output.write(csid and 0x3F)
        output.write(((tsField shr 16) and 0xFFL).toInt())
        output.write(((tsField shr 8) and 0xFFL).toInt())
        output.write((tsField and 0xFFL).toInt())
        output.write((data.size shr 16) and 0xFF)
        output.write((data.size shr 8) and 0xFF)
        output.write(data.size and 0xFF)
        output.write(msgType and 0xFF)
        // Little-endian stream id
        output.write(streamId and 0xFF)
        output.write((streamId shr 8) and 0xFF)
        output.write((streamId shr 16) and 0xFF)
        output.write((streamId shr 24) and 0xFF)
        if (extTs) writeBe32Stream(output, ts.toInt())

        var offset = 0
        while (offset < data.size) {
            if (offset > 0) {
                output.write(0xC0 or (csid and 0x3F)) // fmt 3 continuation
                if (extTs) writeBe32Stream(output, ts.toInt())
            }
            val n = minOf(chunkSize, data.size - offset)
            output.write(data, offset, n)
            offset += n
        }
        bytesSent.addAndGet(data.size.toLong())
    }

    private fun buildAvcSeqHeader(format: MediaFormat): ByteArray? {
        val csd0 = format.getByteBuffer("csd-0") ?: return null
        val csd1 = format.getByteBuffer("csd-1")
        val all = ByteArrayOutputStream()
        val d0 = ByteArray(csd0.remaining()); csd0.duplicate().get(d0); all.write(d0)
        if (csd1 != null) {
            val d1 = ByteArray(csd1.remaining()); csd1.duplicate().get(d1); all.write(d1)
        }
        val nals = splitAnnexB(all.toByteArray())
        val sps = nals.firstOrNull { (it[0].toInt() and 0x1F) == 7 } ?: return null
        val pps = nals.firstOrNull { (it[0].toInt() and 0x1F) == 8 } ?: return null
        val out = ByteArrayOutputStream()
        out.write(0x17); out.write(0x00); out.write(0); out.write(0); out.write(0)
        out.write(0x01) // configurationVersion
        out.write(sps[1].toInt() and 0xFF)
        out.write(sps[2].toInt() and 0xFF)
        out.write(sps[3].toInt() and 0xFF)
        out.write(0xFF) // lengthSizeMinusOne = 3 (4-byte lengths)
        out.write(0xE1) // 1 SPS
        out.write((sps.size shr 8) and 0xFF); out.write(sps.size and 0xFF)
        out.write(sps)
        out.write(0x01) // 1 PPS
        out.write((pps.size shr 8) and 0xFF); out.write(pps.size and 0xFF)
        out.write(pps)
        return out.toByteArray()
    }

    private fun buildHevcSeqHeader(format: MediaFormat): ByteArray? {
        val csd0 = format.getByteBuffer("csd-0") ?: return null
        val d0 = ByteArray(csd0.remaining()); csd0.duplicate().get(d0)
        val nals = splitAnnexB(d0)
        val vps = nals.firstOrNull { ((it[0].toInt() and 0x7E) shr 1) == 32 } ?: return null
        val sps = nals.firstOrNull { ((it[0].toInt() and 0x7E) shr 1) == 33 } ?: return null
        val pps = nals.firstOrNull { ((it[0].toInt() and 0x7E) shr 1) == 34 } ?: return null
        val out = ByteArrayOutputStream()
        // Enhanced RTMP PacketTypeSequenceStart (0) + keyframe + 'hvc1'
        out.write(0x90)
        out.write('h'.code); out.write('v'.code); out.write('c'.code); out.write('1'.code)
        // Minimal HVCC decoder configuration record
        out.write(0x01) // configurationVersion
        out.write(0x01) // general_profile_space=0, tier=0, profile_idc=1
        repeat(4) { out.write(0) } // profile compatibility flags
        repeat(6) { out.write(0) } // constraint indicator flags
        out.write(120) // level_idc
        out.write(0xF0); out.write(0x00) // min_spatial_segmentation
        out.write(0xFC) // parallelismType
        out.write(0xFD) // chromaFormat
        out.write(0xF8) // bitDepthLumaMinus8
        out.write(0xF8) // bitDepthChromaMinus8
        out.write(0x00); out.write(0x00) // avgFrameRate
        out.write(0x0F) // constantFrameRate=0, numTemporalLayers=0, temporalIdNested=1, lengthSizeMinusOne=3
        out.write(0x03) // numOfArrays = 3 (VPS, SPS, PPS)
        for ((type, nal) in listOf(32 to vps, 33 to sps, 34 to pps)) {
            out.write(0x80 or type)
            out.write(0x00); out.write(0x01)
            out.write((nal.size shr 8) and 0xFF); out.write(nal.size and 0xFF)
            out.write(nal)
        }
        return out.toByteArray()
    }

    private fun annexBToLengthPrefixed(data: ByteArray): ByteArray {
        val nals = splitAnnexB(data)
        if (nals.isEmpty()) return ByteArray(0)
        val out = ByteArrayOutputStream(data.size + nals.size * 4)
        for (nal in nals) {
            if (!hevc) {
                val t = nal[0].toInt() and 0x1F
                if (t == 7 || t == 8 || t == 9) continue // SPS/PPS sent in sequence header
            } else {
                val t = (nal[0].toInt() and 0x7E) shr 1
                if (t == 32 || t == 33 || t == 34 || t == 35) continue
            }
            writeBe32(out, nal.size)
            out.write(nal)
        }
        return out.toByteArray()
    }

    private fun splitAnnexB(data: ByteArray): List<ByteArray> {
        val out = mutableListOf<ByteArray>()
        var i = 0
        var nalStart = -1
        while (i < data.size - 3) {
            val scLen = when {
                data[i].toInt() == 0 && data[i + 1].toInt() == 0 && data[i + 2].toInt() == 1 -> 3
                i < data.size - 4 && data[i].toInt() == 0 && data[i + 1].toInt() == 0 &&
                    data[i + 2].toInt() == 0 && data[i + 3].toInt() == 1 -> 4
                else -> 0
            }
            if (scLen > 0) {
                if (nalStart >= 0 && i > nalStart) out += data.copyOfRange(nalStart, i)
                i += scLen
                nalStart = i
            } else {
                i++
            }
        }
        if (nalStart in 0 until data.size) out += data.copyOfRange(nalStart, data.size)
        if (out.isEmpty() && data.isNotEmpty()) out += data
        return out
    }

    private fun synthAacAsc(rate: Int, ch: Int): ByteArray {
        val rates = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000)
        val fi = rates.indexOf(rate).let { if (it < 0) 3 else it }
        val b0 = (2 shl 3) or (fi shr 1) // AAC-LC objectType=2
        val b1 = ((fi and 1) shl 7) or ((ch and 0x0F) shl 3)
        return byteArrayOf(b0.toByte(), b1.toByte())
    }

    private fun readFully(input: InputStream, count: Int): ByteArray {
        val b = ByteArray(count)
        var off = 0
        while (off < count) {
            val n = input.read(b, off, count - off)
            if (n < 0) throw IOException("EOF khi đọc RTMP")
            off += n
        }
        return b
    }

    private fun writeAmfString(out: ByteArrayOutputStream, s: String) {
        val bytes = s.toByteArray(Charsets.UTF_8)
        out.write(0x02)
        out.write((bytes.size shr 8) and 0xFF)
        out.write(bytes.size and 0xFF)
        out.write(bytes)
    }

    private fun writeAmfNumber(out: ByteArrayOutputStream, v: Double) {
        out.write(0x00)
        val bits = java.lang.Double.doubleToRawLongBits(v)
        for (i in 7 downTo 0) out.write(((bits shr (i * 8)) and 0xFFL).toInt())
    }

    private fun writeAmfProp(out: ByteArrayOutputStream, name: String, value: (ByteArrayOutputStream) -> Unit) {
        val nb = name.toByteArray(Charsets.UTF_8)
        out.write((nb.size shr 8) and 0xFF)
        out.write(nb.size and 0xFF)
        out.write(nb)
        value(out)
    }

    private fun writeBe32(out: ByteArrayOutputStream, v: Int) {
        out.write((v shr 24) and 0xFF)
        out.write((v shr 16) and 0xFF)
        out.write((v shr 8) and 0xFF)
        out.write(v and 0xFF)
    }

    private fun writeBe32Stream(out: OutputStream, v: Int) {
        out.write((v shr 24) and 0xFF)
        out.write((v shr 16) and 0xFF)
        out.write((v shr 8) and 0xFF)
        out.write(v and 0xFF)
    }

    private data class ParsedRtmp(val host: String, val port: Int, val app: String, val streamKey: String)

    private fun parseRtmpUrl(raw: String): ParsedRtmp? = runCatching {
        val uri = URI(raw.trim())
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "rtmp") return null
        val host = uri.host ?: return null
        val port = if (uri.port > 0) uri.port else 1935
        val path = (uri.rawPath ?: "").trimStart('/')
        val query = uri.rawQuery?.let { "?$it" } ?: ""
        val slash = path.indexOf('/')
        if (slash <= 0 || slash >= path.length - 1) return null
        val app = path.substring(0, slash)
        val key = path.substring(slash + 1) + query
        ParsedRtmp(host, port, app, key)
    }.getOrNull()
}
