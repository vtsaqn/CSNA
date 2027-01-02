@file:OptIn(ExperimentalMaterial3Api::class)

package com.myseng.app.live

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

class LiveActivity : ComponentActivity() {
    private var liveService by mutableStateOf<LiveService?>(null)
    private var bound = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            liveService = (binder as LiveService.LocalBinder).service
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            liveService = null
        }
    }

    override fun onStart() {
        super.onStart()
        val intent = Intent(this, LiveService::class.java)
        bound = bindService(intent, connection, Context.BIND_AUTO_CREATE)
    }

    override fun onStop() {
        if (bound) {
            runCatching { unbindService(connection) }
            bound = false
        }
        super.onStop()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val dark = isSystemInDarkTheme()
            val ctx = LocalContext.current
            val colors = if (Build.VERSION.SDK_INT >= 31) {
                if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
            } else if (dark) darkColorScheme() else lightColorScheme()

            MaterialTheme(colorScheme = colors) {
                val svc = liveService
                if (svc == null) {
                    Surface(Modifier.fillMaxSize()) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator()
                        }
                    }
                } else {
                    StudioLiveScreen(
                        service = svc,
                        onBack = { finish() }
                    )
                }
            }
        }
    }
}

private data class ResPreset(val w: Int, val h: Int, val label: String)

private val RES_PRESETS = listOf(
    ResPreset(1920, 1080, "1080p ngang"),
    ResPreset(1280, 720, "720p ngang"),
    ResPreset(854, 480, "480p ngang"),
    ResPreset(640, 360, "360p nhẹ"),
    ResPreset(1080, 1920, "1080p dọc"),
    ResPreset(720, 1280, "720p dọc"),
    ResPreset(480, 854, "480p dọc")
)

private val TEXT_COLORS = listOf(
    AndroidColor.WHITE,
    0xFFFFEB3B.toInt(),
    0xFF00E5FF.toInt(),
    0xFF69F0AE.toInt(),
    0xFFFF5252.toInt(),
    0xFFFF9800.toInt(),
    AndroidColor.BLACK
)

private val BG_COLORS = listOf(
    0x00000000, // trong suốt
    0xAA000000.toInt(),
    0xEE111111.toInt(),
    0xCCD32F2F.toInt(),
    0xCC1565C0.toInt(),
    0xCC2E7D32.toInt(),
    0xCCFFFFFF.toInt()
)

private val CHROMA_KEY_COLORS = listOf(
    0xFF00FF00.toInt(), // xanh lá
    0xFF0000FF.toInt(), // xanh dương
    0xFFFF00FF.toInt(), // hồng tím
    0xFF00FFFF.toInt(), // xanh ngọc
    0xFFFF0000.toInt(), // đỏ
    0xFFFFFF00.toInt()  // vàng
)

@Composable
private fun StudioLiveScreen(
    service: LiveService,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val config by service.config.collectAsState()
    val layers by service.layers.collectAsState()
    val stats by service.stats.collectAsState()

    var tab by remember { mutableIntStateOf(0) }
    var selectedId by remember { mutableStateOf<String?>(null) }
    var showAddSheet by remember { mutableStateOf(false) }
    var editingLayer by remember { mutableStateOf<LiveLayer?>(null) }
    var pendingStreamType by remember { mutableStateOf<SourceType?>(null) }
    var pendingGoLiveWithProj by remember { mutableStateOf(false) }
    var previewExpanded by remember { mutableStateOf(false) }

    val videoEncoders = remember { LiveCodecUtil.listVideoEncoders() }
    val audioEncoders = remember { LiveCodecUtil.listAudioEncoders() }

    val micPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { }

    val projectionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        val data = res.data
        if (pendingGoLiveWithProj) {
            pendingGoLiveWithProj = false
            if (res.resultCode == android.app.Activity.RESULT_OK && data != null) {
                service.startLive(res.resultCode, data)
            } else {
                // Vẫn phát Live trên nền đen dù người dùng hủy quyền chia sẻ màn hình!
                Toast.makeText(context, "Chưa cấp màn hình — vẫn phát Live trên nền đen", Toast.LENGTH_SHORT).show()
                service.startLive(0, null)
            }
        } else if (res.resultCode == android.app.Activity.RESULT_OK && data != null) {
            service.attachMediaProjection(res.resultCode, data)
        }
    }

    val imagePickerLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            val savedPath = copyOverlayImage(context, uri)
            if (savedPath != null) {
                val layer = LiveLayer(
                    type = SourceType.IMAGE,
                    name = "Ảnh ${layers.count { it.type == SourceType.IMAGE } + 1}",
                    imagePath = savedPath,
                    x = 0.04f,
                    y = 0.04f,
                    w = 0.25f,
                    h = 0.25f,
                    fitCenter = true
                )
                service.addLayer(layer)
                selectedId = layer.id
            } else {
                Toast.makeText(context, "Không đọc được ảnh đã chọn", Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun requestMicIfNeeded() {
        val perms = mutableListOf<String>()
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            perms += Manifest.permission.RECORD_AUDIO
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            perms += Manifest.permission.POST_NOTIFICATIONS
        }
        if (perms.isNotEmpty()) micPermLauncher.launch(perms.toTypedArray())
    }

    fun requestCameraIfNeeded() {
        val perms = mutableListOf<String>()
        if (context.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            perms += Manifest.permission.CAMERA
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            perms += Manifest.permission.POST_NOTIFICATIONS
        }
        if (perms.isNotEmpty()) micPermLauncher.launch(perms.toTypedArray())
    }

    fun onToggleLive() {
        if (stats.isLive) {
            service.stopLive()
            return
        }
        requestMicIfNeeded()
        requestCameraIfNeeded()
        val needsProjection = layers.any { it.type == SourceType.SCREEN } ||
            config.audioMode == AudioSourceMode.SYSTEM
        if (needsProjection && !stats.hasMediaProjection) {
            pendingGoLiveWithProj = true
            val mgr = context.getSystemService(MediaProjectionManager::class.java)
            projectionLauncher.launch(mgr.createScreenCaptureIntent())
        } else {
            service.startLive(0, null)
        }
    }

    val selectedLayer = layers.firstOrNull { it.id == selectedId }

    BackHandler(enabled = previewExpanded) { previewExpanded = false }

    if (previewExpanded) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black)
                .systemBarsPadding()
        ) {
            PreviewCanvasArea(
                config = config,
                layers = layers,
                selectedId = selectedId,
                service = service,
                onSelect = { selectedId = it },
                onMoveResize = { updated ->
                    service.updateLayers(layers.map { if (it.id == updated.id) updated else it })
                },
                onDragEnd = {
                    service.updateLayers(layers, persistImmediately = true)
                },
                expanded = true,
                onToggleExpand = { previewExpanded = false }
            )
            Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth()) {
                StatsStrip(stats = stats, config = config)
            }
        }
    } else Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Quay lại")
                    }
                },
                title = {
                    Column {
                        Text("Studio Live", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Box(
                                Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(
                                        when {
                                            stats.isLive && (stats.rtmpConnected || stats.outputState.contains("MPEG-TS")) -> Color(0xFFFF1744)
                                            stats.isLive -> Color(0xFFFFAB00)
                                            else -> MaterialTheme.colorScheme.outline
                                        }
                                    )
                            )
                            Text(
                                text = if (stats.isLive) "LIVE · ${formatUptime(stats.uptimeSec)}" else "Xem trước",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (stats.isLive) Color(0xFFFF5252) else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                },
                actions = {
                    Button(
                        onClick = ::onToggleLive,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (stats.isLive) MaterialTheme.colorScheme.error else Color(0xFFD50000),
                            contentColor = Color.White
                        ),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                        modifier = Modifier.padding(end = 8.dp)
                    ) {
                        Text(
                            if (stats.isLive) "DỪNG" else "LIVE",
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            )
        },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = tab == 0,
                    onClick = { tab = 0 },
                    icon = { Icon(Icons.Default.List, null) },
                    label = { Text("Nguồn") }
                )
                NavigationBarItem(
                    selected = tab == 1,
                    onClick = { tab = 1 },
                    icon = { Icon(Icons.Default.PlayArrow, null) },
                    label = { Text("Âm thanh") }
                )
                NavigationBarItem(
                    selected = tab == 2,
                    onClick = { tab = 2 },
                    icon = { Icon(Icons.Default.Settings, null) },
                    label = { Text("Cài đặt") }
                )
            }
        }
    ) { pad ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(pad)
        ) {
            // --- Màn hình Preview GPU + Kéo thả trực tiếp ---
            PreviewCanvasArea(
                config = config,
                layers = layers,
                selectedId = selectedId,
                service = service,
                onSelect = { selectedId = it },
                onMoveResize = { updated ->
                    service.updateLayers(layers.map { if (it.id == updated.id) updated else it })
                },
                onDragEnd = {
                    service.updateLayers(layers, persistImmediately = true)
                },
                expanded = false,
                onToggleExpand = { previewExpanded = true }
            )

            // --- Thanh thông số ngắn ---
            StatsStrip(stats = stats, config = config)

            // --- Thanh thao tác nhanh cho lớp đang chọn ---
            if (selectedLayer != null) {
                SelectedLayerToolbar(
                    layer = selectedLayer,
                    onCenter = {
                        val upd = selectedLayer.copy(
                            x = (1f - selectedLayer.w) / 2f,
                            y = (1f - selectedLayer.h) / 2f
                        )
                        service.updateLayers(layers.map { if (it.id == upd.id) upd else it }, true)
                    },
                    onFitFull = {
                        val upd = selectedLayer.copy(x = 0f, y = 0f, w = 1f, h = 1f)
                        service.updateLayers(layers.map { if (it.id == upd.id) upd else it }, true)
                    },
                    onEdit = { editingLayer = selectedLayer },
                    onToggleLock = {
                        val upd = selectedLayer.copy(locked = !selectedLayer.locked)
                        service.updateLayers(layers.map { if (it.id == upd.id) upd else it }, true)
                    },
                    onToggleInteractive = if (selectedLayer.type == SourceType.LINK) {
                        {
                            val upd = selectedLayer.copy(linkInteractive = !selectedLayer.linkInteractive)
                            service.updateLayers(layers.map { if (it.id == upd.id) upd else it }, true)
                        }
                    } else null,
                    onDelete = {
                        service.removeLayer(selectedLayer.id)
                        selectedId = null
                    }
                )
            }

            HorizontalDivider()

            // --- Nội dung theo từng tab ---
            Box(Modifier.weight(1f).fillMaxWidth()) {
                when (tab) {
                    0 -> SourcesTab(
                        layers = layers,
                        selectedId = selectedId,
                        statuses = stats.layerStatuses,
                        onAddClick = { showAddSheet = true },
                        onAddImage = { imagePickerLauncher.launch(arrayOf("image/*")) },
                        onSelect = { selectedId = it },
                        onEdit = { editingLayer = it },
                        onReconnect = { service.reconnectLayer(it) },
                        onToggleVisible = { layer ->
                            val upd = layer.copy(visible = !layer.visible)
                            service.updateLayers(layers.map { if (it.id == upd.id) upd else it }, true)
                        },
                        onToggleLock = { layer ->
                            val upd = layer.copy(locked = !layer.locked)
                            service.updateLayers(layers.map { if (it.id == upd.id) upd else it }, true)
                        },
                        onMoveUp = { idx ->
                            // Danh sách hiển thị ngược: phần tử cuối list là lớp trên cùng
                            val listIdx = layers.lastIndex - idx
                            if (listIdx < layers.lastIndex) {
                                val m = layers.toMutableList()
                                val tmp = m[listIdx]
                                m[listIdx] = m[listIdx + 1]
                                m[listIdx + 1] = tmp
                                service.updateLayers(m, true)
                            }
                        },
                        onMoveDown = { idx ->
                            val listIdx = layers.lastIndex - idx
                            if (listIdx > 0) {
                                val m = layers.toMutableList()
                                val tmp = m[listIdx]
                                m[listIdx] = m[listIdx - 1]
                                m[listIdx - 1] = tmp
                                service.updateLayers(m, true)
                            }
                        },
                        onDelete = { layer ->
                            service.removeLayer(layer.id)
                            if (selectedId == layer.id) selectedId = null
                        },
                        onRequestScreenPerm = {
                            pendingGoLiveWithProj = false
                            val mgr = context.getSystemService(MediaProjectionManager::class.java)
                            projectionLauncher.launch(mgr.createScreenCaptureIntent())
                        }
                    )

                    1 -> AudioTab(
                        config = config,
                        layers = layers,
                        activeAudioLabel = stats.activeAudioLabel,
                        hasMicPerm = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED,
                        onRequestMic = ::requestMicIfNeeded,
                        onUpdateConfig = { service.updateConfig(it) },
                        onUpdateLayer = { upd ->
                            service.updateLayers(layers.map { if (it.id == upd.id) upd else it })
                        }
                    )

                    2 -> SettingsTab(
                        config = config,
                        isLive = stats.isLive,
                        videoEncoders = videoEncoders,
                        audioEncoders = audioEncoders,
                        onUpdateConfig = { service.updateConfig(it) }
                    )
                }
            }
        }
    }

    // --- Sheet thêm nguồn ---
    if (showAddSheet) {
        ModalBottomSheet(onDismissRequest = { showAddSheet = false }) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("Thêm nguồn / lớp phủ", style = MaterialTheme.typography.titleLarge)
                AddSourceItem("Hình ảnh / Logo", "Chèn ảnh PNG trong suốt, watermark, khung viền, ảnh nền…") {
                    showAddSheet = false
                    imagePickerLauncher.launch(arrayOf("image/*"))
                }
                AddSourceItem("Văn bản / Chữ phủ", "Thêm chữ kéo thả tự do, nền màu, bóng chữ") {
                    showAddSheet = false
                    val count = layers.count { it.type == SourceType.TEXT } + 1
                    val l = LiveLayer(
                        type = SourceType.TEXT,
                        name = "Chữ $count",
                        text = "MySeng LIVE",
                        textSizeSp = 40f,
                        textColor = AndroidColor.WHITE,
                        bgColor = 0xAA000000.toInt(),
                        x = 0.25f, y = 0.42f, w = 0.5f, h = 0.16f,
                        fitCenter = true
                    )
                    service.addLayer(l)
                    selectedId = l.id
                    editingLayer = l
                }
                AddSourceItem("Chia sẻ màn hình", "Ghi màn hình thiết bị (VirtualDisplay GPU)") {
                    showAddSheet = false
                    val l = LiveLayer(
                        type = SourceType.SCREEN,
                        name = "Màn hình",
                        x = 0f, y = 0f, w = 1f, h = 1f,
                        fitCenter = true
                    )
                    service.addLayer(l)
                    selectedId = l.id
                    if (!stats.hasMediaProjection) {
                        pendingGoLiveWithProj = false
                        val mgr = context.getSystemService(MediaProjectionManager::class.java)
                        projectionLauncher.launch(mgr.createScreenCaptureIntent())
                    }
                }
                AddSourceItem("Camera (trước / sau)", "Camera2 phát trực tiếp vào bố cục, zero-copy") {
                    showAddSheet = false
                    requestCameraIfNeeded()
                    val hasVideo = layers.any { it.type.isVideoStream }
                    val l = LiveLayer(
                        type = SourceType.CAMERA,
                        name = "Camera sau",
                        cameraFacing = 0,
                        x = if (hasVideo) 0.55f else 0f,
                        y = if (hasVideo) 0.55f else 0f,
                        w = if (hasVideo) 0.42f else 1f,
                        h = if (hasVideo) 0.42f else 1f,
                        fitCenter = true
                    )
                    service.addLayer(l)
                    selectedId = l.id
                }
                AddSourceItem("Liên kết (trang web)", "Lớp phủ hiển thị trang web, ví dụ sanq.fun; có thể phóng to và bật/tắt thao tác trên trang") {
                    showAddSheet = false
                    pendingStreamType = SourceType.LINK
                }
                AddSourceItem("Luồng RTSP", "Camera IP, OBS RTSP, MediaMTX (rtsp://…)") {
                    showAddSheet = false
                    pendingStreamType = SourceType.RTSP
                }
                AddSourceItem("Luồng HLS (.m3u8)", "Luồng HTTP Live Streaming") {
                    showAddSheet = false
                    pendingStreamType = SourceType.HLS
                }
                AddSourceItem("Luồng MPEG-TS (.ts)", "Luồng http://IP:PORT/live.ts hoặc UDP/HTTP") {
                    showAddSheet = false
                    pendingStreamType = SourceType.MPEG_TS
                }
                AddSourceItem("Nhạc nền (URL MP3, ...)", "Phát nhạc nền từ link, tự lặp lại, trộn vào livestream") {
                    showAddSheet = false
                    pendingStreamType = SourceType.AUDIO_URL
                }
            }
        }
    }

    // --- Dialog thêm nhanh URL luồng ---
    pendingStreamType?.let { sType ->
        AddStreamUrlDialog(
            type = sType,
            onDismiss = { pendingStreamType = null },
            onAdd = { name, url ->
                pendingStreamType = null
                val hasVideo = layers.any { it.type.isVideoStream }
                val isAudioUrl = sType == SourceType.AUDIO_URL
                val isLink = sType == SourceType.LINK
                val l = LiveLayer(
                    type = sType,
                    name = name.ifBlank {
                        when {
                            isAudioUrl -> "Nhạc nền"
                            isLink -> "Trang web"
                            else -> sType.label
                        }
                    },
                    url = if (isLink) normalizeLinkUrl(url) else url.trim(),
                    x = if (isAudioUrl) 0f else if (isLink) 0f else if (hasVideo) 0.55f else 0f,
                    y = if (isAudioUrl) 0f else if (isLink) 0f else if (hasVideo) 0.55f else 0f,
                    w = if (isAudioUrl) 0.1f else if (isLink) 1f else if (hasVideo) 0.42f else 1f,
                    h = if (isAudioUrl) 0.1f else if (isLink) 1f else if (hasVideo) 0.42f else 1f,
                    fitCenter = true
                )
                service.addLayer(l)
                if (!isAudioUrl) selectedId = l.id
            }
        )
    }

    // --- Dialog chỉnh sửa lớp ---
    editingLayer?.let { layer ->
        EditLayerDialog(
            initial = layer,
            config = config,
            onDismiss = { editingLayer = null },
            onSave = { updated ->
                val cleaned = if (updated.type == SourceType.LINK) {
                    updated.copy(url = normalizeLinkUrl(updated.url))
                } else updated
                val bumped = cleaned.bump()
                service.updateLayers(layers.map { if (it.id == bumped.id) bumped else it }, true)
                editingLayer = null
            }
        )
    }
}

@Composable
private fun PreviewCanvasArea(
    config: LiveConfig,
    layers: List<LiveLayer>,
    selectedId: String?,
    service: LiveService,
    onSelect: (String?) -> Unit,
    onMoveResize: (LiveLayer) -> Unit,
    onDragEnd: () -> Unit,
    expanded: Boolean = false,
    onToggleExpand: () -> Unit = {}
) {
    val ratio = config.aspectRatio().coerceIn(0.45f, 2.3f)
    if (expanded) {
        BoxWithConstraints(
            Modifier
                .fillMaxSize()
                .background(Color.Black)
                .padding(4.dp),
            contentAlignment = Alignment.Center
        ) {
            val availW = maxWidth
            val availH = maxHeight
            val wide = availW > availH * ratio
            val boxW = if (wide) availH * ratio else availW
            val boxH = if (wide) availH else availW / ratio
            PreviewCanvasBody(
                config = config,
                layers = layers,
                selectedId = selectedId,
                service = service,
                onSelect = onSelect,
                onMoveResize = onMoveResize,
                onDragEnd = onDragEnd,
                expanded = true,
                onToggleExpand = onToggleExpand,
                modifier = Modifier
                    .size(boxW, boxH)
                    .background(Color.Black)
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant)
            )
        }
    } else {
        Box(
            Modifier
                .fillMaxWidth()
                .background(Color.Black)
                .padding(vertical = 4.dp),
            contentAlignment = Alignment.Center
        ) {
            val maxPreviewHeight = if (ratio < 1f) 290.dp else 220.dp
            PreviewCanvasBody(
                config = config,
                layers = layers,
                selectedId = selectedId,
                service = service,
                onSelect = onSelect,
                onMoveResize = onMoveResize,
                onDragEnd = onDragEnd,
                expanded = false,
                onToggleExpand = onToggleExpand,
                modifier = Modifier
                    .heightIn(max = maxPreviewHeight)
                    .aspectRatio(ratio)
                    .background(Color.Black)
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant)
            )
        }
    }
}

@Composable
private fun PreviewCanvasBody(
    config: LiveConfig,
    layers: List<LiveLayer>,
    selectedId: String?,
    service: LiveService,
    onSelect: (String?) -> Unit,
    onMoveResize: (LiveLayer) -> Unit,
    onDragEnd: () -> Unit,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    modifier: Modifier = Modifier
) {
    val latestLayers by rememberUpdatedState(layers)
    val latestSelectedId by rememberUpdatedState(selectedId)
    val latestOnMoveResize by rememberUpdatedState(onMoveResize)
    val latestOnDragEnd by rememberUpdatedState(onDragEnd)
    val latestOnSelect by rememberUpdatedState(onSelect)
    val latestOnToggleExpand by rememberUpdatedState(onToggleExpand)
    val previewToken = remember { longArrayOf(0L) }

    BoxWithConstraints(
        modifier
            .background(Color.Black)
            .clipToBounds()
    ) {
        val canvasW = constraints.maxWidth.toFloat().coerceAtLeast(1f)
        val canvasH = constraints.maxHeight.toFloat().coerceAtLeast(1f)
        val density = LocalDensity.current

        // Mặt vẽ GPU thực từ LiveGlCompositor
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                SurfaceView(ctx).apply {
                    holder.addCallback(object : SurfaceHolder.Callback {
                        override fun surfaceCreated(holder: SurfaceHolder) {
                            previewToken[0] = service.attachPreviewSurface(holder.surface, width, height)
                        }

                        override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) {
                            previewToken[0] = service.attachPreviewSurface(holder.surface, w, h)
                        }

                        override fun surfaceDestroyed(holder: SurfaceHolder) {
                            service.detachPreviewSurface(previewToken[0])
                            previewToken[0] = 0L
                        }
                    })
                }
            }
        )

        // Lớp liên kết KHÔNG cho thao tác: nằm dưới lớp chạm chọn/kéo thả để chạm vào sẽ chọn/kéo lớp.
        layers.forEach { layer ->
            if (layer.type == SourceType.LINK && layer.visible && !layer.linkInteractive &&
                normalizeLinkUrl(layer.url).isNotBlank()
            ) {
                val leftPx = (layer.x * canvasW).roundToInt()
                val topPx = (layer.y * canvasH).roundToInt()
                val wDp = with(density) { (layer.w * canvasW).coerceAtLeast(16f).toDp() }
                val hDp = with(density) { (layer.h * canvasH).coerceAtLeast(16f).toDp() }
                LinkLayerWebView(
                    layer = layer,
                    service = service,
                    canvasW = canvasW,
                    canvasH = canvasH,
                    isInteractive = false,
                    modifier = Modifier
                        .offset { IntOffset(leftPx, topPx) }
                        .size(wDp, hDp)
                )
            }
        }

        // Lớp chạm chọn / kéo thả / thay đổi kích thước (trong suốt)
        Box(
            Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    detectTapGestures { offset ->
                        val nx = offset.x / canvasW
                        val ny = offset.y / canvasH
                        val hit = latestLayers.lastOrNull {
                            it.type != SourceType.AUDIO_URL && it.visible &&
                                nx in it.x..(it.x + it.w) && ny in it.y..(it.y + it.h)
                        }
                        latestOnSelect(hit?.id)
                    }
                }
                .pointerInput(Unit) {
                    var dragTargetId: String? = null
                    detectDragGestures(
                        onDragStart = { start ->
                            val nx = start.x / canvasW
                            val ny = start.y / canvasH
                            val currentSel = latestLayers.firstOrNull { it.id == latestSelectedId }
                            val target = if (currentSel != null && currentSel.type != SourceType.AUDIO_URL &&
                                currentSel.visible && !currentSel.locked &&
                                nx in currentSel.x..(currentSel.x + currentSel.w) &&
                                ny in currentSel.y..(currentSel.y + currentSel.h)
                            ) {
                                currentSel
                            } else {
                                latestLayers.lastOrNull {
                                    it.type != SourceType.AUDIO_URL && it.visible && !it.locked &&
                                        nx in it.x..(it.x + it.w) && ny in it.y..(it.y + it.h)
                                }
                            }
                            dragTargetId = target?.id
                            if (target != null) latestOnSelect(target.id)
                        },
                        onDrag = { change, dragAmount ->
                            val id = dragTargetId ?: return@detectDragGestures
                            val layer = latestLayers.firstOrNull { it.id == id } ?: return@detectDragGestures
                            if (layer.locked) return@detectDragGestures
                            change.consume()
                            val dx = dragAmount.x / canvasW
                            val dy = dragAmount.y / canvasH
                            latestOnMoveResize(
                                layer.copy(
                                    x = (layer.x + dx).coerceIn(-0.8f, 0.96f),
                                    y = (layer.y + dy).coerceIn(-0.8f, 0.96f)
                                )
                            )
                        },
                        onDragEnd = {
                            dragTargetId = null
                            latestOnDragEnd()
                        },
                        onDragCancel = {
                            dragTargetId = null
                        }
                    )
                }
        )

        // Lớp liên kết ĐƯỢC phép thao tác: nằm trên lớp chạm để WebView nhận trực tiếp cuộn/bấm.
        layers.forEach { layer ->
            if (layer.type == SourceType.LINK && layer.visible && layer.linkInteractive &&
                normalizeLinkUrl(layer.url).isNotBlank()
            ) {
                val leftPx = (layer.x * canvasW).roundToInt()
                val topPx = (layer.y * canvasH).roundToInt()
                val wDp = with(density) { (layer.w * canvasW).coerceAtLeast(16f).toDp() }
                val hDp = with(density) { (layer.h * canvasH).coerceAtLeast(16f).toDp() }
                LinkLayerWebView(
                    layer = layer,
                    service = service,
                    canvasW = canvasW,
                    canvasH = canvasH,
                    isInteractive = true,
                    modifier = Modifier
                        .offset { IntOffset(leftPx, topPx) }
                        .size(wDp, hDp)
                )
            }
        }

        // Khung chọn, tay nắm, gợi ý và nút phóng to
        Box(Modifier.fillMaxSize()) {
            if (layers.none { it.visible && it.type != SourceType.AUDIO_URL }) {
                Text(
                    "Nền đen · Thêm nguồn ở bên dưới",
                    color = Color(0x88FFFFFF),
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.align(Alignment.Center)
                )
            }

            // Khung chọn + tay nắm thay đổi kích thước cho lớp đang chọn
            val sel = layers.firstOrNull { it.id == selectedId && it.visible && it.type != SourceType.AUDIO_URL }
            if (sel != null) {
                val leftPx = (sel.x * canvasW).roundToInt()
                val topPx = (sel.y * canvasH).roundToInt()
                val widthDp = with(density) { (sel.w * canvasW).coerceAtLeast(16f).toDp() }
                val heightDp = with(density) { (sel.h * canvasH).coerceAtLeast(16f).toDp() }
                val accent = if (sel.locked) Color(0xFFFFAB00) else MaterialTheme.colorScheme.primary

                Box(
                    Modifier
                        .offset { IntOffset(leftPx, topPx) }
                        .size(widthDp, heightDp)
                        .border(2.dp, accent, RoundedCornerShape(2.dp))
                ) {
                    Text(
                        "${sel.name} ${(sel.x * 100).roundToInt()}%,${(sel.y * 100).roundToInt()}%" +
                            if (sel.type == SourceType.LINK) (if (sel.linkInteractive) " · Thao tác" else " · Khóa chạm") else "",
                        color = Color.White,
                        fontSize = 10.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .background(accent.copy(alpha = 0.85f), RoundedCornerShape(bottomEnd = 4.dp))
                            .padding(horizontal = 4.dp, vertical = 1.dp)
                    )
                    if (!sel.locked) {
                        Box(
                            Modifier
                                .align(Alignment.BottomEnd)
                                .offset(x = 8.dp, y = 8.dp)
                                .size(24.dp)
                                .clip(CircleShape)
                                .background(accent)
                                .border(2.dp, Color.White, CircleShape)
                                .pointerInput(sel.id) {
                                    detectDragGestures(
                                        onDrag = { change, amount ->
                                            change.consume()
                                            val cur = latestLayers.firstOrNull { it.id == sel.id }
                                                ?: return@detectDragGestures
                                            val nw = (cur.w + amount.x / canvasW).coerceIn(0.08f, 1.8f)
                                            val nh = (cur.h + amount.y / canvasH).coerceIn(0.06f, 1.8f)
                                            latestOnMoveResize(cur.copy(w = nw, h = nh))
                                        },
                                        onDragEnd = { latestOnDragEnd() }
                                    )
                                }
                        )
                    }
                }
            }

            // Nút phóng to / thu nhỏ preview
            Box(
                Modifier
                    .align(Alignment.TopEnd)
                    .padding(6.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(Color(0x99000000))
                    .clickable { latestOnToggleExpand() }
                    .padding(horizontal = 8.dp, vertical = 4.dp)
            ) {
                Text(
                    if (expanded) "Thu nhỏ" else "Phóng to",
                    color = Color.White,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium
                )
            }
        }
    }
}

private class LinkOverlayWebView(context: Context) : WebView(context) {
    var interactive: Boolean = false
    var desiredZoom: Float = 1f
    var appliedZoom: Float = -1f

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (!interactive) return false
        return super.dispatchTouchEvent(event)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!interactive) return false
        return super.onTouchEvent(event)
    }

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        if (!interactive) return false
        return super.onInterceptTouchEvent(event)
    }
}

private fun applyLinkZoom(view: WebView, zoom: Float) {
    val z = zoom.coerceIn(0.5f, 3f)
    runCatching {
        view.evaluateJavascript(
            "(function(){try{var e=document.documentElement;if(e){e.style.zoom='$z';}}catch(err){}})()",
            null
        )
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun LinkLayerWebView(
    layer: LiveLayer,
    service: LiveService,
    canvasW: Float,
    canvasH: Float,
    isInteractive: Boolean,
    modifier: Modifier = Modifier
) {
    val normUrl = remember(layer.url) { normalizeLinkUrl(layer.url) }
    var webView by remember { mutableStateOf<LinkOverlayWebView?>(null) }
    val latestLayer by rememberUpdatedState(layer)
    if (normUrl.isBlank()) return

    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            LinkOverlayWebView(ctx).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.databaseEnabled = true
                settings.loadWithOverviewMode = true
                settings.useWideViewPort = true
                settings.mediaPlaybackRequiresUserGesture = false
                settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                // Lớp software để có thể vẽ WebView ra Bitmap gửi vào bộ ghép GPU.
                setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                setBackgroundColor(AndroidColor.WHITE)
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean = false
                    override fun onPageFinished(view: WebView?, url: String?) {
                        val wv = view as? LinkOverlayWebView ?: return
                        wv.appliedZoom = wv.desiredZoom
                        applyLinkZoom(wv, wv.desiredZoom)
                    }
                }
                webChromeClient = WebChromeClient()
                interactive = isInteractive
                desiredZoom = layer.linkZoom.coerceIn(0.5f, 3f)
                tag = normUrl
                loadUrl(normUrl)
                webView = this
            }
        },
        update = { view ->
            view.interactive = isInteractive
            // Khi có Chroma key hoặc Crop, preview lấy hình đã xử lý từ bộ ghép GPU
            // (WebView vẫn được giữ để chụp và nhận thao tác, nhưng ẩn khỏi preview).
            val hasVisualFx = layer.chromaKeyEnabled ||
                layer.cropX > 0.001f || layer.cropY > 0.001f ||
                layer.cropW < 0.999f || layer.cropH < 0.999f
            view.alpha = if (hasVisualFx) 0.001f else layer.opacity.coerceIn(0f, 1f)
            val wantZoom = layer.linkZoom.coerceIn(0.5f, 3f)
            view.desiredZoom = wantZoom
            if (view.appliedZoom != wantZoom) {
                view.appliedZoom = wantZoom
                applyLinkZoom(view, wantZoom)
            }
            if (view.tag != normUrl) {
                view.tag = normUrl
                view.appliedZoom = -1f
                view.loadUrl(normUrl)
            }
        },
        onRelease = { view ->
            if (webView === view) webView = null
            runCatching {
                view.stopLoading()
                view.loadUrl("about:blank")
                view.destroy()
            }
        }
    )

    val wv = webView
    LaunchedEffect(wv, normUrl) {
        val view = wv ?: return@LaunchedEffect
        while (true) {
            val vw = view.width
            val vh = view.height
            if (vw > 0 && vh > 0) {
                val curLayer = latestLayer
                val cfg = service.config.value
                val st = service.stats.value
                val outW = if (st.isLive && st.actualWidth > 0) st.actualWidth else cfg.width
                val outH = if (st.isLive && st.actualHeight > 0) st.actualHeight else cfg.height
                var bmpW = (curLayer.w * outW).roundToInt().coerceIn(64, 1280)
                var bmpH = (curLayer.h * outH).roundToInt().coerceIn(64, 1280)
                val aspect = vw.toFloat() / vh.toFloat()
                if (bmpW.toFloat() / bmpH.toFloat() > aspect) {
                    bmpW = (bmpH * aspect).roundToInt().coerceAtLeast(64)
                } else {
                    bmpH = (bmpW / aspect).roundToInt().coerceAtLeast(64)
                }
                if (bmpW > 1280 || bmpH > 1280) {
                    val k = 1280f / maxOf(bmpW, bmpH)
                    bmpW = (bmpW * k).roundToInt().coerceAtLeast(64)
                    bmpH = (bmpH * k).roundToInt().coerceAtLeast(64)
                }
                val bmp = Bitmap.createBitmap(bmpW, bmpH, Bitmap.Config.ARGB_8888)
                val c = Canvas(bmp)
                c.scale(bmpW / vw.toFloat(), bmpH / vh.toFloat())
                val ok = runCatching { view.draw(c) }.isSuccess
                if (ok) {
                    service.submitLinkFrame(curLayer.id, bmp)
                } else {
                    runCatching { bmp.recycle() }
                }
            }
            delay(130L)
        }
    }
}

@Composable
private fun StatsStrip(stats: LiveStats, config: LiveConfig) {
    Surface(
        tonalElevation = 1.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    stats.outputState,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                val dispW = if (stats.actualWidth > 0) stats.actualWidth else config.width
                val dispH = if (stats.actualHeight > 0) stats.actualHeight else config.height
                Text(
                    "${dispW}×${dispH} · ${"%.0f".format(Locale.US, stats.actualFps)}fps · ${stats.bitrateKbps}k" +
                        if (stats.tsClients > 0) " · ${stats.tsClients} TS" else "",
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (!stats.lastError.isNullOrBlank() && stats.isLive) {
                Text(
                    stats.lastError,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun SelectedLayerToolbar(
    layer: LiveLayer,
    onCenter: () -> Unit,
    onFitFull: () -> Unit,
    onEdit: () -> Unit,
    onToggleLock: () -> Unit,
    onToggleInteractive: (() -> Unit)?,
    onDelete: () -> Unit
) {
    Row(
        Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 10.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        AssistChip(onClick = onEdit, label = { Text("Sửa") }, leadingIcon = {
            Icon(Icons.Default.Edit, null, Modifier.size(16.dp))
        })
        AssistChip(onClick = onCenter, label = { Text("Giữa") })
        AssistChip(onClick = onFitFull, label = { Text("Toàn màn") })
        if (layer.type == SourceType.LINK && onToggleInteractive != null) {
            FilterChip(
                selected = layer.linkInteractive,
                onClick = onToggleInteractive,
                label = {
                    Text(
                        if (layer.linkInteractive) "Thao tác trang: Bật" else "Thao tác trang: Tắt",
                        fontSize = 12.sp
                    )
                }
            )
        }
        AssistChip(onClick = onToggleLock, label = { Text(if (layer.locked) "Mở khóa" else "Khóa") }, leadingIcon = {
            Icon(Icons.Default.Lock, null, Modifier.size(16.dp))
        })
        AssistChip(onClick = onDelete, label = { Text("Xóa") }, leadingIcon = {
            Icon(Icons.Default.Delete, null, Modifier.size(16.dp))
        })
    }
}

@Composable
private fun SourcesTab(
    layers: List<LiveLayer>,
    selectedId: String?,
    statuses: Map<String, SourceStatus>,
    onAddClick: () -> Unit,
    onAddImage: () -> Unit,
    onSelect: (String) -> Unit,
    onEdit: (LiveLayer) -> Unit,
    onReconnect: (String) -> Unit,
    onToggleVisible: (LiveLayer) -> Unit,
    onToggleLock: (LiveLayer) -> Unit,
    onMoveUp: (Int) -> Unit,
    onMoveDown: (Int) -> Unit,
    onDelete: (LiveLayer) -> Unit,
    onRequestScreenPerm: () -> Unit
) {
    val displayLayers = layers.asReversed() // trên cùng hiển thị trước giống OBS
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            FilledTonalButton(onClick = onAddClick, modifier = Modifier.weight(1f)) {
                Icon(Icons.Default.Add, null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Thêm nguồn / lớp phủ", maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            OutlinedButton(onClick = onAddImage) {
                Icon(Icons.Default.Add, null, Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("Ảnh")
            }
        }
        if (layers.any { it.type == SourceType.SCREEN && statuses[it.id] != SourceStatus.ONLINE }) {
            OutlinedButton(
                onClick = onRequestScreenPerm,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 6.dp)
            ) {
                Icon(Icons.Default.Share, null, Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("Cấp quyền chia sẻ màn hình")
            }
        }

        if (displayLayers.isEmpty()) {
            Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                Text(
                    "Chưa có nguồn nào.\nBạn vẫn có thể bấm LIVE ngay (phát nền đen), hoặc thêm màn hình, camera, RTSP, HLS, live.ts, nhạc nền, liên kết trang web, chữ và ảnh.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                itemsIndexed(displayLayers, key = { _, item -> item.id }) { idx, layer ->
                    val hasStatus = layer.type.isVideoStream || layer.type == SourceType.AUDIO_URL
                    val status = if (hasStatus) statuses[layer.id] ?: SourceStatus.IDLE else null
                    val selected = layer.id == selectedId
                    OutlinedCard(
                        onClick = { onSelect(layer.id) },
                        modifier = Modifier.fillMaxWidth(),
                        border = if (selected) BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary)
                        else CardDefaults.outlinedCardBorder(),
                        colors = CardDefaults.outlinedCardColors(
                            containerColor = if (selected) MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.4f)
                            else MaterialTheme.colorScheme.surfaceContainerLow
                        )
                    ) {
                        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        if (status != null) {
                                            Box(
                                                Modifier
                                                    .size(8.dp)
                                                    .clip(CircleShape)
                                                    .background(
                                                        when (status) {
                                                            SourceStatus.ONLINE -> Color(0xFF00C853)
                                                            SourceStatus.CONNECTING -> Color(0xFFFFAB00)
                                                            SourceStatus.ERROR -> Color(0xFFFF5252)
                                                            else -> Color(0xFF9E9E9E)
                                                        }
                                                    )
                                            )
                                        }
                                        Text(
                                            layer.name,
                                            style = MaterialTheme.typography.titleSmall,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    val sub = when (layer.type) {
                                        SourceType.TEXT -> "\"${layer.text.replace('\n', ' ')}\""
                                        SourceType.RTSP, SourceType.HLS, SourceType.MPEG_TS ->
                                            "${layer.type.label} · ${status?.label ?: ""} · ${layer.url}"
                                        SourceType.SCREEN -> "Màn hình · ${status?.label ?: ""}"
                                        SourceType.CAMERA -> "Camera ${if (layer.cameraFacing == 1) "trước" else "sau"} · ${status?.label ?: ""}"
                                        SourceType.AUDIO_URL -> "Nhạc nền · ${status?.label ?: ""} · ${layer.url}"
                                        SourceType.IMAGE -> "Ảnh lớp phủ"
                                        SourceType.LINK ->
                                            "Liên kết · ${if (layer.linkInteractive) "Thao tác: Bật" else "Thao tác: Tắt"} · ${layer.url}"
                                    }
                                    Text(
                                        sub,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                FilterChip(
                                    selected = layer.visible,
                                    onClick = { onToggleVisible(layer) },
                                    label = { Text(if (layer.visible) "Hiện" else "Ẩn", fontSize = 11.sp) }
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                if (layer.type in setOf(SourceType.RTSP, SourceType.HLS, SourceType.MPEG_TS, SourceType.CAMERA, SourceType.AUDIO_URL)) {
                                    IconButton(onClick = { onReconnect(layer.id) }, modifier = Modifier.size(34.dp)) {
                                        Icon(Icons.Default.Refresh, "Kết nối lại", Modifier.size(18.dp))
                                    }
                                }
                                IconButton(
                                    onClick = { onMoveUp(idx) },
                                    enabled = idx > 0,
                                    modifier = Modifier.size(34.dp)
                                ) {
                                    Icon(Icons.Default.KeyboardArrowUp, "Lên trên", Modifier.size(20.dp))
                                }
                                IconButton(
                                    onClick = { onMoveDown(idx) },
                                    enabled = idx < displayLayers.lastIndex,
                                    modifier = Modifier.size(34.dp)
                                ) {
                                    Icon(Icons.Default.KeyboardArrowDown, "Xuống dưới", Modifier.size(20.dp))
                                }
                                IconButton(onClick = { onToggleLock(layer) }, modifier = Modifier.size(34.dp)) {
                                    Icon(
                                        Icons.Default.Lock,
                                        "Khóa",
                                        Modifier.size(17.dp),
                                        tint = if (layer.locked) MaterialTheme.colorScheme.primary
                                        else MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                IconButton(onClick = { onEdit(layer) }, modifier = Modifier.size(34.dp)) {
                                    Icon(Icons.Default.Edit, "Sửa", Modifier.size(18.dp))
                                }
                                IconButton(onClick = { onDelete(layer) }, modifier = Modifier.size(34.dp)) {
                                    Icon(Icons.Default.Delete, "Xóa", Modifier.size(18.dp))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AudioTab(
    config: LiveConfig,
    layers: List<LiveLayer>,
    activeAudioLabel: String,
    hasMicPerm: Boolean,
    onRequestMic: () -> Unit,
    onUpdateConfig: (LiveConfig) -> Unit,
    onUpdateLayer: (LiveLayer) -> Unit
) {
    val streamLayers = layers.filter { it.type in setOf(SourceType.RTSP, SourceType.HLS, SourceType.MPEG_TS) }
    val bgLayers = layers.filter { it.type == SourceType.AUDIO_URL }
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (!hasMicPerm && (config.audioMode == AudioSourceMode.MIC ||
                config.audioMode == AudioSourceMode.SYSTEM ||
                config.audioMode == AudioSourceMode.MIX_STREAM_MIC)
        ) {
            Card(colors = CardDefaults.cardColors(MaterialTheme.colorScheme.errorContainer)) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Warning, null)
                    Spacer(Modifier.width(8.dp))
                    Text("Chưa có quyền ghi âm", Modifier.weight(1f))
                    Button(onClick = onRequestMic) { Text("Cấp quyền") }
                }
            }
        }

        Text("Nguồn âm thanh chính", style = MaterialTheme.typography.titleSmall)
        FlowRowChips(
            items = AudioSourceMode.entries,
            selected = config.audioMode,
            label = { it.label },
            onSelect = { onUpdateConfig(config.copy(audioMode = it)) }
        )

        if (activeAudioLabel.isNotBlank()) {
            Text(
                "Đang hoạt động: $activeAudioLabel",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary
            )
        }

        if (config.audioMode == AudioSourceMode.STREAM || config.audioMode == AudioSourceMode.MIX_STREAM_MIC) {
            Text("Chọn luồng lấy tiếng", style = MaterialTheme.typography.titleSmall)
            if (streamLayers.isEmpty()) {
                Text(
                    "Chưa có luồng RTSP/HLS/TS nào. Khi không có nguồn, app sẽ tự phát im lặng để giữ luồng live.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                Row(
                    Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilterChip(
                        selected = config.audioSourceLayerId.isBlank(),
                        onClick = { onUpdateConfig(config.copy(audioSourceLayerId = "")) },
                        label = { Text("Tự động (luồng đang live)") }
                    )
                    streamLayers.forEach { l ->
                        FilterChip(
                            selected = config.audioSourceLayerId == l.id,
                            onClick = { onUpdateConfig(config.copy(audioSourceLayerId = l.id)) },
                            label = { Text(l.name) }
                        )
                    }
                }
            }

            VolumeSlider("Âm lượng luồng", config.streamVolume) {
                onUpdateConfig(config.copy(streamVolume = it))
            }

            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.weight(1f)) {
                    Text("Nghe thử tiếng luồng qua loa", style = MaterialTheme.typography.bodyMedium)
                    Text("Nên tắt khi bật Micro để tránh vọng tiếng", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(
                    checked = config.monitorStreamAudio,
                    onCheckedChange = { onUpdateConfig(config.copy(monitorStreamAudio = it)) }
                )
            }
        }

        if (config.audioMode == AudioSourceMode.MIC ||
            config.audioMode == AudioSourceMode.MIX_STREAM_MIC ||
            config.audioMode == AudioSourceMode.SYSTEM
        ) {
            val label = if (config.audioMode == AudioSourceMode.SYSTEM) "Âm lượng hệ thống" else "Âm lượng Micro"
            val value = if (config.audioMode == AudioSourceMode.SYSTEM) config.streamVolume else config.micVolume
            VolumeSlider(label, value) { v ->
                if (config.audioMode == AudioSourceMode.SYSTEM) {
                    onUpdateConfig(config.copy(streamVolume = v))
                } else {
                    onUpdateConfig(config.copy(micVolume = v))
                }
            }
        }

        HorizontalDivider()
        Text("Nhạc nền (URL)", style = MaterialTheme.typography.titleMedium)
        if (bgLayers.isEmpty()) {
            Text(
                "Chưa có nhạc nền. Vào tab Nguồn → Nhạc nền (URL MP3, ...) để thêm link.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            if (config.audioMode == AudioSourceMode.NONE) {
                Text(
                    "Đang Tắt tiếng — chọn \"Nhạc nền\" hoặc chế độ khác để phát nhạc nền.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
            bgLayers.forEach { l ->
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.weight(1f)) {
                        Text(l.name, style = MaterialTheme.typography.bodyMedium)
                        Text(l.url, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Switch(
                        checked = l.audioEnabled,
                        onCheckedChange = { onUpdateLayer(l.copy(audioEnabled = it)) }
                    )
                }
                VolumeSlider("Âm lượng ${l.name}", l.audioVolume) { v ->
                    onUpdateLayer(l.copy(audioVolume = v))
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.weight(1f)) {
                    Text("Nghe thử nhạc nền qua loa", style = MaterialTheme.typography.bodyMedium)
                    Text("Nên tắt khi bật Micro để tránh vọng tiếng", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(
                    checked = config.monitorBackgroundAudio,
                    onCheckedChange = { onUpdateConfig(config.copy(monitorBackgroundAudio = it)) }
                )
            }
        }
    }
}

@Composable
private fun VolumeSlider(label: String, value: Float, onChange: (Float) -> Unit) {
    Column {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, style = MaterialTheme.typography.bodyMedium)
            Text("${(value * 100).roundToInt()}%", style = MaterialTheme.typography.labelMedium)
        }
        Slider(value = value, onValueChange = onChange, valueRange = 0f..2f)
    }
}

@Composable
private fun SettingsTab(
    config: LiveConfig,
    isLive: Boolean,
    videoEncoders: List<CodecOption>,
    audioEncoders: List<CodecOption>,
    onUpdateConfig: (LiveConfig) -> Unit
) {
    val clipboard = LocalClipboardManager.current
    var showKey by remember { mutableStateOf(false) }
    val localIps = remember { LiveTsServer.localIpv4Addresses() }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (isLive) {
            Card(colors = CardDefaults.cardColors(MaterialTheme.colorScheme.secondaryContainer)) {
                Text(
                    "Đang LIVE: thay đổi độ phân giải, FPS, bitrate, codec, URL sẽ áp dụng ở lần phát tiếp theo.",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(10.dp)
                )
            }
        }

        Text("Đầu ra phát luồng", style = MaterialTheme.typography.titleMedium)
        FlowRowChips(
            items = OutputMode.entries,
            selected = config.outputMode,
            label = { it.label },
            onSelect = { onUpdateConfig(config.copy(outputMode = it)) }
        )

        if (config.outputMode == OutputMode.RTMP || config.outputMode == OutputMode.BOTH) {
            OutlinedTextField(
                value = config.rtmpUrl,
                onValueChange = { onUpdateConfig(config.copy(rtmpUrl = it)) },
                label = { Text("RTMP URL") },
                placeholder = { Text("rtmp://a.rtmp.youtube.com/live2") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = config.rtmpKey,
                onValueChange = { onUpdateConfig(config.copy(rtmpKey = it)) },
                label = { Text("Stream Key (tùy chọn nếu đã ghép vào URL)") },
                singleLine = true,
                visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    TextButton(onClick = { showKey = !showKey }) {
                        Text(if (showKey) "Ẩn" else "Hiện")
                    }
                },
                modifier = Modifier.fillMaxWidth()
            )
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Text("Tự kết nối lại RTMP khi rớt mạng", Modifier.weight(1f))
                Switch(
                    checked = config.autoReconnect,
                    onCheckedChange = { onUpdateConfig(config.copy(autoReconnect = it)) }
                )
            }
        }

        if (config.outputMode == OutputMode.TS_SERVER || config.outputMode == OutputMode.BOTH) {
            OutlinedTextField(
                value = config.tsPort.toString(),
                onValueChange = { txt ->
                    txt.filter(Char::isDigit).toIntOrNull()?.let { p ->
                        onUpdateConfig(config.copy(tsPort = p.coerceIn(1, 65535)))
                    }
                },
                label = { Text("Cổng HTTP MPEG-TS") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            val ip = localIps.firstOrNull() ?: "IP_MAY"
            val tsUrl = "http://$ip:${config.tsPort}/live.ts"
            OutlinedCard(
                onClick = { clipboard.setText(AnnotatedString(tsUrl)) },
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Địa chỉ LAN (chạm để sao chép)", style = MaterialTheme.typography.labelSmall)
                        Text(tsUrl, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                    }
                    Text("Copy", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                }
            }

            // Thanh chỉnh chế độ trễ MPEG-TS
            val latProfile = TsLatency.get(config.tsLatencyLevel)
            Column {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Chế độ trễ (.ts)", style = MaterialTheme.typography.labelLarge)
                    Text(latProfile.label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                }
                Slider(
                    value = config.tsLatencyLevel.toFloat(),
                    onValueChange = { v ->
                        val lvl = v.roundToInt().coerceIn(0, TsLatency.PROFILES.lastIndex)
                        if (lvl != config.tsLatencyLevel) {
                            onUpdateConfig(config.copy(tsLatencyLevel = lvl))
                        }
                    },
                    valueRange = 0f..TsLatency.PROFILES.lastIndex.toFloat(),
                    steps = TsLatency.PROFILES.lastIndex - 1
                )
                Text(
                    latProfile.desc,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            // Cloudflare Tunnel (mở port ra ngoài với tên miền riêng)
            CloudflareTunnelCard(tsPort = config.tsPort)
        }

        HorizontalDivider()
        Text("Video", style = MaterialTheme.typography.titleMedium)

        Text("Độ phân giải", style = MaterialTheme.typography.labelLarge)
        Row(
            Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            RES_PRESETS.forEach { p ->
                FilterChip(
                    selected = config.width == p.w && config.height == p.h,
                    onClick = { onUpdateConfig(config.copy(width = p.w, height = p.h)) },
                    label = { Text(p.label) }
                )
            }
        }

        Text("FPS", style = MaterialTheme.typography.labelLarge)
        FlowRowChips(
            items = listOf(15, 24, 30, 60),
            selected = config.fps,
            label = { "$it fps" },
            onSelect = { onUpdateConfig(config.copy(fps = it)) }
        )

        Column {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Video Bitrate", style = MaterialTheme.typography.labelLarge)
                Text("${config.videoBitrateKbps} kbps", style = MaterialTheme.typography.labelMedium)
            }
            Slider(
                value = config.videoBitrateKbps.toFloat(),
                onValueChange = {
                    val stepped = (it / 250f).roundToInt() * 250
                    onUpdateConfig(config.copy(videoBitrateKbps = stepped.coerceIn(500, 16000)))
                },
                valueRange = 500f..16000f
            )
        }

        Text("Keyframe interval (GOP)", style = MaterialTheme.typography.labelLarge)
        FlowRowChips(
            items = listOf(1f, 2f, 3f),
            selected = config.keyframeIntervalSec,
            label = { "${it.toInt()}s" },
            onSelect = { onUpdateConfig(config.copy(keyframeIntervalSec = it)) }
        )

        SimpleDropdown(
            label = "Video Codec",
            currentText = videoEncoders.firstOrNull { it.name == config.videoCodecName }?.label
                ?: "Tự động (ưu tiên HW H.264)",
            options = listOf("" to "Tự động (ưu tiên HW H.264)") + videoEncoders.map { it.name to it.label },
            onPick = { onUpdateConfig(config.copy(videoCodecName = it)) }
        )

        HorizontalDivider()
        Text("Audio Encoder", style = MaterialTheme.typography.titleMedium)

        SimpleDropdown(
            label = "Audio Codec",
            currentText = audioEncoders.firstOrNull { it.name == config.audioCodecName }?.label
                ?: "Tự động (ưu tiên HW AAC-LC)",
            options = listOf("" to "Tự động (ưu tiên HW AAC-LC)") + audioEncoders.map { it.name to it.label },
            onPick = { onUpdateConfig(config.copy(audioCodecName = it)) }
        )

        Text("Tần số mẫu", style = MaterialTheme.typography.labelLarge)
        FlowRowChips(
            items = listOf(44100, 48000),
            selected = config.audioSampleRate,
            label = { "$it Hz" },
            onSelect = { onUpdateConfig(config.copy(audioSampleRate = it)) }
        )

        Text("Kênh âm thanh", style = MaterialTheme.typography.labelLarge)
        FlowRowChips(
            items = listOf(1, 2),
            selected = config.audioChannels,
            label = { if (it == 1) "Mono" else "Stereo" },
            onSelect = { onUpdateConfig(config.copy(audioChannels = it)) }
        )

        Text("Audio Bitrate", style = MaterialTheme.typography.labelLarge)
        FlowRowChips(
            items = listOf(64, 96, 128, 192, 256),
            selected = config.audioBitrateKbps,
            label = { "$it kbps" },
            onSelect = { onUpdateConfig(config.copy(audioBitrateKbps = it)) }
        )

        Spacer(Modifier.height(12.dp))
    }
}

@Composable
private fun <T> FlowRowChips(
    items: List<T>,
    selected: T,
    label: (T) -> String,
    onSelect: (T) -> Unit
) {
    Row(
        Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        items.forEach { item ->
            FilterChip(
                selected = item == selected,
                onClick = { onSelect(item) },
                label = { Text(label(item)) }
            )
        }
    }
}

@Composable
private fun SimpleDropdown(
    label: String,
    currentText: String,
    options: List<Pair<String, String>>,
    onPick: (String) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxWidth()) {
        OutlinedCard(
            onClick = { expanded = true },
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(currentText, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Icon(Icons.Default.KeyboardArrowDown, null)
            }
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            options.forEach { (value, text) ->
                DropdownMenuItem(
                    text = { Text(text, style = MaterialTheme.typography.bodySmall) },
                    onClick = {
                        expanded = false
                        onPick(value)
                    }
                )
            }
        }
    }
}

@Composable
private fun AddSourceItem(title: String, detail: String, onClick: () -> Unit) {
    OutlinedCard(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.Add, null, tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(12.dp))
            Column {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun AddStreamUrlDialog(
    type: SourceType,
    onDismiss: () -> Unit,
    onAdd: (String, String) -> Unit
) {
    var name by remember {
        mutableStateOf(
            when (type) {
                SourceType.AUDIO_URL -> "Nhạc nền"
                SourceType.LINK -> "Trang web"
                else -> type.label
            }
        )
    }
    var url by remember {
        mutableStateOf(
            when (type) {
                SourceType.RTSP -> "rtsp://"
                SourceType.HLS -> "https://"
                SourceType.AUDIO_URL -> "https://"
                SourceType.LINK -> "https://"
                else -> "http://"
            }
        )
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Thêm ${type.label}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Tên nguồn") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = {
                        Text(
                            when (type) {
                                SourceType.AUDIO_URL -> "Đường dẫn âm thanh (MP3, M4A, OGG…)"
                                SourceType.LINK -> "Địa chỉ trang web (ví dụ sanq.fun)"
                                else -> "Đường dẫn luồng"
                            }
                        )
                    },
                    placeholder = {
                        Text(
                            when (type) {
                                SourceType.RTSP -> "rtsp://ip:8554/stream"
                                SourceType.HLS -> "https://example.com/live.m3u8"
                                SourceType.AUDIO_URL -> "https://example.com/example.mp3"
                                SourceType.LINK -> "sanq.fun"
                                else -> "http://192.168.1.10:8080/live.ts"
                            }
                        )
                    },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                if (type == SourceType.LINK) {
                    Text(
                        "Nhập sanq.fun hoặc https://sanq.fun — app tự thêm https:// nếu thiếu. Sau khi thêm có thể bật/tắt thao tác trên trang.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        },
        confirmButton = {
            val canAdd = if (type == SourceType.LINK) {
                normalizeLinkUrl(url).length > 9
            } else url.trim().length > 7
            Button(
                onClick = { onAdd(name, url) },
                enabled = canAdd
            ) { Text("Thêm") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Hủy") }
        }
    )
}

private fun sourceAspectForLayer(layer: LiveLayer, config: LiveConfig): Float {
    if (layer.type == SourceType.IMAGE && layer.imagePath.isNotBlank()) {
        runCatching {
            val opts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeFile(layer.imagePath, opts)
            if (opts.outWidth > 0 && opts.outHeight > 0) {
                return (opts.outWidth.toFloat() / opts.outHeight.toFloat()).coerceIn(0.05f, 20f)
            }
        }
    }
    val boxAspect = (layer.w * config.aspectRatio()) / layer.h.coerceAtLeast(0.01f)
    return boxAspect.coerceIn(0.1f, 10f)
}

private fun cropForAspectCentered(srcAspect: Float, ratio: Float): FloatArray {
    val cw: Float
    val ch: Float
    if (srcAspect > ratio) {
        cw = ratio / srcAspect
        ch = 1f
    } else {
        cw = 1f
        ch = srcAspect / ratio
    }
    return floatArrayOf((1f - cw) / 2f, (1f - ch) / 2f, cw, ch)
}

private fun maxCropDimsForAspect(srcAspect: Float, ratio: Float): Pair<Float, Float> =
    if (srcAspect > ratio) Pair(ratio / srcAspect, 1f) else Pair(1f, srcAspect / ratio)

@Composable
private fun EditLayerDialog(
    initial: LiveLayer,
    config: LiveConfig,
    onDismiss: () -> Unit,
    onSave: (LiveLayer) -> Unit
) {
    var layer by remember { mutableStateOf(initial) }
    val srcAspect = remember(initial.id, initial.imagePath, initial.type, initial.w, initial.h, config.width, config.height) {
        sourceAspectForLayer(initial, config)
    }
    var showCustomCrop by remember { mutableStateOf(false) }
    var customRatioW by remember {
        mutableStateOf(
            if (initial.cropAspectW > 0f) {
                val r = initial.cropAspectW
                if (r == r.roundToInt().toFloat()) r.roundToInt().toString() else "%.2f".format(Locale.US, r)
            } else "16"
        )
    }
    var customRatioH by remember {
        mutableStateOf(
            if (initial.cropAspectH > 0f) {
                val r = initial.cropAspectH
                if (r == r.roundToInt().toFloat()) r.roundToInt().toString() else "%.2f".format(Locale.US, r)
            } else "9"
        )
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Chỉnh sửa: ${initial.type.label}") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedTextField(
                    value = layer.name,
                    onValueChange = { layer = layer.copy(name = it) },
                    label = { Text("Tên hiển thị") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                if (layer.type in setOf(SourceType.RTSP, SourceType.HLS, SourceType.MPEG_TS)) {
                    OutlinedTextField(
                        value = layer.url,
                        onValueChange = { layer = layer.copy(url = it) },
                        label = { Text("URL luồng") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        Text("Cho phép lấy âm thanh luồng này", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                        Switch(
                            checked = layer.audioEnabled,
                            onCheckedChange = { layer = layer.copy(audioEnabled = it) }
                        )
                    }
                    VolumeSlider("Âm lượng riêng", layer.audioVolume) {
                        layer = layer.copy(audioVolume = it)
                    }
                }

                if (layer.type == SourceType.CAMERA) {
                    Text("Chọn camera", style = MaterialTheme.typography.labelMedium)
                    FlowRowChips(
                        items = listOf(0, 1),
                        selected = layer.cameraFacing,
                        label = { if (it == 1) "Camera trước" else "Camera sau" },
                        onSelect = { layer = layer.copy(cameraFacing = it) }
                    )
                }

                if (layer.type == SourceType.AUDIO_URL) {
                    OutlinedTextField(
                        value = layer.url,
                        onValueChange = { layer = layer.copy(url = it) },
                        label = { Text("URL âm thanh (MP3, M4A, OGG, HLS…)") },
                        placeholder = { Text("https://example.com/example.mp3") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        Text("Bật nhạc nền", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                        Switch(
                            checked = layer.audioEnabled,
                            onCheckedChange = { layer = layer.copy(audioEnabled = it) }
                        )
                    }
                    VolumeSlider("Âm lượng nhạc nền", layer.audioVolume) {
                        layer = layer.copy(audioVolume = it)
                    }
                }

                if (layer.type == SourceType.LINK) {
                    OutlinedTextField(
                        value = layer.url,
                        onValueChange = { layer = layer.copy(url = it) },
                        label = { Text("Địa chỉ trang web") },
                        placeholder = { Text("https://sanq.fun") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Column {
                        Text(
                            "Tỷ lệ phóng to trang: ${(layer.linkZoom * 100).roundToInt()}%",
                            style = MaterialTheme.typography.labelMedium
                        )
                        Slider(
                            value = layer.linkZoom.coerceIn(0.5f, 3f),
                            onValueChange = { layer = layer.copy(linkZoom = it) },
                            valueRange = 0.5f..3f
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.weight(1f)) {
                            Text("Cho phép thao tác vào trang", style = MaterialTheme.typography.bodySmall)
                            Text(
                                if (layer.linkInteractive) {
                                    "Đang bật: chạm, cuộn, bấm trực tiếp trên trang trong preview."
                                } else {
                                    "Đang tắt: chạm vào lớp để chọn, kéo thả hoặc đổi kích thước như bình thường."
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = layer.linkInteractive,
                            onCheckedChange = { layer = layer.copy(linkInteractive = it) }
                        )
                    }
                    Text(
                        "Trang web luôn được đưa vào luồng phát. Có thể dùng Crop / Chroma key bên dưới cho cả trang web; khi đang bật hiệu ứng, preview lấy hình từ luồng ghép (cập nhật ~8 hình/giây) để hiển thị đúng kết quả. Bật thao tác khi cần cuộn/bấm, sau đó tắt lại để kéo thả lớp.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                if (layer.type == SourceType.TEXT) {
                    OutlinedTextField(
                        value = layer.text,
                        onValueChange = { layer = layer.copy(text = it) },
                        label = { Text("Nội dung chữ") },
                        maxLines = 4,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Column {
                        Text("Cỡ chữ: ${layer.textSizeSp.roundToInt()}", style = MaterialTheme.typography.labelMedium)
                        Slider(
                            value = layer.textSizeSp,
                            onValueChange = { layer = layer.copy(textSizeSp = it) },
                            valueRange = 20f..110f
                        )
                    }
                    Text("Màu chữ", style = MaterialTheme.typography.labelMedium)
                    ColorRow(TEXT_COLORS, layer.textColor) { layer = layer.copy(textColor = it) }
                    Text("Màu nền hộp", style = MaterialTheme.typography.labelMedium)
                    ColorRow(BG_COLORS, layer.bgColor) { layer = layer.copy(bgColor = it) }
                }

                if (layer.type != SourceType.AUDIO_URL) {
                    HorizontalDivider()
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.weight(1f)) {
                            Text("Chroma key (xóa nền theo màu)", style = MaterialTheme.typography.bodySmall)
                            Text(
                                "Biến màu nền đã chọn thành trong suốt khi phát",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = layer.chromaKeyEnabled,
                            onCheckedChange = { layer = layer.copy(chromaKeyEnabled = it) }
                        )
                    }
                    if (layer.chromaKeyEnabled) {
                        Text("Màu nền cần xóa", style = MaterialTheme.typography.labelMedium)
                        ColorRow(CHROMA_KEY_COLORS, layer.chromaKeyColor) { layer = layer.copy(chromaKeyColor = it) }
                        Column {
                            Text("Độ tương đồng: ${(layer.chromaKeySimilarity * 100).roundToInt()}%", style = MaterialTheme.typography.labelMedium)
                            Slider(
                                value = layer.chromaKeySimilarity.coerceIn(0f, 1f),
                                onValueChange = { layer = layer.copy(chromaKeySimilarity = it) },
                                valueRange = 0f..1f
                            )
                        }
                        Column {
                            Text("Độ mượt viền: ${(layer.chromaKeySmoothness * 100).roundToInt()}%", style = MaterialTheme.typography.labelMedium)
                            Slider(
                                value = layer.chromaKeySmoothness.coerceIn(0f, 0.5f),
                                onValueChange = { layer = layer.copy(chromaKeySmoothness = it) },
                                valueRange = 0f..0.5f
                            )
                        }
                    }

                    HorizontalDivider()
                    Text("Crop (cắt khung hình)", style = MaterialTheme.typography.bodySmall)
                    Text("Tỉ lệ crop", style = MaterialTheme.typography.labelMedium)
                    val cropPresets = listOf(
                        Triple("Gốc", srcAspect, 1f),
                        Triple("16:9", 16f, 9f),
                        Triple("19.5:9", 19.5f, 9f),
                        Triple("21:9", 21f, 9f),
                        Triple("4:3", 4f, 3f),
                        Triple("3:4", 3f, 4f),
                        Triple("3:2", 3f, 2f),
                        Triple("2:3", 2f, 3f),
                        Triple("1:1", 1f, 1f),
                        Triple("9:16", 9f, 16f)
                    )
                    Row(
                        Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        val isFreeCrop = layer.cropAspectW <= 0f || layer.cropAspectH <= 0f
                        FilterChip(
                            selected = isFreeCrop,
                            onClick = { layer = layer.copy(cropAspectW = 0f, cropAspectH = 0f) },
                            label = { Text("Tự do", fontSize = 12.sp) }
                        )
                        cropPresets.forEach { (label, pw, ph) ->
                            val presetRatio = pw / ph
                            val curRatio = if (layer.cropAspectH > 0f) layer.cropAspectW / layer.cropAspectH else -1f
                            FilterChip(
                                selected = !isFreeCrop && kotlin.math.abs(curRatio - presetRatio) < 0.01f,
                                onClick = {
                                    val c = cropForAspectCentered(srcAspect, presetRatio)
                                    layer = layer.copy(
                                        cropX = c[0], cropY = c[1], cropW = c[2], cropH = c[3],
                                        cropAspectW = pw, cropAspectH = ph
                                    )
                                },
                                label = { Text(label, fontSize = 12.sp) }
                            )
                        }
                        FilterChip(
                            selected = showCustomCrop,
                            onClick = { showCustomCrop = !showCustomCrop },
                            label = { Text("Tùy chỉnh", fontSize = 12.sp) }
                        )
                    }
                    if (showCustomCrop) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            OutlinedTextField(
                                value = customRatioW,
                                onValueChange = { v -> customRatioW = v.filter { it.isDigit() || it == '.' || it == ',' } },
                                label = { Text("Tỉ lệ W") },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                                modifier = Modifier.weight(1f)
                            )
                            Text(":")
                            OutlinedTextField(
                                value = customRatioH,
                                onValueChange = { v -> customRatioH = v.filter { it.isDigit() || it == '.' || it == ',' } },
                                label = { Text("Tỉ lệ H") },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                                modifier = Modifier.weight(1f)
                            )
                        }
                        Button(
                            onClick = {
                                val rw = customRatioW.replace(',', '.').toFloatOrNull()
                                val rh = customRatioH.replace(',', '.').toFloatOrNull()
                                if (rw != null && rh != null && rw > 0f && rh > 0f) {
                                    val c = cropForAspectCentered(srcAspect, rw / rh)
                                    layer = layer.copy(
                                        cropX = c[0], cropY = c[1], cropW = c[2], cropH = c[3],
                                        cropAspectW = rw, cropAspectH = rh
                                    )
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) { Text("Áp dụng tỉ lệ tùy chỉnh") }
                    }

                    val cropLocked = layer.cropAspectW > 0f && layer.cropAspectH > 0f
                    if (cropLocked) {
                        val ratio = layer.cropAspectW / layer.cropAspectH
                        val (maxW, maxH) = maxCropDimsForAspect(srcAspect, ratio)
                        val curW = layer.cropW.coerceIn(0.02f, maxW.coerceAtLeast(0.02f))
                        val curH = layer.cropH.coerceIn(0.02f, maxH.coerceAtLeast(0.02f))
                        val zoom = (maxW / curW).coerceIn(1f, 4f)
                        val tx = if (1f - curW > 0.0005f) (layer.cropX / (1f - curW)).coerceIn(0f, 1f) else 0.5f
                        val ty = if (1f - curH > 0.0005f) (layer.cropY / (1f - curH)).coerceIn(0f, 1f) else 0.5f
                        Column {
                            Text("Thu phóng crop: ${"%.2f".format(Locale.US, zoom)}x", style = MaterialTheme.typography.labelMedium)
                            Slider(
                                value = zoom,
                                onValueChange = { z ->
                                    val nw = (maxW / z).coerceAtLeast(0.02f)
                                    val nh = (maxH / z).coerceAtLeast(0.02f)
                                    val ntx = if (1f - layer.cropW > 0.0005f) (layer.cropX / (1f - layer.cropW)).coerceIn(0f, 1f) else 0.5f
                                    val nty = if (1f - layer.cropH > 0.0005f) (layer.cropY / (1f - layer.cropH)).coerceIn(0f, 1f) else 0.5f
                                    layer = layer.copy(
                                        cropW = nw,
                                        cropH = nh,
                                        cropX = ((1f - nw) * ntx).coerceIn(0f, (1f - nw).coerceAtLeast(0f)),
                                        cropY = ((1f - nh) * nty).coerceIn(0f, (1f - nh).coerceAtLeast(0f))
                                    )
                                },
                                valueRange = 1f..4f
                            )
                        }
                        Column {
                            Text("Vị trí ngang của vùng crop", style = MaterialTheme.typography.labelMedium)
                            Slider(
                                value = tx,
                                onValueChange = { v ->
                                    layer = layer.copy(
                                        cropX = ((1f - layer.cropW) * v.coerceIn(0f, 1f)).coerceIn(0f, (1f - layer.cropW).coerceAtLeast(0f))
                                    )
                                },
                                valueRange = 0f..1f
                            )
                        }
                        Column {
                            Text("Vị trí dọc của vùng crop", style = MaterialTheme.typography.labelMedium)
                            Slider(
                                value = ty,
                                onValueChange = { v ->
                                    layer = layer.copy(
                                        cropY = ((1f - layer.cropH) * v.coerceIn(0f, 1f)).coerceIn(0f, (1f - layer.cropH).coerceAtLeast(0f))
                                    )
                                },
                                valueRange = 0f..1f
                            )
                        }
                    } else {
                        val left = layer.cropX.coerceIn(0f, 0.95f)
                        val right = (1f - layer.cropX - layer.cropW).coerceIn(0f, 0.95f)
                        val top = layer.cropY.coerceIn(0f, 0.95f)
                        val bottom = (1f - layer.cropY - layer.cropH).coerceIn(0f, 0.95f)
                        Column {
                            Text("Cắt bên trái: ${(left * 100).roundToInt()}%", style = MaterialTheme.typography.labelMedium)
                            Slider(
                                value = left,
                                onValueChange = { v ->
                                    val r = (1f - layer.cropX - layer.cropW).coerceIn(0f, 0.95f)
                                    val nw = (1f - v.coerceIn(0f, 0.9f) - r).coerceAtLeast(0.05f)
                                    layer = layer.copy(cropX = (1f - r - nw).coerceIn(0f, 0.96f), cropW = nw)
                                },
                                valueRange = 0f..0.9f
                            )
                        }
                        Column {
                            Text("Cắt bên phải: ${(right * 100).roundToInt()}%", style = MaterialTheme.typography.labelMedium)
                            Slider(
                                value = right,
                                onValueChange = { v ->
                                    val l = layer.cropX.coerceIn(0f, 0.95f)
                                    val nw = (1f - l - v.coerceIn(0f, 0.9f)).coerceAtLeast(0.05f)
                                    layer = layer.copy(cropW = nw)
                                },
                                valueRange = 0f..0.9f
                            )
                        }
                        Column {
                            Text("Cắt phía trên: ${(top * 100).roundToInt()}%", style = MaterialTheme.typography.labelMedium)
                            Slider(
                                value = top,
                                onValueChange = { v ->
                                    val b = (1f - layer.cropY - layer.cropH).coerceIn(0f, 0.95f)
                                    val nh = (1f - v.coerceIn(0f, 0.9f) - b).coerceAtLeast(0.05f)
                                    layer = layer.copy(cropY = (1f - b - nh).coerceIn(0f, 0.96f), cropH = nh)
                                },
                                valueRange = 0f..0.9f
                            )
                        }
                        Column {
                            Text("Cắt phía dưới: ${(bottom * 100).roundToInt()}%", style = MaterialTheme.typography.labelMedium)
                            Slider(
                                value = bottom,
                                onValueChange = { v ->
                                    val t = layer.cropY.coerceIn(0f, 0.95f)
                                    val nh = (1f - t - v.coerceIn(0f, 0.9f)).coerceAtLeast(0.05f)
                                    layer = layer.copy(cropH = nh)
                                },
                                valueRange = 0f..0.9f
                            )
                        }
                    }
                    AssistChip(
                        onClick = {
                            layer = layer.copy(
                                cropX = 0f, cropY = 0f, cropW = 1f, cropH = 1f,
                                cropAspectW = 0f, cropAspectH = 0f
                            )
                            showCustomCrop = false
                        },
                        label = { Text("Đặt lại crop") }
                    )
                    HorizontalDivider()
                }

                Column {
                    Text("Độ mờ (Opacity): ${(layer.opacity * 100).roundToInt()}%", style = MaterialTheme.typography.labelMedium)
                    Slider(
                        value = layer.opacity,
                        onValueChange = { layer = layer.copy(opacity = it) },
                        valueRange = 0.05f..1f
                    )
                }

                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Text("Giữ đúng tỉ lệ (Fit Center)", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                    Switch(
                        checked = layer.fitCenter,
                        onCheckedChange = { layer = layer.copy(fitCenter = it) }
                    )
                }

                Text("Đặt nhanh vị trí", style = MaterialTheme.typography.labelMedium)
                Row(
                    Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    AssistChip(onClick = { layer = layer.copy(x = (1f - layer.w) / 2f, y = (1f - layer.h) / 2f) }, label = { Text("Giữa") })
                    AssistChip(onClick = { layer = layer.copy(x = 0f, y = 0f, w = 1f, h = 1f) }, label = { Text("Full") })
                    AssistChip(onClick = { layer = layer.copy(x = 0.03f, y = 0.04f) }, label = { Text("Trên trái") })
                    AssistChip(onClick = { layer = layer.copy(x = (0.97f - layer.w).coerceAtLeast(0f), y = 0.04f) }, label = { Text("Trên phải") })
                    AssistChip(onClick = { layer = layer.copy(x = 0.03f, y = (0.96f - layer.h).coerceAtLeast(0f)) }, label = { Text("Dưới trái") })
                    AssistChip(onClick = { layer = layer.copy(x = (0.97f - layer.w).coerceAtLeast(0f), y = (0.96f - layer.h).coerceAtLeast(0f)) }, label = { Text("Dưới phải") })
                }
            }
        },
        confirmButton = {
            Button(onClick = { onSave(layer) }) { Text("Lưu") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Hủy") }
        }
    )
}

@Composable
private fun ColorRow(colors: List<Int>, selected: Int, onPick: (Int) -> Unit) {
    Row(
        Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        colors.forEach { argb ->
            val isSel = argb == selected
            Box(
                Modifier
                    .size(30.dp)
                    .clip(CircleShape)
                    .background(if (AndroidColor.alpha(argb) == 0) Color(0x33888888) else Color(argb))
                    .border(if (isSel) 2.5.dp else 1.dp, if (isSel) MaterialTheme.colorScheme.primary else Color.Gray, CircleShape)
                    .clickable { onPick(argb) },
                contentAlignment = Alignment.Center
            ) {
                if (AndroidColor.alpha(argb) == 0) {
                    Icon(Icons.Default.Close, null, Modifier.size(16.dp), tint = Color.White)
                } else if (isSel) {
                    Icon(
                        Icons.Default.Check,
                        null,
                        Modifier.size(16.dp),
                        tint = if (argb == AndroidColor.WHITE || argb == 0xFFFFEB3B.toInt()) Color.Black else Color.White
                    )
                }
            }
        }
    }
}

@Composable
private fun CloudflareTunnelCard(tsPort: Int) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val tunnelState by CloudflareTunnel.stateFlow.collectAsState()
    var cfCfg by remember { mutableStateOf(CloudflareTunnel.loadConfig(context)) }
    var showToken by remember { mutableStateOf(false) }
    val hasBin = remember { CloudflareTunnel.isBinaryAvailable(context) }
    val quick = cfCfg.isQuick()
    val loginMode = cfCfg.isLogin()

    OutlinedCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.weight(1f)) {
                    Text("Cloudflare Tunnel", style = MaterialTheme.typography.titleSmall)
                    Text(
                        when {
                            quick -> "Quick Tunnel → URL ngẫu nhiên *.trycloudflare.com"
                            loginMode -> "Đăng nhập Cloudflare → https://${cfCfg.cleanDomain()}/live.ts"
                            else -> "Token Zero Trust → https://${cfCfg.cleanDomain()}/live.ts"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = cfCfg.enabled,
                    onCheckedChange = { on ->
                        cfCfg = cfCfg.copy(enabled = on)
                        CloudflareTunnel.saveConfig(context, cfCfg)
                    }
                )
            }

            Row(
                Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Chế độ:", style = MaterialTheme.typography.labelMedium)
                FilterChip(
                    selected = quick,
                    onClick = {
                        if (!quick) {
                            if (tunnelState.isRunning) CloudflareTunnel.stop()
                            cfCfg = cfCfg.copy(mode = CloudflareTunnel.MODE_QUICK)
                            CloudflareTunnel.saveConfig(context, cfCfg)
                        }
                    },
                    label = { Text("Quick (không cần tài khoản)") }
                )
                FilterChip(
                    selected = loginMode,
                    onClick = {
                        if (!loginMode) {
                            if (tunnelState.isRunning) CloudflareTunnel.stop()
                            cfCfg = cfCfg.copy(mode = CloudflareTunnel.MODE_LOGIN)
                            CloudflareTunnel.saveConfig(context, cfCfg)
                        }
                    },
                    label = { Text("Tên miền riêng (Cloudflare Login)") }
                )
                FilterChip(
                    selected = cfCfg.mode == CloudflareTunnel.MODE_TOKEN,
                    onClick = {
                        if (cfCfg.mode != CloudflareTunnel.MODE_TOKEN) {
                            if (tunnelState.isRunning) CloudflareTunnel.stop()
                            cfCfg = cfCfg.copy(mode = CloudflareTunnel.MODE_TOKEN)
                            CloudflareTunnel.saveConfig(context, cfCfg)
                        }
                    },
                    label = { Text("Token (Zero Trust)") }
                )
            }

            if (!quick) {
                OutlinedTextField(
                    value = cfCfg.domain,
                    onValueChange = { d ->
                        cfCfg = cfCfg.copy(domain = d)
                        CloudflareTunnel.saveConfig(context, cfCfg)
                    },
                    label = { Text("Tên miền (Public Hostname)") },
                    placeholder = { Text(CloudflareTunnel.DEFAULT_DOMAIN) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }

            if (cfCfg.mode == CloudflareTunnel.MODE_TOKEN) {
                OutlinedTextField(
                    value = cfCfg.token,
                    onValueChange = { t ->
                        cfCfg = cfCfg.copy(token = t)
                        CloudflareTunnel.saveConfig(context, cfCfg)
                    },
                    label = { Text("Tunnel Token (tự lọc --token)") },
                    placeholder = { Text("eyJhIjoi...") },
                    singleLine = true,
                    visualTransformation = if (showToken) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        TextButton(onClick = { showToken = !showToken }) {
                            Text(if (showToken) "Ẩn" else "Hiện")
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                )
            }

            Row(
                Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Giao thức:", style = MaterialTheme.typography.labelMedium)
                CloudflareTunnel.PROTOCOLS.forEach { p ->
                    FilterChip(
                        selected = cfCfg.protocol == p,
                        onClick = {
                            cfCfg = cfCfg.copy(protocol = p)
                            CloudflareTunnel.saveConfig(context, cfCfg)
                        },
                        label = { Text(p) }
                    )
                }
            }

            if (tunnelState.loginUrl.isNotBlank()) {
                OutlinedCard(modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Đăng nhập Cloudflare (mở trong trình duyệt)", style = MaterialTheme.typography.labelMedium)
                        Text(
                            tunnelState.loginUrl,
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.bodySmall
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = {
                                runCatching {
                                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(tunnelState.loginUrl)))
                                }
                            }) { Text("Mở trang đăng nhập") }
                            OutlinedButton(onClick = {
                                clipboard.setText(AnnotatedString(tunnelState.loginUrl))
                            }) { Text("Copy link") }
                        }
                    }
                }
            }

            val pubUrl = if (quick) tunnelState.publicUrl else cfCfg.publicTsUrl()
            OutlinedCard(
                onClick = { if (pubUrl.isNotBlank()) clipboard.setText(AnnotatedString(pubUrl)) },
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            if (pubUrl.isNotBlank()) "URL ngoài mạng (chạm để sao chép)"
                            else "URL ngoài mạng (bấm Bật để nhận URL)",
                            style = MaterialTheme.typography.labelSmall
                        )
                        Text(
                            pubUrl.ifBlank { if (quick) "Chưa có URL — bật Tunnel để tạo" else "" },
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    if (pubUrl.isNotBlank()) {
                        Text("Copy", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    }
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Box(
                    Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(
                            when (tunnelState.status) {
                                CloudflareTunnel.Status.CONNECTED -> Color(0xFF00C853)
                                CloudflareTunnel.Status.CONNECTING,
                                CloudflareTunnel.Status.WAITING_LOGIN -> Color(0xFFFFAB00)
                                CloudflareTunnel.Status.ERROR -> Color(0xFFFF5252)
                                else -> Color(0xFF9E9E9E)
                            }
                        )
                )
                Text(
                    tunnelState.message,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.weight(1f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                FilledTonalButton(
                    onClick = {
                        if (tunnelState.isRunning) {
                            CloudflareTunnel.stop()
                        } else {
                            CloudflareTunnel.saveConfig(context, cfCfg)
                            CloudflareTunnel.start(context, "studio_ui", tsPort)
                        }
                    }
                ) {
                    Text(if (tunnelState.isRunning) "Tắt" else "Bật")
                }
            }

            if (!hasBin) {
                Text(
                    "Không tìm thấy libcloudflared.so trên thiết bị (chỉ đóng gói sẵn cho ARM64).",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error
                )
            }

            Text(
                when {
                    quick ->
                        "Quick Tunnel không cần tài khoản hay Zero Trust: mỗi lần bật sẽ tạo URL ngẫu nhiên dạng https://<tên-ngẫu-nhiên>.trycloudflare.com trỏ về cổng $tsPort của máy."
                    loginMode ->
                        "Lần đầu bấm Bật sẽ mở trang đăng nhập Cloudflare: đăng nhập tài khoản quản lý ${cfCfg.cleanDomain()} và cấp quyền. App tự tạo Named Tunnel + DNS CNAME trỏ ${cfCfg.cleanDomain()} về cổng $tsPort (không cần Zero Trust dashboard). Sau đó chỉ cần bật/tắt bình thường."
                    else ->
                        "Cấu hình 1 lần trên Cloudflare Zero Trust → Tunnels → Public Hostname: ${cfCfg.cleanDomain()} → http://localhost:$tsPort"
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

private fun formatUptime(sec: Long): String {
    val h = sec / 3600
    val m = (sec % 3600) / 60
    val s = sec % 60
    return String.format(Locale.US, "%02d:%02d:%02d", h, m, s)
}

private fun copyOverlayImage(context: Context, uri: Uri): String? = runCatching {
    val dir = File(context.filesDir, "overlays").apply { mkdirs() }
    val dest = File(dir, "img_${System.currentTimeMillis()}.png")
    context.contentResolver.openInputStream(uri)?.use { input ->
        dest.outputStream().use { output -> input.copyTo(output) }
    } ?: return null
    dest.absolutePath
}.getOrNull()
