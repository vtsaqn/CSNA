package com.myseng.app.live

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.drawable.Icon
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.view.Surface
import android.widget.Toast
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Dịch vụ trung tâm cho chế độ Studio Live (kiểu OBS).
 * - Chạy EGL/GLES2 ghép hình siêu nhẹ (zero-copy SurfaceTexture).
 * - Khi bấm LIVE: luôn phát liên tục nền đen dù mọi nguồn mất / MediaProjection dừng.
 * - Khi không LIVE và Activity đóng: tự giải phóng để không tốn CPU/GPU.
 */
class LiveService : Service() {
    inner class LocalBinder : Binder() {
        val service: LiveService get() = this@LiveService
    }

    private val binder = LocalBinder()
    private val main = Handler(Looper.getMainLooper())

    private val _config = MutableStateFlow(LiveConfig())
    val config: StateFlow<LiveConfig> = _config.asStateFlow()

    private val _layers = MutableStateFlow<List<LiveLayer>>(emptyList())
    val layers: StateFlow<List<LiveLayer>> = _layers.asStateFlow()

    private val _stats = MutableStateFlow(LiveStats())
    val stats: StateFlow<LiveStats> = _stats.asStateFlow()

    private var glThread: HandlerThread? = null
    private var glHandler: Handler? = null
    private val compositor = LiveGlCompositor()

    private val streamSources = ConcurrentHashMap<String, StreamVideoSource>()
    private val screenSources = ConcurrentHashMap<String, ScreenVideoSource>()
    private val cameraSources = ConcurrentHashMap<String, CameraVideoSource>()
    private val audioSources = ConcurrentHashMap<String, AudioUrlSource>()
    private val pendingStreamIds = ConcurrentHashMap.newKeySet<String>()
    private val pendingScreenIds = ConcurrentHashMap.newKeySet<String>()
    private val pendingCameraIds = ConcurrentHashMap.newKeySet<String>()
    private val pendingAudioIds = ConcurrentHashMap.newKeySet<String>()
    private val layerStatuses = ConcurrentHashMap<String, SourceStatus>()

    @Volatile
    private var renderLoopRunning = false
    @Volatile
    private var isLive = false
    @Volatile
    private var hasPreviewSurface = false
    private val previewToken = AtomicLong(0L)

    private var videoEncoder: MediaCodec? = null
    private var videoEncoderThread: HandlerThread? = null
    private var audioEngine: LiveAudioEngine? = null
    private var rtmpPublisher: LiveRtmpPublisher? = null
    private var tsServer: LiveTsServer? = null
    private var mediaProjection: MediaProjection? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var foregroundStarted = false
    private var currentFgsType = 0

    private var liveStartMs = 0L
    private var activeCodecLabel = ""
    private var activeAudioLabel = ""
    private var rtmpConnected = false
    private var outputState = "Sẵn sàng"
    private var lastError: String? = null
    private var actualWidth = 1280
    private var actualHeight = 720
    @Volatile
    private var liveFps = 30
    private val frameCounter = AtomicInteger(0)
    private val videoBytesCounter = AtomicLong(0L)
    private var lastStatsMs = 0L
    private var lastSaveMs = 0L
    private var isBound = false

    private val saveRunnable = Runnable {
        LiveStore.saveLayers(applicationContext, _layers.value)
    }

    private val renderTick = object : Runnable {
        private var startNs = 0L
        private var frameIdx = 0L

        fun reset() {
            startNs = System.nanoTime()
            frameIdx = 0L
        }

        override fun run() {
            if (!renderLoopRunning) return
            val cfg = _config.value
            val fps = if (isLive) liveFps.coerceIn(10, 60) else minOf(cfg.fps, 30).coerceIn(10, 30)
            val intervalNs = 1_000_000_000L / fps
            val nowNs = System.nanoTime()
            if (startNs == 0L) startNs = nowNs

            val ptsNs = nowNs
            val onlineIds = HashSet<String>()
            for ((id, s) in streamSources) if (s.status == SourceStatus.ONLINE) onlineIds.add(id)
            for ((id, s) in screenSources) if (s.status == SourceStatus.ONLINE) onlineIds.add(id)
            for ((id, s) in cameraSources) if (s.status == SourceStatus.ONLINE) onlineIds.add(id)

            compositor.renderFrame(
                layers = _layers.value,
                canvasW = actualWidth,
                canvasH = actualHeight,
                ptsNs = ptsNs,
                onlineVideoIds = onlineIds
            )
            frameCounter.incrementAndGet()

            frameIdx++
            val nextTargetNs = startNs + frameIdx * intervalNs
            val delayNs = nextTargetNs - System.nanoTime()
            val delayMs = (delayNs / 1_000_000L).coerceIn(0L, 100L)
            if (delayNs < -intervalNs * 3) {
                startNs = System.nanoTime()
                frameIdx = 0L
            }
            glHandler?.postDelayed(this, delayMs)
        }
    }

    private val statsTick = object : Runnable {
        override fun run() {
            if (!isLive && !isBound) return
            val now = System.currentTimeMillis()
            val elapsedMs = (now - lastStatsMs).coerceAtLeast(1L)
            lastStatsMs = now
            val fps = (frameCounter.getAndSet(0) * 1000f) / elapsedMs
            val rtmpBytes = rtmpPublisher?.consumeBytesSent() ?: 0L
            val encBytes = videoBytesCounter.getAndSet(0L)
            val bps = if (rtmpPublisher != null && rtmpConnected) {
                (rtmpBytes * 8L * 1000L) / elapsedMs
            } else {
                (encBytes * 8L * 1000L) / elapsedMs
            }
            val uptime = if (isLive) ((now - liveStartMs) / 1000L).coerceAtLeast(0L) else 0L
            _stats.value = LiveStats(
                isLive = isLive,
                outputState = if (isLive) outputState else "Xem trước",
                rtmpConnected = rtmpConnected,
                tsClients = tsServer?.clientCount ?: 0,
                actualFps = fps,
                actualWidth = actualWidth,
                actualHeight = actualHeight,
                targetFps = if (isLive) liveFps else _config.value.fps,
                bitrateKbps = (bps / 1000L).toInt(),
                uptimeSec = uptime,
                droppedFrames = rtmpPublisher?.droppedFrames?.get() ?: 0L,
                reconnectCount = rtmpPublisher?.reconnectCount?.get() ?: 0,
                activeCodecLabel = activeCodecLabel,
                activeAudioLabel = activeAudioLabel,
                hasMediaProjection = mediaProjection != null,
                layerStatuses = HashMap(layerStatuses),
                lastError = lastError
            )
            if (isLive) {
                refreshForegroundTypeIfNeeded()
                updateNotification()
            }
            main.postDelayed(this, 700L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        ensureNotifChannel()
        _config.value = LiveStore.loadConfig(this)
        _layers.value = LiveStore.loadLayers(this)
        actualWidth = _config.value.width
        actualHeight = _config.value.height
        liveFps = _config.value.fps
        initGlThread()
        syncVideoSources(_layers.value)
        lastStatsMs = System.currentTimeMillis()
        main.post(statsTick)
    }

    override fun onBind(intent: Intent?): IBinder {
        isBound = true
        ensureRenderLoop()
        main.removeCallbacks(statsTick)
        main.post(statsTick)
        return binder
    }

    override fun onRebind(intent: Intent?) {
        super.onRebind(intent)
        isBound = true
        ensureRenderLoop()
        main.removeCallbacks(statsTick)
        main.post(statsTick)
    }

    override fun onUnbind(intent: Intent?): Boolean {
        isBound = false
        // Khi đang LIVE: tiếp tục phát nền (kể cả khi Activity đóng / vuốt về Home).
        if (!isLive) {
            stopRenderLoop()
            stopSelf()
        }
        return true
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Người dùng vuốt app khỏi danh sách gần đây -> mới dừng LIVE.
        if (isLive) stopLive()
        stopRenderLoop()
        if (!isBound) stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopLive()
                if (!isBound) stopSelf()
            }
            ACTION_START -> {
                val rc = intent.getIntExtra(EXTRA_RC, 0)
                @Suppress("DEPRECATION")
                val data = intent.getParcelableExtra<Intent>(EXTRA_DATA)
                startLiveInternal(rc, data)
            }
        }
        return START_NOT_STICKY
    }

    private fun initGlThread() {
        if (glThread != null) return
        val ht = HandlerThread("live-gl").also { it.start() }
        val h = Handler(ht.looper)
        glThread = ht
        glHandler = h
        val latch = CountDownLatch(1)
        h.post {
            runCatching { compositor.init() }
                .onFailure { lastError = "Lỗi khởi tạo GPU: ${it.message}" }
            latch.countDown()
        }
        latch.await(2, TimeUnit.SECONDS)
    }

    private fun ensureRenderLoop() {
        if (renderLoopRunning) return
        if (!isLive && !hasPreviewSurface) return
        renderLoopRunning = true
        renderTick.reset()
        glHandler?.post(renderTick)
    }

    private fun stopRenderLoop() {
        renderLoopRunning = false
        glHandler?.removeCallbacks(renderTick)
    }

    fun attachPreviewSurface(surface: Surface, width: Int, height: Int): Long {
        val token = previewToken.incrementAndGet()
        hasPreviewSurface = true
        glHandler?.post {
            if (previewToken.get() == token) {
                compositor.setPreviewSurface(surface, width, height)
            }
        }
        ensureRenderLoop()
        return token
    }

    fun detachPreviewSurface(token: Long) {
        // Bỏ qua sự kiện destroy của SurfaceView cũ nếu đã có preview mới (vd. khi phóng to/thu nhỏ preview).
        if (token == 0L || previewToken.get() != token) return
        hasPreviewSurface = false
        val latch = CountDownLatch(1)
        glHandler?.post {
            if (previewToken.get() == token) {
                compositor.setPreviewSurface(null, 0, 0)
            }
            latch.countDown()
        }
        latch.await(500, TimeUnit.MILLISECONDS)
        if (!isLive) stopRenderLoop()
    }

    /** Nhận khung hình chụp từ WebView của lớp Liên kết để đưa vào luồng phát. */
    fun submitLinkFrame(layerId: String, bitmap: Bitmap) {
        compositor.submitLinkFrame(layerId, bitmap)
    }

    fun updateConfig(newConfig: LiveConfig) {
        val prev = _config.value
        _config.value = newConfig
        LiveStore.saveConfig(this, newConfig)
        if (!isLive) {
            actualWidth = newConfig.width
            actualHeight = newConfig.height
            liveFps = newConfig.fps
        }
        if (prev.monitorStreamAudio != newConfig.monitorStreamAudio) {
            updateStreamMonitoring(newConfig)
        }
        if (prev.monitorBackgroundAudio != newConfig.monitorBackgroundAudio) {
            for (src in audioSources.values) src.monitor = newConfig.monitorBackgroundAudio
        }
        if (prev.audioSourceLayerId != newConfig.audioSourceLayerId ||
            prev.audioMode != newConfig.audioMode
        ) {
            updateStreamMonitoring(newConfig)
        }
    }

    private fun updateStreamMonitoring(cfg: LiveConfig) {
        val targetId = resolveAudioStreamLayerId(cfg)
        for ((id, src) in streamSources) {
            src.monitor = cfg.monitorStreamAudio && id == targetId
        }
        for (src in audioSources.values) {
            src.monitor = cfg.monitorBackgroundAudio
        }
    }

    fun updateLayers(newLayers: List<LiveLayer>, persistImmediately: Boolean = false) {
        _layers.value = newLayers
        syncVideoSources(newLayers)
        refreshForegroundTypeIfNeeded()
        if (persistImmediately) {
            main.removeCallbacks(saveRunnable)
            LiveStore.saveLayers(this, newLayers)
            lastSaveMs = System.currentTimeMillis()
        } else {
            val now = System.currentTimeMillis()
            if (now - lastSaveMs > 400L) {
                main.removeCallbacks(saveRunnable)
                main.postDelayed(saveRunnable, 350L)
                lastSaveMs = now
            }
        }
    }

    fun addLayer(layer: LiveLayer) {
        updateLayers(_layers.value + layer, persistImmediately = true)
    }

    fun removeLayer(id: String) {
        updateLayers(_layers.value.filterNot { it.id == id }, persistImmediately = true)
    }

    fun reconnectLayer(id: String) {
        streamSources[id]?.reconnectNow()
        cameraSources[id]?.reconnectNow()
        audioSources[id]?.reconnectNow()
    }

    fun attachMediaProjection(resultCode: Int, data: Intent) {
        if (isLive) {
            val hasMic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            promoteForeground(
                withProjection = true,
                withMic = wantsMic(_config.value) && hasMic,
                withCamera = hasCameraFgs()
            )
        }
        setupMediaProjection(resultCode, data)
    }

    fun startLive(projectionResultCode: Int, projectionData: Intent?) {
        val intent = Intent(this, LiveService::class.java).apply {
            action = ACTION_START
            if (projectionData != null) {
                putExtra(EXTRA_RC, projectionResultCode)
                putExtra(EXTRA_DATA, projectionData)
            }
        }
        startForegroundService(intent)
    }

    fun stopLive() {
        if (!isLive && videoEncoder == null && rtmpPublisher == null && tsServer == null && !foregroundStarted) return
        isLive = false
        outputState = "Đang dừng…"
        rtmpConnected = false

        rtmpPublisher?.stop()
        rtmpPublisher = null

        CloudflareTunnel.stopIfOwner("studio_live")

        tsServer?.close()
        tsServer = null

        audioEngine?.stop()
        audioEngine = null

        val encLatch = CountDownLatch(1)
        glHandler?.post {
            compositor.setEncoderSurface(null, actualWidth, actualHeight)
            encLatch.countDown()
        }
        encLatch.await(800, TimeUnit.MILLISECONDS)

        val enc = videoEncoder
        videoEncoder = null
        if (enc != null) {
            runCatching { enc.stop() }
            runCatching { enc.release() }
        }
        videoEncoderThread?.quitSafely()
        runCatching { videoEncoderThread?.join(500) }
        videoEncoderThread = null

        // Giữ nguyên các nguồn stream & preview nếu Activity còn mở; giải phóng MediaProjection khi dừng live
        releaseMediaProjection()
        releaseLocks()
        actualWidth = _config.value.width
        actualHeight = _config.value.height
        liveFps = _config.value.fps
        outputState = "Sẵn sàng"
        lastError = null
        if (!hasPreviewSurface) stopRenderLoop()
        stopForeground(STOP_FOREGROUND_REMOVE)
        foregroundStarted = false
        currentFgsType = 0
    }

    private fun startLiveInternal(rc: Int, data: Intent?) {
        if (isLive) return
        val cfg = _config.value
        val hasMic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val useMicFgs = wantsMic(cfg) && hasMic
        val hasProj = data != null

        // BẮT BUỘC gọi startForeground trước khi gọi getMediaProjection trên Android 14/15
        promoteForeground(withProjection = hasProj, withMic = useMicFgs, withCamera = hasCameraFgs())
        acquireLocks()

        if (wantsMic(cfg) && !hasMic) {
            toast("Chưa cấp quyền micro — sẽ phát âm thanh im lặng nếu không có luồng")
        }

        val wantRtmp = cfg.outputMode == OutputMode.RTMP || cfg.outputMode == OutputMode.BOTH
        val wantTs = cfg.outputMode == OutputMode.TS_SERVER || cfg.outputMode == OutputMode.BOTH
        val rtmpFull = cfg.fullRtmpUrl()
        if (wantRtmp && rtmpFull.isBlank() && !wantTs) {
            toast("Chưa nhập địa chỉ RTMP — vẫn chạy LIVE với bộ mã hóa, hãy thêm URL hoặc bật MPEG-TS")
        }

        try {
            val plan = LiveCodecUtil.chooseVideoEncoding(cfg.videoCodecName, cfg.width, cfg.height, cfg.fps)
                ?: throw IllegalStateException("Không tìm thấy bộ mã hóa H.264/H.265 hỗ trợ Surface")
            val picked = plan.encoder
            val w = plan.width
            val h = plan.height
            val encFps = plan.fps
            actualWidth = w
            actualHeight = h
            liveFps = encFps
            activeCodecLabel = picked.label
            if (w != cfg.width || h != cfg.height || encFps != cfg.fps) {
                val changes = mutableListOf<String>()
                if (w != cfg.width || h != cfg.height) {
                    changes += "độ phân giải ${w}×${h} thay vì ${cfg.width}×${cfg.height}"
                }
                if (encFps != cfg.fps) changes += "FPS $encFps thay vì ${cfg.fps}"
                if (w != cfg.width || h != cfg.height) {
                    toast("Thiết bị không hỗ trợ ${cfg.width}×${cfg.height} — đã dùng ${changes.joinToString(", ")}")
                } else {
                    toast("Đã giảm ${changes.joinToString(", ")} để giữ độ phân giải ${w}×${h}")
                }
            }

            if (data != null) {
                setupMediaProjection(rc, data)
            }

            val lat = TsLatency.get(cfg.tsLatencyLevel)
            if (wantTs) {
                val ts = LiveTsServer(cfg.tsPort, picked.isHevc, cfg.audioMode != AudioSourceMode.NONE, lat.queueMax)
                ts.start()
                tsServer = ts
                if (CloudflareTunnel.loadConfig(this).enabled) {
                    CloudflareTunnel.start(this, "studio_live", cfg.tsPort)
                }
            }

            if (wantRtmp && rtmpFull.isNotBlank()) {
                val pub = LiveRtmpPublisher(
                    url = rtmpFull,
                    width = w,
                    height = h,
                    fps = encFps,
                    videoBitrateKbps = cfg.videoBitrateKbps,
                    audioBitrateKbps = cfg.audioBitrateKbps,
                    audioSampleRate = cfg.audioSampleRate,
                    audioChannels = cfg.audioChannels,
                    hevc = picked.isHevc,
                    autoReconnect = cfg.autoReconnect
                ) { connected, label, err ->
                    rtmpConnected = connected
                    if (isLive) {
                        outputState = if (wantTs) "$label · TS:${cfg.tsPort}" else label
                        if (err != null) lastError = err
                    }
                }
                pub.start()
                rtmpPublisher = pub
            }

            val encSurface = setupVideoEncoder(picked, w, h, cfg, wantTs, encFps)
            val surfLatch = CountDownLatch(1)
            glHandler?.post {
                compositor.setEncoderSurface(encSurface, w, h)
                surfLatch.countDown()
            }
            surfLatch.await(1, TimeUnit.SECONDS)

            val audio = LiveAudioEngine(
                sampleRate = cfg.audioSampleRate,
                channels = cfg.audioChannels,
                bitrateKbps = cfg.audioBitrateKbps,
                preferredCodec = cfg.audioCodecName,
                streamBufferProvider = { provideActiveStreamAudioBuffer() },
                backgroundBufferProvider = { provideBackgroundAudioBuffers() },
                modeProvider = { _config.value.audioMode },
                micVolumeProvider = { _config.value.micVolume },
                streamVolumeProvider = { _config.value.streamVolume },
                hasMicPermission = {
                    checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                },
                mediaProjectionProvider = { mediaProjection },
                onFormat = { fmt ->
                    rtmpPublisher?.setAudioFormat(fmt)
                    tsServer?.setAudioFormat(fmt)
                },
                onEncoded = { buf, bi ->
                    rtmpPublisher?.pushAudio(buf, bi)
                    tsServer?.pushAudio(buf, bi)
                },
                onActiveLabel = { label -> activeAudioLabel = label }
            )
            audio.start()
            audioEngine = audio

            isLive = true
            liveStartMs = System.currentTimeMillis()
            lastError = null
            outputState = when {
                wantRtmp && rtmpFull.isNotBlank() && wantTs -> "Đang kết nối RTMP · TS:${cfg.tsPort}"
                wantRtmp && rtmpFull.isNotBlank() -> "Đang kết nối RTMP…"
                wantTs -> "Đang phát MPEG-TS :${cfg.tsPort}"
                else -> "Đang phát (chưa chọn đích)"
            }
            ensureRenderLoop()
            updateNotification()
        } catch (e: Exception) {
            lastError = e.message
            toast("Không bắt đầu Live được: ${e.message}")
            stopLive()
        }
    }

    private fun setupVideoEncoder(option: CodecOption, w: Int, h: Int, cfg: LiveConfig, wantTs: Boolean, fps: Int): Surface {
        val caps = option.info.getCapabilitiesForType(option.mime)
        val clampedBps = caps.videoCapabilities.bitrateRange.clamp(cfg.videoBitrateKbps * 1000)
        val lat = TsLatency.get(cfg.tsLatencyLevel)
        val format = MediaFormat.createVideoFormat(option.mime, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, clampedBps)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setFloat(MediaFormat.KEY_I_FRAME_INTERVAL, if (wantTs) lat.iFrameSec else cfg.keyframeIntervalSec)
            val cbr = caps.encoderCapabilities.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
            setInteger(
                MediaFormat.KEY_BITRATE_MODE,
                if (cbr) MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
                else MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
            )
            setLong(
                MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER,
                if (wantTs) lat.repeatUs else (1_000_000L / fps.coerceAtLeast(10))
            )
            if (wantTs && lat.lowLatencyHint) {
                setInteger(MediaFormat.KEY_PRIORITY, 0)
                runCatching { setInteger(MediaFormat.KEY_LATENCY, 0) }
            }
        }
        val codec = MediaCodec.createByCodecName(option.name)
        val ht = HandlerThread("live-venc").also { it.start() }
        videoEncoderThread = ht
        codec.setCallback(object : MediaCodec.Callback() {
            override fun onInputBufferAvailable(c: MediaCodec, index: Int) {}
            override fun onOutputBufferAvailable(c: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                try {
                    val buf = c.getOutputBuffer(index)
                    if (buf != null && info.size > 0) {
                        videoBytesCounter.addAndGet(info.size.toLong())
                        rtmpPublisher?.pushVideo(buf, info)
                        tsServer?.pushVideo(buf, info)
                    }
                } catch (_: Exception) {
                } finally {
                    runCatching { c.releaseOutputBuffer(index, false) }
                }
            }

            override fun onError(c: MediaCodec, e: MediaCodec.CodecException) {
                lastError = "Lỗi encoder: ${e.message}"
            }

            override fun onOutputFormatChanged(c: MediaCodec, fmt: MediaFormat) {
                rtmpPublisher?.setVideoFormat(fmt)
                tsServer?.setVideoFormat(fmt)
            }
        }, Handler(ht.looper))
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val surface = codec.createInputSurface()
        codec.start()
        videoEncoder = codec
        return surface
    }

    private fun setupMediaProjection(rc: Int, data: Intent) {
        releaseMediaProjection()
        runCatching {
            val mp = getSystemService(MediaProjectionManager::class.java).getMediaProjection(rc, data)
            mp?.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    // QUAN TRỌNG: Không dừng livestream khi mất quyền chia sẻ màn hình — chỉ hiện nền đen!
                    main.post {
                        screenSources.values.forEach { src ->
                            src.detach()
                            glHandler?.post { compositor.markInputOffline(src.layerId) }
                        }
                        mediaProjection = null
                        toast("Chia sẻ màn hình đã dừng — Live vẫn tiếp tục trên nền đen")
                    }
                }
            }, main)
            mediaProjection = mp
            val dpi = resources.displayMetrics.densityDpi
            screenSources.values.forEach { src ->
                if (mp != null) src.attach(mp, actualWidth, actualHeight, dpi)
            }
        }.onFailure {
            lastError = "Không mở được chia sẻ màn hình: ${it.message}"
        }
    }

    private fun releaseMediaProjection() {
        screenSources.values.forEach { src ->
            src.detach()
            glHandler?.post { compositor.markInputOffline(src.layerId) }
        }
        val mp = mediaProjection
        mediaProjection = null
        if (mp != null) runCatching { mp.stop() }
    }

    private fun syncVideoSources(layers: List<LiveLayer>) {
        val cfg = _config.value
        val activeStreamIds = HashSet<String>()
        val activeScreenIds = HashSet<String>()
        val activeCameraIds = HashSet<String>()
        val activeAudioIds = HashSet<String>()
        val audioTargetId = resolveAudioStreamLayerId(cfg)

        for (layer in layers) {
            when (layer.type) {
                SourceType.SCREEN -> {
                    activeScreenIds.add(layer.id)
                    if (!screenSources.containsKey(layer.id) && pendingScreenIds.add(layer.id)) {
                        createScreenSource(layer.id)
                    }
                }
                SourceType.CAMERA -> {
                    activeCameraIds.add(layer.id)
                    val existing = cameraSources[layer.id]
                    if (existing == null) {
                        if (pendingCameraIds.add(layer.id)) {
                            createCameraSource(layer, cfg)
                        }
                    } else {
                        existing.updateLensFacing(layer.cameraFacing)
                    }
                }
                SourceType.AUDIO_URL -> {
                    activeAudioIds.add(layer.id)
                    val existing = audioSources[layer.id]
                    if (existing == null) {
                        if (pendingAudioIds.add(layer.id)) {
                            createAudioUrlSource(layer, cfg)
                        }
                    } else {
                        existing.audioEnabled = layer.audioEnabled
                        existing.layerVolume = layer.audioVolume
                        existing.monitor = cfg.monitorBackgroundAudio
                        if (existing.url != layer.url) existing.updateUrl(layer.url)
                    }
                }
                SourceType.RTSP, SourceType.HLS, SourceType.MPEG_TS -> {
                    activeStreamIds.add(layer.id)
                    val existing = streamSources[layer.id]
                    if (existing == null) {
                        if (pendingStreamIds.add(layer.id)) {
                            createStreamSource(layer, cfg, monitor = cfg.monitorStreamAudio && layer.id == audioTargetId)
                        }
                    } else {
                        existing.audioEnabled = layer.audioEnabled
                        existing.layerVolume = layer.audioVolume
                        existing.monitor = cfg.monitorStreamAudio && layer.id == audioTargetId
                        if (existing.url != layer.url) existing.updateUrl(layer.url)
                    }
                }
                else -> {}
            }
        }

        val removeStream = streamSources.keys.filter { it !in activeStreamIds }
        for (id in removeStream) {
            pendingStreamIds.remove(id)
            streamSources.remove(id)?.release()
            layerStatuses.remove(id)
            glHandler?.post { compositor.releaseInputSurface(id) }
        }

        val removeScreen = screenSources.keys.filter { it !in activeScreenIds }
        for (id in removeScreen) {
            pendingScreenIds.remove(id)
            screenSources.remove(id)?.detach()
            layerStatuses.remove(id)
            glHandler?.post { compositor.releaseInputSurface(id) }
        }

        val removeCamera = cameraSources.keys.filter { it !in activeCameraIds }
        for (id in removeCamera) {
            pendingCameraIds.remove(id)
            cameraSources.remove(id)?.release()
            layerStatuses.remove(id)
            glHandler?.post { compositor.releaseInputSurface(id) }
        }

        val removeAudio = audioSources.keys.filter { it !in activeAudioIds }
        for (id in removeAudio) {
            pendingAudioIds.remove(id)
            audioSources.remove(id)?.release()
            layerStatuses.remove(id)
        }
    }

    private fun createStreamSource(layer: LiveLayer, cfg: LiveConfig, monitor: Boolean) {
        val h = glHandler ?: return
        layerStatuses[layer.id] = SourceStatus.IDLE
        h.post {
            pendingStreamIds.remove(layer.id)
            if (_layers.value.none { it.id == layer.id }) return@post
            val surf = compositor.createInputSurface(layer.id, 1280, 720)
            val src = StreamVideoSource(
                context = applicationContext,
                layerId = layer.id,
                type = layer.type,
                url = layer.url,
                outputSurface = surf,
                outSampleRate = cfg.audioSampleRate,
                outChannels = cfg.audioChannels,
                onVideoSize = { vw, vh -> glHandler?.post { compositor.updateInputSize(layer.id, vw, vh) } },
                onStatus = { st ->
                    layerStatuses[layer.id] = st
                    if (st != SourceStatus.ONLINE) {
                        glHandler?.post { compositor.markInputOffline(layer.id) }
                    }
                }
            ).apply {
                audioEnabled = layer.audioEnabled
                layerVolume = layer.audioVolume
                this.monitor = monitor
            }
            streamSources[layer.id] = src
            src.start()
        }
    }

    private fun createScreenSource(layerId: String) {
        val h = glHandler ?: return
        layerStatuses[layerId] = SourceStatus.OFFLINE
        h.post {
            pendingScreenIds.remove(layerId)
            if (_layers.value.none { it.id == layerId }) return@post
            val surf = compositor.createInputSurface(layerId, actualWidth, actualHeight)
            val src = ScreenVideoSource(layerId, surf) { st ->
                layerStatuses[layerId] = st
                if (st != SourceStatus.ONLINE) {
                    glHandler?.post { compositor.markInputOffline(layerId) }
                }
            }
            screenSources[layerId] = src
            val mp = mediaProjection
            if (mp != null) {
                src.attach(mp, actualWidth, actualHeight, resources.displayMetrics.densityDpi)
            }
        }
    }

    private fun createCameraSource(layer: LiveLayer, cfg: LiveConfig) {
        val h = glHandler ?: return
        layerStatuses[layer.id] = SourceStatus.IDLE
        h.post {
            pendingCameraIds.remove(layer.id)
            if (_layers.value.none { it.id == layer.id }) return@post
            val surf = compositor.createInputSurface(layer.id, 1280, 720)
            val src = CameraVideoSource(
                context = applicationContext,
                layerId = layer.id,
                lensFacing = layer.cameraFacing,
                outputSurface = surf,
                preferredW = cfg.width,
                preferredH = cfg.height,
                onSize = { w, hgt -> glHandler?.post { compositor.updateInputSize(layer.id, w, hgt) } },
                onStatus = { st ->
                    layerStatuses[layer.id] = st
                    if (st != SourceStatus.ONLINE) {
                        glHandler?.post { compositor.markInputOffline(layer.id) }
                    }
                }
            )
            cameraSources[layer.id] = src
            src.start()
        }
    }

    private fun createAudioUrlSource(layer: LiveLayer, cfg: LiveConfig) {
        pendingAudioIds.remove(layer.id)
        if (_layers.value.none { it.id == layer.id }) return
        layerStatuses[layer.id] = SourceStatus.IDLE
        val src = AudioUrlSource(
            context = applicationContext,
            layerId = layer.id,
            url = layer.url,
            outSampleRate = cfg.audioSampleRate,
            outChannels = cfg.audioChannels,
            onStatus = { st -> layerStatuses[layer.id] = st }
        ).apply {
            audioEnabled = layer.audioEnabled
            layerVolume = layer.audioVolume
            monitor = cfg.monitorBackgroundAudio
        }
        audioSources[layer.id] = src
        src.start()
    }

    private fun provideBackgroundAudioBuffers(): List<Pair<PcmResamplerBuffer, Float>> {
        val list = ArrayList<Pair<PcmResamplerBuffer, Float>>()
        for (src in audioSources.values) {
            if (src.audioEnabled && src.status == SourceStatus.ONLINE) {
                list.add(src.audioBuffer to src.layerVolume)
            }
        }
        return list
    }

    private fun resolveAudioStreamLayerId(cfg: LiveConfig): String? {
        if (cfg.audioSourceLayerId.isNotBlank() && streamSources.containsKey(cfg.audioSourceLayerId)) {
            return cfg.audioSourceLayerId
        }
        return _layers.value.firstOrNull {
            it.type in setOf(SourceType.RTSP, SourceType.HLS, SourceType.MPEG_TS) &&
                it.audioEnabled && streamSources[it.id]?.status == SourceStatus.ONLINE
        }?.id ?: _layers.value.firstOrNull {
            it.type in setOf(SourceType.RTSP, SourceType.HLS, SourceType.MPEG_TS) && it.audioEnabled
        }?.id
    }

    private fun provideActiveStreamAudioBuffer(): Pair<PcmResamplerBuffer?, Float> {
        val id = resolveAudioStreamLayerId(_config.value) ?: return null to 1f
        val src = streamSources[id] ?: return null to 1f
        if (!src.audioEnabled) return null to 1f
        return src.audioBuffer to src.layerVolume
    }

    private fun wantsMic(cfg: LiveConfig): Boolean =
        cfg.audioMode == AudioSourceMode.MIC ||
            cfg.audioMode == AudioSourceMode.SYSTEM ||
            cfg.audioMode == AudioSourceMode.MIX_STREAM_MIC

    private fun hasCameraFgs(): Boolean =
        _layers.value.any { it.type == SourceType.CAMERA } &&
            checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun promoteForeground(withProjection: Boolean, withMic: Boolean, withCamera: Boolean = false) {
        var fgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        if (withProjection) fgsType = fgsType or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        if (withMic && Build.VERSION.SDK_INT >= 30) {
            fgsType = fgsType or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }
        if (withCamera && Build.VERSION.SDK_INT >= 34) {
            fgsType = fgsType or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        }
        if (foregroundStarted && fgsType == currentFgsType) return
        startForeground(NOTIF_ID, buildNotification(), fgsType)
        foregroundStarted = true
        currentFgsType = fgsType
    }

    private fun refreshForegroundTypeIfNeeded() {
        if (!isLive || !foregroundStarted) return
        val fc = Build.VERSION.SDK_INT >= 34 &&
            (currentFgsType and ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA) == 0
        if (!fc || !hasCameraFgs()) return
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        val hasMic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        runCatching {
            promoteForeground(
                withProjection = mediaProjection != null,
                withMic = wantsMic(_config.value) && hasMic,
                withCamera = true
            )
        }
    }

    private fun acquireLocks() {
        runCatching {
            if (wakeLock == null) {
                val pm = getSystemService(PowerManager::class.java)
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MySeng:StudioLive").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        }
        runCatching {
            if (wifiLock == null) {
                val wm = applicationContext.getSystemService(WifiManager::class.java)
                @Suppress("DEPRECATION")
                val l = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "MySeng:StudioLiveWifi")
                l.setReferenceCounted(false)
                l.acquire()
                wifiLock = l
            }
        }
    }

    private fun releaseLocks() {
        runCatching { wakeLock?.release() }
        wakeLock = null
        runCatching { wifiLock?.release() }
        wifiLock = null
    }

    private fun ensureNotifChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Studio Live", NotificationManager.IMPORTANCE_LOW)
        )
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 10, Intent(this, LiveActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this, 11, Intent(this, LiveService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentTitle(if (isLive) "LIVE · $outputState" else "MySeng Studio Live")
            .setContentText(if (isLive) "Đang phát nền · chạm để mở Studio" else "Chạm để mở bảng điều khiển Studio")
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, android.R.drawable.ic_media_pause),
                    "Dừng Live",
                    stopIntent
                ).build()
            )
            .build()
    }

    private fun updateNotification() {
        runCatching {
            getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification())
        }
    }

    private fun toast(msg: String) {
        main.post { Toast.makeText(applicationContext, msg, Toast.LENGTH_LONG).show() }
    }

    override fun onDestroy() {
        stopLive()
        stopRenderLoop()
        main.removeCallbacks(statsTick)
        main.removeCallbacks(saveRunnable)
        LiveStore.saveLayers(this, _layers.value)
        streamSources.values.forEach { it.release() }
        streamSources.clear()
        screenSources.values.forEach { it.detach() }
        screenSources.clear()
        cameraSources.values.forEach { it.release() }
        cameraSources.clear()
        audioSources.values.forEach { it.release() }
        audioSources.clear()
        releaseLocks()
        val latch = CountDownLatch(1)
        glHandler?.post {
            compositor.release()
            latch.countDown()
        }
        latch.await(1, TimeUnit.SECONDS)
        glThread?.quitSafely()
        glThread = null
        glHandler = null
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.myseng.live.START"
        const val ACTION_STOP = "com.myseng.live.STOP"
        private const val EXTRA_RC = "rc"
        private const val EXTRA_DATA = "data"
        private const val CHANNEL_ID = "myseng_live"
        private const val NOTIF_ID = 3
    }
}
