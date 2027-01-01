package com.myseng.app.live

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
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
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import java.nio.ByteBuffer

/**
 * Nguồn âm thanh nền từ URL (MP3, AAC/M4A, OGG, WAV, HLS audio...).
 * - Giải mã bằng Media3 ExoPlayer, tự lặp lại (REPEAT_MODE_ALL), tự kết nối lại nếu mất mạng.
 * - Tách PCM qua TeeAudioProcessor vào PcmResamplerBuffer để trộn vào AAC của livestream,
 *   không phát ra loa trừ khi bật "nghe thử".
 */
@OptIn(UnstableApi::class)
class AudioUrlSource(
    private val context: Context,
    val layerId: String,
    @Volatile var url: String,
    outSampleRate: Int,
    outChannels: Int,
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
                    .build()
            }
        }.setEnableDecoderFallback(true)

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(1500, 8000, 500, 1000)
            .build()

        val exo = ExoPlayer.Builder(context, renderersFactory)
            .setLoadControl(loadControl)
            .build()
        exo.volume = if (monitor) 1f else 0f
        exo.repeatMode = Player.REPEAT_MODE_ALL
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

            override fun onPlayerError(error: PlaybackException) {
                if (released) return
                audioBuffer.clear()
                setStatus(SourceStatus.ERROR)
                scheduleReconnect()
            }
        })

        val raw = url.trim()
        val item = MediaItem.fromUri(Uri.parse(raw))
        val httpFactory = DefaultHttpDataSource.Factory()
            .setConnectTimeoutMs(8000)
            .setReadTimeoutMs(12000)
            .setAllowCrossProtocolRedirects(true)
        val mediaSource = if (raw.contains(".m3u8", ignoreCase = true)) {
            HlsMediaSource.Factory(httpFactory)
                .setAllowChunklessPreparation(true)
                .createMediaSource(item)
        } else {
            ProgressiveMediaSource.Factory(httpFactory)
                .createMediaSource(item)
        }
        exo.setMediaSource(mediaSource)
        exo.prepare()
        player = exo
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
