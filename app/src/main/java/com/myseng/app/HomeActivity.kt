package com.myseng.app

import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.myseng.app.live.LiveActivity
import vn.rr.replay.ReplayActivity
import vn.rr.replay.ReplayService
import vn.rr.replay.StreamActivity
import vn.rr.replay.StreamService

/** Màn hình chọn chế độ. Chỉ phần được chọn mới chạy. */
class HomeActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val context = LocalContext.current
            val dark = isSystemInDarkTheme()
            val colors = if (Build.VERSION.SDK_INT >= 31) {
                if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
            } else if (dark) darkColorScheme() else lightColorScheme()
            MaterialTheme(colors) {
                Surface(Modifier.fillMaxSize()) {
                    Column(
                        Modifier.safeDrawingPadding().padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        Text("MySeng", style = MaterialTheme.typography.headlineLarge)
                        Mode("Tối ưu hiệu năng", "ANGLE, game mode, fixed performance") {
                            // Dừng hẳn việc ghi, bộ đệm và bong bóng.
                            stopService(Intent(this@HomeActivity, ReplayService::class.java))
                            stopService(Intent(this@HomeActivity, StreamService::class.java))
                            startActivity(Intent(this@HomeActivity, MainActivity::class.java))
                        }
                        Mode("Ghi hồi tưởng", "Lưu lại 15s hoặc 30s trước lúc bấm") {
                            stopService(Intent(this@HomeActivity, StreamService::class.java))
                            startActivity(Intent(this@HomeActivity, ReplayActivity::class.java))
                        }
                        Mode("Phát luồng màn hình", "MPEG-TS qua mạng cho ffmpeg / VLC") {
                            stopService(Intent(this@HomeActivity, ReplayService::class.java))
                            startActivity(Intent(this@HomeActivity, StreamActivity::class.java))
                        }
                        Mode("Studio Live (OBS)", "Đa luồng RTSP/HLS/TS, lớp phủ, kéo thả, RTMP") {
                            stopService(Intent(this@HomeActivity, ReplayService::class.java))
                            stopService(Intent(this@HomeActivity, StreamService::class.java))
                            startActivity(Intent(this@HomeActivity, LiveActivity::class.java))
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Mode(title: String, detail: String, onClick: () -> Unit) {
    ElevatedCard(onClick, Modifier.fillMaxWidth()) {
        Column(Modifier.padding(24.dp)) {
            Text(title, style = MaterialTheme.typography.titleLarge)
            Text(detail, style = MaterialTheme.typography.bodyMedium)
        }
    }
}
