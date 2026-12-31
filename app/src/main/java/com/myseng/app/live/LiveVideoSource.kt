package com.myseng.app.live

import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.Surface
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.TeeAudioProcessor
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.rtsp.RtspMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import java.nio.ByteBuffer

/**
 * Nguồn video luồng mạng (RTSP, HLS .m3u8, HTTP MPEG-TS live.ts) dùng Media3 ExoPlayer.
 * - Giải mã phần cứng thẳng vào Surface của GL compositor (zero-copy).
 * - Tách PCM qua TeeAudioProcessor để lấy âm thanh trực tiếp từ luồng.
 * - Tự động kết nối lại nền nếu mất nguồn, không làm dừng livestream.
 */
@OptIn(UnstableApi::class)
class StreamVideoSource(
    private val context: Context,
    val layerId: String,
    val type: SourceType,
    @Volatile var url: String,
    private val outputSurface: Surface,
    outSampleRate: Int,
    outChannels: Int,
    private val onVideoSize: (Int, Int) -> Unit,
    private val onStatus: (SourceStatus) -> Unit
) {
    private val main = Handler(Looper.getMainLooper())
    val audioBuffer = PcmResamplerBuffer(outSampleRate, outChannels, maxSeconds = 2f)

    @Volatile
    var status: SourceStatus = SourceStatus.IDLE
        private set

    @Volatile
    var audioEnabled: Boolean = true

    @Volatile
    var layerVolume: Float = 1f

    @Volatile
    var monitor: Boolean = false
        set(value) {
            field = value
            main.post { player?.volume = if (value) 1f else 0f }
        }

    private var player: ExoPlayer? = null
    private var released = false
    private var reconnectDelayMs = 1500L
    private var reconnectScheduled = false
    private var useRtspTcp = true

    private val reconnectRunnable = Runnable {
        reconnectScheduled = false
        if (!released && url.isNotBlank()) connectInternal()
    }

    fun start() {
        main.post {
            if (released) return@post
            if (url.isBlank()) {
                setStatus(SourceStatus.OFFLINE)
                return@post
            }
            connectInternal()
        }
    }

    fun updateUrl(newUrl: String) {
        if (url == newUrl) return
        url = newUrl
        reconnectNow()
    }

    fun reconnectNow() {
        main.post {
            if (released) return@post
            main.removeCallbacks(reconnectRunnable)
            reconnectScheduled = false
            reconnectDelayMs = 1500L
            audioBuffer.clear()
            if (url.isBlank()) {
                releasePlayerOnly()
                setStatus(SourceStatus.OFFLINE)
            } else {
                connectInternal()
            }
        }
    }

    private fun connectInternal() {
        releasePlayerOnly()
        audioBuffer.clear()
        setStatus(SourceStatus.CONNECTING)

        val teeSink = object : TeeAudioProcessor.AudioBufferSink {
            override fun flush(sampleRateHz: Int, channelCount: Int, encoding: Int) {
                if (encoding == C.ENCODING_PCM_16BIT) {
                    audioBuffer.configure(sampleRateHz, channelCount)
                }
            }

            override fun handleBuffer(buffer: ByteBuffer) {
                if (audioEnabled && status == SourceStatus.ONLINE) {
                    audioBuffer.writePcm16(buffer)
                }
            }
        }
        val teeProcessor = TeeAudioProcessor(teeSink)

        val renderersFactory = object : DefaultRenderersFactory(context) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioOutputPlaybackParams: Boolean
            ): AudioSink {
                return DefaultAudioSink.Builder(context)
                    .setAudioProcessors(arrayOf<AudioProcessor>(teeProcessor))
                    .setEnableFloatOutput(false)
                    .setEnableAudioOutputPlaybackParameters(false)
                    .build()
            }
        }.setEnableDecoderFallback(true)

        // Bộ đệm thấp cho livestream ổn định nhưng không trễ quá nhiều
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(1000, 4000, 500, 1000)
            .build()

        val exo = ExoPlayer.Builder(context, renderersFactory)
            .setLoadControl(loadControl)
            .build()

        exo.setVideoSurface(outputSurface)
        exo.volume = if (monitor) 1f else 0f
        exo.playWhenReady = true
        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (released) return
                when (state) {
                    Player.STATE_READY -> {
                        reconnectDelayMs = 1500L
                        setStatus(SourceStatus.ONLINE)
                    }
                    Player.STATE_BUFFERING -> {
                        if (status != SourceStatus.ONLINE) setStatus(SourceStatus.CONNECTING)
                    }
                    Player.STATE_ENDED -> {
                        setStatus(SourceStatus.OFFLINE)
                        scheduleReconnect()
                    }
                    Player.STATE_IDLE -> {
                        if (status == SourceStatus.ONLINE) setStatus(SourceStatus.OFFLINE)
                    }
                }
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    onVideoSize(videoSize.width, videoSize.height)
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (released) return
                audioBuffer.clear()
                setStatus(SourceStatus.ERROR)
                if (type == SourceType.RTSP) useRtspTcp = !useRtspTcp
                scheduleReconnect()
            }
        })

        val mediaSource = buildMediaSource(url)
        exo.setMediaSource(mediaSource)
        exo.prepare()
        player = exo
    }

    private fun buildMediaSource(rawUrl: String) = run {
        val uri = Uri.parse(rawUrl.trim())
        val item = MediaItem.fromUri(uri)
        val lower = rawUrl.lowercase()
        val httpFactory = DefaultHttpDataSource.Factory()
            .setConnectTimeoutMs(6000)
            .setReadTimeoutMs(8000)
            .setAllowCrossProtocolRedirects(true)
        when {
            type == SourceType.RTSP || lower.startsWith("rtsp://") || lower.startsWith("rtsps://") -> {
                RtspMediaSource.Factory()
                    .setForceUseRtpTcp(useRtspTcp)
                    .setTimeoutMs(6000)
                    .createMediaSource(item)
            }
            type == SourceType.HLS || lower.contains(".m3u8") -> {
                HlsMediaSource.Factory(httpFactory)
                    .setAllowChunklessPreparation(true)
                    .createMediaSource(item)
            }
            else -> {
                ProgressiveMediaSource.Factory(httpFactory)
                    .createMediaSource(item)
            }
        }
    }

    private fun scheduleReconnect() {
        if (released || reconnectScheduled) return
        reconnectScheduled = true
        val delay = reconnectDelayMs
        reconnectDelayMs = (reconnectDelayMs * 1.6).toLong().coerceAtMost(10_000L)
        main.postDelayed(reconnectRunnable, delay)
    }

    private fun setStatus(s: SourceStatus) {
        if (status != s) {
            status = s
            onStatus(s)
        }
    }

    private fun releasePlayerOnly() {
        val p = player ?: return
        player = null
        runCatching { p.clearVideoSurface() }
        runCatching { p.release() }
    }

    fun release() {
        released = true
        main.post {
            main.removeCallbacks(reconnectRunnable)
            reconnectScheduled = false
            audioBuffer.clear()
            releasePlayerOnly()
            setStatus(SourceStatus.OFFLINE)
        }
    }
}

/**
 * Nguồn chia sẻ màn hình thiết bị qua VirtualDisplay -> SurfaceTexture.
 * Khi MediaProjection bị dừng, chỉ đánh dấu OFFLINE và giải phóng VirtualDisplay — không tắt live.
 */
class ScreenVideoSource(
    val layerId: String,
    private val outputSurface: Surface,
    private val onStatus: (SourceStatus) -> Unit
) {
    private var virtualDisplay: VirtualDisplay? = null
    @Volatile
    var status: SourceStatus = SourceStatus.OFFLINE
        private set

    fun attach(mp: MediaProjection, width: Int, height: Int, dpi: Int) {
        detach()
        runCatching {
            virtualDisplay = mp.createVirtualDisplay(
                "myseng-live-$layerId",
                width.coerceAtLeast(16),
                height.coerceAtLeast(16),
                dpi.coerceAtLeast(120),
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                outputSurface,
                null,
                null
            )
            status = SourceStatus.ONLINE
            onStatus(SourceStatus.ONLINE)
        }.onFailure {
            status = SourceStatus.ERROR
            onStatus(SourceStatus.ERROR)
        }
    }

    fun detach() {
        val vd = virtualDisplay
        virtualDisplay = null
        if (vd != null) {
            runCatching { vd.release() }
        }
        if (status != SourceStatus.OFFLINE) {
            status = SourceStatus.OFFLINE
            onStatus(SourceStatus.OFFLINE)
        }
    }
}
