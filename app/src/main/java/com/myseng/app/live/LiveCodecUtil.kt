package com.myseng.app.live

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat

data class CodecOption(
    val name: String,
    val mime: String,
    val hw: Boolean,
    val label: String,
    val info: MediaCodecInfo
) {
    val isHevc: Boolean get() = mime == MediaFormat.MIMETYPE_VIDEO_HEVC
}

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
