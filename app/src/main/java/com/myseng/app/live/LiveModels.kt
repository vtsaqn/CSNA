package com.myseng.app.live

import android.content.Context
import android.graphics.Color
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class SourceType(val label: String, val isVideoStream: Boolean) {
    SCREEN("Màn hình", true),
    RTSP("RTSP", true),
    HLS("HLS (.m3u8)", true),
    MPEG_TS("MPEG-TS (.ts)", true),
    CAMERA("Camera", true),
    IMAGE("Hình ảnh", false),
    TEXT("Văn bản", false),
    AUDIO_URL("Nhạc nền (URL)", false),
    LINK("Liên kết", false)
}

/** Chuẩn hóa địa chỉ trang web: "sanq.fun" -> "https://sanq.fun". */
fun normalizeLinkUrl(raw: String): String {
    val t = raw.trim()
    if (t.isEmpty()) return ""
    val lower = t.lowercase()
    return when {
        lower.startsWith("http://") || lower.startsWith("https://") ||
            lower.startsWith("file://") || lower.startsWith("about:") -> t
        t.startsWith("//") -> "https:$t"
        else -> "https://$t"
    }
}

enum class SourceStatus(val label: String) {
    IDLE("Chờ"),
    CONNECTING("Đang kết nối"),
    ONLINE("Trực tuyến"),
    OFFLINE("Mất nguồn"),
    ERROR("Lỗi")
}

enum class OutputMode(val label: String) {
    RTMP("RTMP"),
    TS_SERVER("MPEG-TS"),
    BOTH("Cả hai")
}

enum class AudioSourceMode(val label: String) {
    NONE("Tắt tiếng"),
    MIC("Micro"),
    STREAM("Từ luồng"),
    SYSTEM("Hệ thống"),
    MIX_STREAM_MIC("Trộn (Luồng + Mic)"),
    BACKGROUND("Nhạc nền")
}

data class LiveLayer(
    val id: String = UUID.randomUUID().toString(),
    val type: SourceType,
    val name: String,
    val url: String = "",
    val imagePath: String = "",
    val text: String = "LIVE",
    val textSizeSp: Float = 42f,
    val textColor: Int = Color.WHITE,
    val bgColor: Int = 0xAA000000.toInt(),
    val x: Float = 0.05f,
    val y: Float = 0.05f,
    val w: Float = 0.9f,
    val h: Float = 0.9f,
    val opacity: Float = 1f,
    val visible: Boolean = true,
    val locked: Boolean = false,
    val fitCenter: Boolean = true,
    val audioEnabled: Boolean = true,
    val audioVolume: Float = 1f,
    val cameraFacing: Int = 0,
    val linkInteractive: Boolean = false,
    val linkZoom: Float = 1f,
    val chromaKeyEnabled: Boolean = false,
    val chromaKeyColor: Int = 0xFF00FF00.toInt(),
    val chromaKeySimilarity: Float = 0.35f,
    val chromaKeySmoothness: Float = 0.1f,
    val cropX: Float = 0f,
    val cropY: Float = 0f,
    val cropW: Float = 1f,
    val cropH: Float = 1f,
    val cropAspectW: Float = 0f,
    val cropAspectH: Float = 0f,
    val version: Long = 1L
) {
    fun bump(): LiveLayer = copy(version = version + 1L)

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("type", type.name)
        put("name", name)
        put("url", url)
        put("imagePath", imagePath)
        put("text", text)
        put("textSizeSp", textSizeSp.toDouble())
        put("textColor", textColor)
        put("bgColor", bgColor)
        put("x", x.toDouble())
        put("y", y.toDouble())
        put("w", w.toDouble())
        put("h", h.toDouble())
        put("opacity", opacity.toDouble())
        put("visible", visible)
        put("locked", locked)
        put("fitCenter", fitCenter)
        put("audioEnabled", audioEnabled)
        put("audioVolume", audioVolume.toDouble())
        put("cameraFacing", cameraFacing)
        put("linkInteractive", linkInteractive)
        put("linkZoom", linkZoom.toDouble())
        put("chromaKeyEnabled", chromaKeyEnabled)
        put("chromaKeyColor", chromaKeyColor)
        put("chromaKeySimilarity", chromaKeySimilarity.toDouble())
        put("chromaKeySmoothness", chromaKeySmoothness.toDouble())
        put("cropX", cropX.toDouble())
        put("cropY", cropY.toDouble())
        put("cropW", cropW.toDouble())
        put("cropH", cropH.toDouble())
        put("cropAspectW", cropAspectW.toDouble())
        put("cropAspectH", cropAspectH.toDouble())
    }

    companion object {
        fun fromJson(o: JSONObject): LiveLayer? = runCatching {
            val type = SourceType.valueOf(o.getString("type"))
            LiveLayer(
                id = o.optString("id", UUID.randomUUID().toString()),
                type = type,
                name = o.optString("name", type.label),
                url = o.optString("url", ""),
                imagePath = o.optString("imagePath", ""),
                text = o.optString("text", "LIVE"),
                textSizeSp = o.optDouble("textSizeSp", 42.0).toFloat(),
                textColor = o.optInt("textColor", Color.WHITE),
                bgColor = o.optInt("bgColor", 0xAA000000.toInt()),
                x = o.optDouble("x", 0.05).toFloat().coerceIn(-0.9f, 0.98f),
                y = o.optDouble("y", 0.05).toFloat().coerceIn(-0.9f, 0.98f),
                w = o.optDouble("w", 0.9).toFloat().coerceIn(0.05f, 2f),
                h = o.optDouble("h", 0.9).toFloat().coerceIn(0.04f, 2f),
                opacity = o.optDouble("opacity", 1.0).toFloat().coerceIn(0f, 1f),
                visible = o.optBoolean("visible", true),
                locked = o.optBoolean("locked", false),
                fitCenter = o.optBoolean("fitCenter", true),
                audioEnabled = o.optBoolean("audioEnabled", true),
                audioVolume = o.optDouble("audioVolume", 1.0).toFloat().coerceIn(0f, 2f),
                cameraFacing = o.optInt("cameraFacing", 0).coerceIn(0, 1),
                linkInteractive = o.optBoolean("linkInteractive", false),
                linkZoom = o.optDouble("linkZoom", 1.0).toFloat().coerceIn(0.5f, 3f),
                chromaKeyEnabled = o.optBoolean("chromaKeyEnabled", false),
                chromaKeyColor = o.optInt("chromaKeyColor", 0xFF00FF00.toInt()),
                chromaKeySimilarity = o.optDouble("chromaKeySimilarity", 0.35).toFloat().coerceIn(0f, 1f),
                chromaKeySmoothness = o.optDouble("chromaKeySmoothness", 0.1).toFloat().coerceIn(0f, 0.5f),
                cropX = o.optDouble("cropX", 0.0).toFloat().coerceIn(0f, 0.96f),
                cropY = o.optDouble("cropY", 0.0).toFloat().coerceIn(0f, 0.96f),
                cropW = o.optDouble("cropW", 1.0).toFloat().coerceIn(0.02f, 1f),
                cropH = o.optDouble("cropH", 1.0).toFloat().coerceIn(0.02f, 1f),
                cropAspectW = o.optDouble("cropAspectW", 0.0).toFloat().coerceAtLeast(0f),
                cropAspectH = o.optDouble("cropAspectH", 0.0).toFloat().coerceAtLeast(0f)
            ).let { l ->
                // Đảm bảo vùng crop luôn nằm trong khung ảnh gốc
                val w = l.cropW.coerceAtMost(1f - l.cropX).coerceAtLeast(0.02f)
                val h = l.cropH.coerceAtMost(1f - l.cropY).coerceAtLeast(0.02f)
                l.copy(cropW = w, cropH = h)
            }
        }.getOrNull()
    }
}

data class LiveConfig(
    val width: Int = 1280,
    val height: Int = 720,
    val fps: Int = 30,
    val videoBitrateKbps: Int = 3500,
    val keyframeIntervalSec: Float = 2f,
    val videoCodecName: String = "",
    val audioCodecName: String = "",
    val audioBitrateKbps: Int = 128,
    val audioSampleRate: Int = 48000,
    val audioChannels: Int = 2,
    val audioMode: AudioSourceMode = AudioSourceMode.MIC,
    val audioSourceLayerId: String = "",
    val micVolume: Float = 1f,
    val streamVolume: Float = 1f,
    val monitorStreamAudio: Boolean = false,
    val monitorBackgroundAudio: Boolean = false,
    val outputMode: OutputMode = OutputMode.RTMP,
    val rtmpUrl: String = "",
    val rtmpKey: String = "",
    val tsPort: Int = 8080,
    val tsLatencyLevel: Int = TsLatency.DEFAULT_LEVEL,
    val autoReconnect: Boolean = true
) {
    fun fullRtmpUrl(): String {
        val base = rtmpUrl.trim()
        val key = rtmpKey.trim()
        if (base.isEmpty()) return ""
        if (key.isEmpty()) return base
        return if (base.endsWith("/")) "$base$key" else "$base/$key"
    }

    fun aspectRatio(): Float = if (height > 0) width.toFloat() / height.toFloat() else 16f / 9f

    fun toJson(): JSONObject = JSONObject().apply {
        put("width", width)
        put("height", height)
        put("fps", fps)
        put("videoBitrateKbps", videoBitrateKbps)
        put("keyframeIntervalSec", keyframeIntervalSec.toDouble())
        put("videoCodecName", videoCodecName)
        put("audioCodecName", audioCodecName)
        put("audioBitrateKbps", audioBitrateKbps)
        put("audioSampleRate", audioSampleRate)
        put("audioChannels", audioChannels)
        put("audioMode", audioMode.name)
        put("audioSourceLayerId", audioSourceLayerId)
        put("micVolume", micVolume.toDouble())
        put("streamVolume", streamVolume.toDouble())
        put("monitorStreamAudio", monitorStreamAudio)
        put("monitorBackgroundAudio", monitorBackgroundAudio)
        put("outputMode", outputMode.name)
        put("rtmpUrl", rtmpUrl)
        put("rtmpKey", rtmpKey)
        put("tsPort", tsPort)
        put("tsLatencyLevel", tsLatencyLevel)
        put("autoReconnect", autoReconnect)
    }

    companion object {
        fun fromJson(o: JSONObject): LiveConfig = LiveConfig(
            width = o.optInt("width", 1280).coerceIn(256, 3840),
            height = o.optInt("height", 720).coerceIn(256, 3840),
            fps = o.optInt("fps", 30).coerceIn(10, 60),
            videoBitrateKbps = o.optInt("videoBitrateKbps", 3500).coerceIn(300, 25000),
            keyframeIntervalSec = o.optDouble("keyframeIntervalSec", 2.0).toFloat().coerceIn(0.5f, 10f),
            videoCodecName = o.optString("videoCodecName", ""),
            audioCodecName = o.optString("audioCodecName", ""),
            audioBitrateKbps = o.optInt("audioBitrateKbps", 128).coerceIn(32, 320),
            audioSampleRate = o.optInt("audioSampleRate", 48000).let { if (it == 44100) 44100 else 48000 },
            audioChannels = o.optInt("audioChannels", 2).coerceIn(1, 2),
            audioMode = runCatching { AudioSourceMode.valueOf(o.optString("audioMode", "MIC")) }
                .getOrDefault(AudioSourceMode.MIC),
            audioSourceLayerId = o.optString("audioSourceLayerId", ""),
            micVolume = o.optDouble("micVolume", 1.0).toFloat().coerceIn(0f, 2f),
            streamVolume = o.optDouble("streamVolume", 1.0).toFloat().coerceIn(0f, 2f),
            monitorStreamAudio = o.optBoolean("monitorStreamAudio", false),
            monitorBackgroundAudio = o.optBoolean("monitorBackgroundAudio", false),
            outputMode = runCatching { OutputMode.valueOf(o.optString("outputMode", "RTMP")) }
                .getOrDefault(OutputMode.RTMP),
            rtmpUrl = o.optString("rtmpUrl", ""),
            rtmpKey = o.optString("rtmpKey", ""),
            tsPort = o.optInt("tsPort", 8080).coerceIn(1024, 65535),
            tsLatencyLevel = o.optInt("tsLatencyLevel", TsLatency.DEFAULT_LEVEL).coerceIn(0, TsLatency.PROFILES.lastIndex),
            autoReconnect = o.optBoolean("autoReconnect", true)
        )
    }
}

data class LiveStats(
    val isLive: Boolean = false,
    val outputState: String = "Sẵn sàng",
    val rtmpConnected: Boolean = false,
    val tsClients: Int = 0,
    val actualFps: Float = 0f,
    val actualWidth: Int = 0,
    val actualHeight: Int = 0,
    val targetFps: Int = 0,
    val bitrateKbps: Int = 0,
    val uptimeSec: Long = 0L,
    val droppedFrames: Long = 0L,
    val reconnectCount: Int = 0,
    val activeCodecLabel: String = "",
    val activeAudioLabel: String = "",
    val hasMediaProjection: Boolean = false,
    val layerStatuses: Map<String, SourceStatus> = emptyMap(),
    val lastError: String? = null
)

object LiveStore {
    private const val PREF = "live_studio"
    private const val KEY_CFG = "config"
    private const val KEY_LAYERS = "layers"

    fun loadConfig(context: Context): LiveConfig {
        val raw = context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(KEY_CFG, null)
            ?: return LiveConfig()
        return runCatching { LiveConfig.fromJson(JSONObject(raw)) }.getOrDefault(LiveConfig())
    }

    fun saveConfig(context: Context, config: LiveConfig) {
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .edit().putString(KEY_CFG, config.toJson().toString()).apply()
    }

    fun loadLayers(context: Context): List<LiveLayer> {
        val raw = context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(KEY_LAYERS, null)
            ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    LiveLayer.fromJson(arr.getJSONObject(i))?.let(::add)
                }
            }
        }.getOrDefault(emptyList())
    }

    fun saveLayers(context: Context, layers: List<LiveLayer>) {
        val arr = JSONArray()
        layers.forEach { arr.put(it.toJson()) }
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .edit().putString(KEY_LAYERS, arr.toString()).apply()
    }
}
