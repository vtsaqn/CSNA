package com.myseng.app

import android.content.ComponentName
import android.content.ServiceConnection
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.IBinder
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.*
import rikka.shizuku.Shizuku
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class AppItem(val pkg: String, val name: String, val system: Boolean)

class MainActivity : ComponentActivity() {
    private val scope = MainScope()
    private val lock = Mutex()
    private var shell by mutableStateOf<IShell?>(null)
    private var apps by mutableStateOf<List<AppItem>>(emptyList())
    private var enabled by mutableStateOf<Set<String>>(emptySet())
    private var status by mutableStateOf("Hãy mở Shizuku và khởi động dịch vụ")
    private var message by mutableStateOf<String?>(null)
    private var game by mutableStateOf<Set<String>>(emptySet())
    private var fixed by mutableStateOf(false)
    private val prefs by lazy { getSharedPreferences("myseng", MODE_PRIVATE) }

    private val args by lazy {
        Shizuku.UserServiceArgs(ComponentName(packageName, ShellService::class.java.name))
            .daemon(false).processNameSuffix("shell").version(1)
    }
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            shell = LoggingShell(IShell.Stub.asInterface(binder))
            run { sh ->
                enabled = load(sh)
                if (fixed) Perf.fixed(sh, true)
            }
        }
        override fun onServiceDisconnected(name: ComponentName) { shell = null }
    }
    private val onBinder = Shizuku.OnBinderReceivedListener { connect() }
    private val onDead = Shizuku.OnBinderDeadListener {
        shell = null
        status = "Shizuku đã dừng"
    }
    private val onPermission = Shizuku.OnRequestPermissionResultListener { _, result ->
        if (result == PackageManager.PERMISSION_GRANTED) connect()
        else status = "Bạn chưa cấp quyền Shizuku cho MySeng"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        game = prefs.getStringSet("game", emptySet())!!.toSet()
        fixed = prefs.getBoolean("fixed", false)
        Shizuku.addRequestPermissionResultListener(onPermission)
        Shizuku.addBinderDeadListener(onDead)
        Shizuku.addBinderReceivedListenerSticky(onBinder)
        scope.launch {
            apps = withContext(Dispatchers.IO) {
                packageManager.getInstalledApplications(0)
                    .filter { it.packageName != packageName }
                    .map {
                        AppItem(it.packageName, it.loadLabel(packageManager).toString(),
                            it.flags and ApplicationInfo.FLAG_SYSTEM != 0)
                    }.sortedBy { it.name.lowercase() }
            }
        }
        setContent {
            MySengScreen(apps, enabled, game, fixed, shell != null, status, message,
                onMessageShown = { message = null },
                onConnect = ::connect,
                onAngle = ::toggleAngle,
                onGame = ::toggleGame,
                onFixed = ::toggleFixed,
                onReset = ::reset)
        }
    }

    private fun connect() {
        if (!Shizuku.pingBinder()) { status = "Hãy mở Shizuku và khởi động dịch vụ"; return }
        if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            status = "MySeng cần quyền Shizuku"
            Shizuku.requestPermission(1)
        } else if (shell == null) Shizuku.bindUserService(args, connection)
    }

    private fun load(sh: IShell) = Angle.read(sh).filterValues { it == "angle" }.keys

    // Mọi lệnh chạy lần lượt trên luồng nền.
    private fun run(block: (IShell) -> Unit) {
        val sh = shell ?: return
        scope.launch(Dispatchers.IO) {
            lock.withLock {
                try { block(sh) } catch (e: Exception) { message = "Lỗi: ${e.message}" }
            }
        }
    }

    private fun toggleAngle(app: AppItem, on: Boolean) = run { sh ->
        Angle.set(sh, app.pkg, on)
        // Chỉ tự đóng app người dùng.
        if (!app.system && app.pkg != "moe.shizuku.privileged.api")
            sh.exec("am force-stop ${app.pkg}")
        enabled = load(sh)
        message = "${app.name}: ${if (on) "bật" else "tắt"} ANGLE" +
            if (app.system) ". Khởi động lại máy để áp dụng" else ""
    }

    private fun toggleGame(app: AppItem, on: Boolean) = run { sh ->
        if (Perf.game(sh, app.pkg, on)) {
            game = if (on) game + app.pkg else game - app.pkg
            save()
        } else { message = "Lệnh game mode lỗi, xem tab Log" }
    }

    private fun toggleFixed(on: Boolean) = run { sh ->
        if (Perf.fixed(sh, on)) {
            fixed = on
            save()
        } else { message = "Lệnh fixed performance lỗi, xem tab Log" }
    }

    private fun reset() = run { sh ->
        (game + enabled).forEach { Perf.game(sh, it, false) }
        Perf.fixed(sh, false)
        Angle.reset(sh)
        game = emptySet()
        fixed = false
        save()
        enabled = load(sh)
        message = "Đã đặt lại mặc định"
    }

    private fun save() =
        prefs.edit().putStringSet("game", game).putBoolean("fixed", fixed).apply()

    override fun onDestroy() {
        Shizuku.removeBinderReceivedListener(onBinder)
        Shizuku.removeBinderDeadListener(onDead)
        Shizuku.removeRequestPermissionResultListener(onPermission)
        if (shell != null) Shizuku.unbindUserService(args, connection, true)
        scope.cancel()
        super.onDestroy()
    }
}
