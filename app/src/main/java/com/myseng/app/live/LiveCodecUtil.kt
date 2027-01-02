package com.myseng.app.live

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import kotlin.math.abs
import kotlin.math.roundToInt

data class CodecOption(
    val name: String,
    val mime: String,
    val hw: Boolean,
    val label: String,
    val info: MediaCodecInfo
) {
    val isHevc: Boolean get() = mime == MediaFormat.MIMETYPE_VIDEO_HEVC
}

data class VideoEncodingPlan(
    val encoder: CodecOption,
    val width: Int,
    val height: Int,
    val fps: Int
)

object LiveCodecUtil {
    fun listVideoEncoders(): List<CodecOption> {
        val out = mutableListOf<CodecOption>()
        for (info in MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos) {
            if (!info.isEncoder) continue
            for (mime in info.supportedTypes) {
                if (mime != MediaFormat.MIMETYPE_VIDEO_AVC && mime != MediaFormat.MIMETYPE_VIDEO_HEVC) continue
                runCatching {
                    val caps = info.getCapabilitiesForType(mime)
                    val hasSurface = caps.colorFormats.any {
                        it == MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                    }
                    if (!hasSurface || caps.videoCapabilities == null) return@runCatching
                    val hw = info.isHardwareAccelerated && !info.isSoftwareOnly
                    val tag = if (hw) "[HW]" else "[SW]"
                    val shortMime = if (mime == MediaFormat.MIMETYPE_VIDEO_AVC) "H.264" else "H.265"
                    out += CodecOption(info.name, mime, hw, "$tag $shortMime · ${info.name}", info)
                }
            }
        }
        return out.sortedWith(
            compareBy<CodecOption> { !it.hw }
                .thenBy { if (it.mime == MediaFormat.MIMETYPE_VIDEO_AVC) 0 else 1 }
                .thenBy { it.name }
        )
    }

    fun listAudioEncoders(): List<CodecOption> {
        val out = mutableListOf<CodecOption>()
        for (info in MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos) {
            if (!info.isEncoder) continue
            for (mime in info.supportedTypes) {
                if (mime != MediaFormat.MIMETYPE_AUDIO_AAC) continue
                val hw = (info.isHardwareAccelerated && !info.isSoftwareOnly) || info.name.contains(".hw.")
                val tag = if (hw) "[HW]" else "[SW]"
                out += CodecOption(info.name, mime, hw, "$tag AAC-LC · ${info.name}", info)
            }
        }
        return out.sortedWith(compareBy<CodecOption> { !it.hw }.thenBy { it.name })
    }

    fun pickVideoEncoder(preferredName: String): CodecOption? {
        val all = listVideoEncoders()
        if (all.isEmpty()) return null
        if (preferredName.isNotEmpty()) {
            all.firstOrNull { it.name == preferredName }?.let { return it }
        }
        return all.firstOrNull { it.hw && it.mime == MediaFormat.MIMETYPE_VIDEO_AVC }
            ?: all.firstOrNull { it.mime == MediaFormat.MIMETYPE_VIDEO_AVC }
            ?: all.first()
    }

    fun orderedAudioEncoders(preferredName: String): List<CodecOption> {
        val all = listAudioEncoders().toMutableList()
        if (preferredName.isNotEmpty()) {
            val found = all.firstOrNull { it.name == preferredName }
            if (found != null) {
                all.remove(found)
                all.add(0, found)
            }
        }
        return all
    }


    /**
     * Chọn bộ mã hóa + kích thước + FPS thực tế.
     * Ưu tiên giữ đúng độ phân giải người dùng chọn (ví dụ 1920x1080):
     * - Thử mọi encoder (ưu tiên codec đã chọn nếu có) trước khi đổi kích thước.
     * - Nếu độ phân giải hỗ trợ nhưng FPS quá cao, giữ nguyên độ phân giải và hạ FPS.
     * - Chỉ khi thiết bị thật sự không mã hóa nổi độ phân giải đó mới hạ về kích thước chuẩn (1280x720, 960x540…),
     *   không tự ý nhân 0.9 ra các kích thước lạ như 1728x972.
     */
    fun chooseVideoEncoding(preferredName: String, reqW: Int, reqH: Int, reqFps: Int): VideoEncodingPlan? {
        val all = listVideoEncoders()
        if (all.isEmpty()) return null
        val reqF = reqFps.coerceIn(10, 60)
        val fpsCandidates = listOf(reqF, 30, 25, 24, 20, 15, 10)
            .filter { it <= reqF }
            .distinct()
            .sortedDescending()
        val lowerFps = fpsCandidates.filter { it < reqF }

        val preferred = if (preferredName.isNotEmpty()) all.firstOrNull { it.name == preferredName } else null
        val ordered = if (preferred != null) {
            listOf(preferred) + all.filter { it.name != preferred.name || it.mime != preferred.mime }
        } else all

        val capsCache = HashMap<String, android.media.MediaCodecInfo.VideoCapabilities?>()
        fun vcOf(opt: CodecOption): android.media.MediaCodecInfo.VideoCapabilities? =
            capsCache.getOrPut(opt.name + "|" + opt.mime) {
                runCatching { opt.info.getCapabilitiesForType(opt.mime).videoCapabilities }.getOrNull()
            }

        fun variants(opt: CodecOption, baseW: Int, baseH: Int): List<Pair<Int, Int>> {
            val vc = vcOf(opt) ?: return listOf(baseW to baseH)
            val wA = vc.widthAlignment.coerceAtLeast(2)
            val hA = vc.heightAlignment.coerceAtLeast(2)
            fun up(v: Int, a: Int) = ((v + a - 1) / a) * a
            fun down(v: Int, a: Int) = ((v / a).coerceAtLeast(1)) * a
            val list = mutableListOf<Pair<Int, Int>>()
            list.add(baseW to baseH)
            val upPair = up(baseW, wA) to up(baseH, hA)
            if (upPair !in list) list.add(upPair)
            val downPair = down(baseW, wA) to down(baseH, hA)
            if (downPair !in list) list.add(downPair)
            return list
        }

        fun exactDims(opt: CodecOption): List<Pair<Int, Int>> = variants(opt, reqW, reqH)

        fun fallbackDims(opt: CodecOption): List<Pair<Int, Int>> {
            val aspect = reqW.toFloat() / reqH.coerceAtLeast(1)
            val base = mutableListOf<Pair<Int, Int>>()
            if (abs(aspect - 16f / 9f) < 0.04f) {
                base += listOf(1600 to 900, 1280 to 720, 960 to 540, 854 to 480, 640 to 360)
            } else if (abs(aspect - 9f / 16f) < 0.04f) {
                base += listOf(900 to 1600, 720 to 1280, 540 to 960, 480 to 854, 360 to 640)
            }
            val reqArea = reqW.toLong() * reqH
            for (s in listOf(0.75f, 0.5f, 0.375f, 0.25f)) {
                val sw = (reqW * s).roundToInt()
                val sh = (reqH * s).roundToInt()
                if (sw >= 160 && sh >= 160) base.add(sw to sh)
            }
            val out = mutableListOf<Pair<Int, Int>>()
            for ((bw, bh) in base) {
                if (bw.toLong() * bh >= reqArea) continue
                if (bw == reqW && bh == reqH) continue
                for (v in variants(opt, bw, bh)) {
                    if (v.first >= 16 && v.second >= 16 && v !in out) out.add(v)
                }
            }
            return out
        }

        fun findFor(opt: CodecOption, dims: List<Pair<Int, Int>>, fps: Int): VideoEncodingPlan? {
            val vc = vcOf(opt) ?: return null
            for ((w, h) in dims) {
                val ok = runCatching {
                    vc.isSizeSupported(w, h) && vc.areSizeAndRateSupported(w, h, fps.toDouble())
                }.getOrDefault(false)
                if (ok) return VideoEncodingPlan(opt, w, h, fps)
            }
            return null
        }

        // Codec người dùng chọn: ưu tiên giữ đúng codec + đúng độ phân giải, chấp nhận hạ FPS nếu cần.
        if (preferred != null) {
            findFor(preferred, exactDims(preferred), reqF)?.let { return it }
            for (f in lowerFps) findFor(preferred, exactDims(preferred), f)?.let { return it }
        }

        // Tự động / fallback: tìm encoder hỗ trợ đúng độ phân giải ở FPS yêu cầu trước.
        for (opt in ordered) findFor(opt, exactDims(opt), reqF)?.let { return it }
        // Giữ độ phân giải, hạ FPS nếu thiết bị không kịp FPS yêu cầu.
        for (f in lowerFps) {
            for (opt in ordered) findFor(opt, exactDims(opt), f)?.let { return it }
        }
        // Thiết bị không hỗ trợ độ phân giải yêu cầu -> hạ về kích thước chuẩn gần nhất.
        for (opt in ordered) findFor(opt, fallbackDims(opt), reqF)?.let { return it }
        for (f in lowerFps) {
            for (opt in ordered) findFor(opt, fallbackDims(opt), f)?.let { return it }
        }

        // Cùng đường: dùng alignSize cũ để không bao giờ thất bại nếu encoder có báo capabilities lạ.
        val last = ordered.first()
        val (fw, fh) = alignSize(last, reqW, reqH, reqF)
        return VideoEncodingPlan(last, fw, fh, reqF)
    }

    fun alignSize(option: CodecOption, reqW: Int, reqH: Int, fps: Int): Pair<Int, Int> {
        val vc = option.info.getCapabilitiesForType(option.mime).videoCapabilities ?: return reqW to reqH
        val wAlign = vc.widthAlignment.coerceAtLeast(2)
        val hAlign = vc.heightAlignment.coerceAtLeast(2)
        fun round(v: Int, a: Int) = ((v + a / 2) / a * a).coerceAtLeast(a * 4)
        var w = round(reqW, wAlign)
        var h = round(reqH, hAlign)
        if (vc.isSizeSupported(w, h) && vc.areSizeAndRateSupported(w, h, fps.toDouble())) {
            return w to h
        }
        var scale = 0.9
        while (scale >= 0.25) {
            w = round((reqW * scale).toInt(), wAlign)
            h = round((reqH * scale).toInt(), hAlign)
            if (vc.isSizeSupported(w, h) && vc.areSizeAndRateSupported(w, h, fps.toDouble())) {
                return w to h
            }
            scale *= 0.88
        }
        return round(reqW, wAlign) to round(reqH, hAlign)
    }
}
