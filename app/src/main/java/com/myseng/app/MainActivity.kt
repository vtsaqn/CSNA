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

    private val args by lazy {
        Shizuku.UserServiceArgs(ComponentName(packageName, ShellService::class.java.name))
            .daemon(false).processNameSuffix("shell").version(1)
    }
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            shell = IShell.Stub.asInterface(binder)
            run { sh ->
                enabled = load(sh)
                if (enabled.isNotEmpty()) withContext(Dispatchers.IO) { Perf.fixed(sh, true) }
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
            MySengScreen(apps, enabled, shell != null, status, message,
                onMessageShown = { message = null },
                onConnect = ::connect,
                onToggle = ::toggle,
                onReset = { run { sh ->
                    withContext(Dispatchers.IO) {
                        enabled.forEach { Perf.game(sh, it, false) }
                        Perf.fixed(sh, false)
                    }
                    Angle.reset(sh); enabled = load(sh); message = "Đã đặt lại mặc định" } })
        }
    }

    private fun connect() {
        if (!Shizuku.pingBinder()) { status = "Hãy mở Shizuku và khởi động dịch vụ"; return }
        if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            status = "MySeng cần quyền Shizuku"
            Shizuku.requestPermission(1)
        } else if (shell == null) Shizuku.bindUserService(args, connection)
    }

    private suspend fun load(sh: IShell) = withContext(Dispatchers.IO) {
        Angle.read(sh).filterValues { it == "angle" }.keys
    }

    private fun run(block: suspend (IShell) -> Unit) {
        val sh = shell ?: return
        scope.launch {
            lock.withLock {
                try { block(sh) } catch (e: Exception) { message = "Lỗi: ${e.message}" }
            }
        }
    }

    private fun toggle(app: AppItem, on: Boolean) = run { sh ->
        val failed = withContext(Dispatchers.IO) {
            Angle.set(sh, app.pkg, on)
            val failed = mutableListOf<String>()
            if (!Perf.game(sh, app.pkg, on)) failed += "game mode"
            val anyOn = Angle.read(sh).containsValue("angle")
            if (!Perf.fixed(sh, anyOn)) failed += "fixed performance"
            // Chỉ tự đóng app người dùng; đóng app hệ thống có thể gây lỗi máy.
            if (!app.system && app.pkg != "moe.shizuku.privileged.api")
                sh.exec("am force-stop ${app.pkg}")
            failed
        }
        enabled = load(sh)
        message = "${app.name}: ${if (on) "bật" else "tắt"} ANGLE" +
            (if (app.system) ". Khởi động lại máy để áp dụng" else ". Mở lại app để áp dụng") +
            (if (failed.isEmpty()) "" else ". Lệnh lỗi: ${failed.joinToString()}")
    }

    override fun onDestroy() {
        Shizuku.removeBinderReceivedListener(onBinder)
        Shizuku.removeBinderDeadListener(onDead)
        Shizuku.removeRequestPermissionResultListener(onPermission)
        if (shell != null) Shizuku.unbindUserService(args, connection, true)
        scope.cancel()
        super.onDestroy()
    }
}
