package com.myseng.app.live

import android.content.Context
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader

/**
 * Các mức chế độ trễ cho phát luồng MPEG-TS (.ts) qua LAN hoặc Cloudflare Tunnel.
 */
object TsLatency {
    data class Profile(
        val level: Int,
        val label: String,
        val shortLabel: String,
        val desc: String,
        val iFrameSec: Float,
        val repeatUs: Long,
        val queueMax: Int,
        val lowLatencyHint: Boolean
    )

    @JvmField
    val PROFILES = arrayOf(
        Profile(
            level = 0,
            label = "Siêu thấp (~0.5s)",
            shortLabel = "Siêu thấp",
            desc = "Keyframe 0.25s, hàng đợi rất nhỏ — hợp mạng LAN/Wi-Fi mạnh",
            iFrameSec = 0.25f,
            repeatUs = 100_000L,
            queueMax = 45,
            lowLatencyHint = true
        ),
        Profile(
            level = 1,
            label = "Thấp (~1s)",
            shortLabel = "Thấp",
            desc = "Keyframe 0.5s — khuyên dùng khi phát live tương tác",
            iFrameSec = 0.5f,
            repeatUs = 200_000L,
            queueMax = 110,
            lowLatencyHint = true
        ),
        Profile(
            level = 2,
            label = "Cân bằng (~2s)",
            shortLabel = "Cân bằng",
            desc = "Keyframe 1s — cân bằng độ trễ và độ mượt qua Cloudflare Tunnel",
            iFrameSec = 1.0f,
            repeatUs = 400_000L,
            queueMax = 240,
            lowLatencyHint = false
        ),
        Profile(
            level = 3,
            label = "Ổn định (~4s)",
            shortLabel = "Ổn định",
            desc = "Keyframe 2s, đệm lớn — chống giật tốt nhất khi dùng 4G / mạng yếu",
            iFrameSec = 2.0f,
            repeatUs = 500_000L,
            queueMax = 500,
            lowLatencyHint = false
        )
    )

    const val DEFAULT_LEVEL = 1
    private const val PREF = "cf_tunnel"
    private const val KEY_LEVEL = "ts_latency_level"

    @JvmStatic
    fun get(level: Int): Profile = PROFILES[level.coerceIn(0, PROFILES.lastIndex)]

    @JvmStatic
    fun loadLevel(context: Context): Int =
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .getInt(KEY_LEVEL, DEFAULT_LEVEL)
            .coerceIn(0, PROFILES.lastIndex)

    @JvmStatic
    fun saveLevel(context: Context, level: Int) {
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_LEVEL, level.coerceIn(0, PROFILES.lastIndex))
            .apply()
    }
}

/**
 * Quản lý tiến trình cloudflared (libcloudflared.so) tích hợp sẵn trong APK
 * để mở cổng MPEG-TS cục bộ ra ngoài. Dùng chung giữa "Phát luồng màn hình" và "Studio Live (OBS)".
 *
 * 3 chế độ:
 *  - quick : Cloudflare Quick Tunnel (không cần tài khoản) -> URL ngẫu nhiên *.trycloudflare.com
 *  - login : cloudflared tunnel login (đăng nhập trình duyệt một lần, không cần Zero Trust dashboard)
 *            rồi tự tạo Named Tunnel + DNS CNAME cho tên miền riêng (mặc định live.sanq.fun)
 *  - token : Named Tunnel qua Tunnel Token của Zero Trust
 */
object CloudflareTunnel {
    const val DEFAULT_DOMAIN = "live.sanq.fun"
    const val MODE_QUICK = "quick"
    const val MODE_LOGIN = "login"
    const val MODE_TOKEN = "token"
    private const val PREF = "cf_tunnel"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_MODE = "mode"
    private const val KEY_DOMAIN = "domain"
    private const val KEY_TOKEN = "token"
    private const val KEY_PROTO = "protocol"
    private const val KEY_TUNNEL_NAME = "login_tunnel_name"

    @JvmField
    val PROTOCOLS = arrayOf("http2", "auto", "quic")

    @JvmField
    val MODES = arrayOf(MODE_QUICK, MODE_LOGIN, MODE_TOKEN)

    private val QUICK_URL_REGEX = Regex("https://[a-zA-Z0-9-]+\\.trycloudflare\\.com")
    private val LOGIN_URL_REGEX = Regex("https://[^\\s\"']*argotunnel[^\\s\"']*")
    private val ANSI_REGEX = Regex("\\u001B\\[[0-9;]*[A-Za-z]")

    data class Config(
        val enabled: Boolean = false,
        val mode: String = MODE_LOGIN,
        val domain: String = DEFAULT_DOMAIN,
        val token: String = "",
        val protocol: String = "http2"
    ) {
        fun cleanDomain(): String {
            val d = domain.trim()
                .removePrefix("https://")
                .removePrefix("http://")
                .trimEnd('/')
                .substringBefore('/')
            return d.ifBlank { DEFAULT_DOMAIN }
        }

        fun isQuick(): Boolean = mode == MODE_QUICK

        fun isLogin(): Boolean = mode == MODE_LOGIN

        fun publicTsUrl(): String =
            if (isQuick()) "" else "https://${cleanDomain()}/live.ts"
    }

    enum class Status {
        STOPPED,
        CONNECTING,
        WAITING_LOGIN,
        CONNECTED,
        ERROR
    }

    data class State(
        val status: Status = Status.STOPPED,
        val message: String = "Chưa chạy",
        val publicUrl: String = "",
        val ownerTag: String? = null,
        val loginUrl: String = ""
    ) {
        val isRunning: Boolean
            get() = status == Status.CONNECTING || status == Status.WAITING_LOGIN || status == Status.CONNECTED
    }

    interface Listener {
        fun onTunnelState(state: State)
    }

    private val main = Handler(Looper.getMainLooper())
    private val _state = MutableStateFlow(State())
    val stateFlow: StateFlow<State> = _state.asStateFlow()
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<Listener>()

    @Volatile
    private var process: Process? = null
    @Volatile
    private var owner: String? = null
    @Volatile
    private var currentPort: Int = 0
    @Volatile
    private var stopping = false
    @Volatile
    private var generation = 0
    private var readerThread: Thread? = null
    private var setupThread: Thread? = null

    @JvmStatic
    fun addListener(l: Listener) {
        listeners.addIfAbsent(l)
        l.onTunnelState(_state.value)
    }

    @JvmStatic
    fun removeListener(l: Listener) {
        listeners.remove(l)
    }

    @JvmStatic
    fun currentState(): State = _state.value

    @JvmStatic
    fun isRunning(): Boolean = _state.value.isRunning

    @JvmStatic
    fun loadConfig(context: Context): Config {
        val sp = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val proto = sp.getString(KEY_PROTO, "http2") ?: "http2"
        val mode = sp.getString(KEY_MODE, MODE_LOGIN) ?: MODE_LOGIN
        return Config(
            enabled = sp.getBoolean(KEY_ENABLED, false),
            mode = normalizeMode(mode),
            domain = sp.getString(KEY_DOMAIN, DEFAULT_DOMAIN) ?: DEFAULT_DOMAIN,
            token = sp.getString(KEY_TOKEN, "") ?: "",
            protocol = if (proto in PROTOCOLS) proto else "http2"
        )
    }

    private fun normalizeMode(mode: String): String =
        if (mode == MODE_QUICK || mode == MODE_TOKEN || mode == MODE_LOGIN) mode else MODE_LOGIN

    @JvmStatic
    fun saveConfig(context: Context, config: Config) {
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_ENABLED, config.enabled)
            .putString(KEY_MODE, normalizeMode(config.mode))
            .putString(KEY_DOMAIN, config.cleanDomain())
            .putString(KEY_TOKEN, sanitizeToken(config.token))
            .putString(KEY_PROTO, if (config.protocol in PROTOCOLS) config.protocol else "http2")
            .apply()
    }

    @JvmStatic
    fun saveEnabled(context: Context, enabled: Boolean) {
        saveConfig(context, loadConfig(context).copy(enabled = enabled))
    }

    @JvmStatic
    fun saveMode(context: Context, mode: String) {
        saveConfig(context, loadConfig(context).copy(mode = mode))
    }

    @JvmStatic
    fun saveDomain(context: Context, domain: String) {
        saveConfig(context, loadConfig(context).copy(domain = domain))
    }

    @JvmStatic
    fun saveToken(context: Context, token: String) {
        saveConfig(context, loadConfig(context).copy(token = token))
    }

    @JvmStatic
    fun saveProtocol(context: Context, protocol: String) {
        saveConfig(context, loadConfig(context).copy(protocol = protocol))
    }

    @JvmStatic
    fun binaryFile(context: Context): File =
        File(context.applicationInfo.nativeLibraryDir, "libcloudflared.so")

    @JvmStatic
    fun isBinaryAvailable(context: Context): Boolean = binaryFile(context).exists()

    @JvmStatic
    fun sanitizeToken(raw: String): String {
        var s = raw.trim()
        // Nếu người dùng dán cả lệnh cài từ Cloudflare dashboard -> tự tách lấy token
        val marker = "--token"
        val idx = s.indexOf(marker)
        if (idx >= 0) {
            s = s.substring(idx + marker.length).trim()
        }
        s = s.trim('"', '\'', '`', ' ', '\t', '\r', '\n')
        return s.substringBefore(' ').substringBefore('\n').substringBefore('\r').trim()
    }

    private fun tunnelName(context: Context): String {
        val sp = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        var name = sp.getString(KEY_TUNNEL_NAME, "") ?: ""
        if (name.isBlank()) {
            name = "myseng-" + java.util.UUID.randomUUID().toString().replace("-", "").take(8)
            sp.edit().putString(KEY_TUNNEL_NAME, name).apply()
        }
        return name
    }

    private fun ensureCaBundle(context: Context): File? {
        val dest = File(context.filesDir, "cacert.pem")
        if (dest.exists() && dest.length() > 1024) return dest
        return runCatching {
            context.assets.open("cacert.pem").use { input ->
                dest.outputStream().use { output -> input.copyTo(output) }
            }
            dest
        }.getOrNull()
    }

    private fun buildProcess(context: Context, bin: File, args: List<String>): ProcessBuilder {
        val pb = ProcessBuilder(args).redirectErrorStream(true)
        val env = pb.environment()
        env["HOME"] = context.filesDir.absolutePath
        env["TMPDIR"] = context.cacheDir.absolutePath
        // Binary Go GOOS=linux không tự đọc kho CA của Android -> chỉ định rõ CA bundle + thư mục CA hệ thống.
        val caFile = ensureCaBundle(context)
        if (caFile != null) {
            env["SSL_CERT_FILE"] = caFile.absolutePath
        }
        env["SSL_CERT_DIR"] = "/apex/com.android.conscrypt/cacerts:/system/etc/security/cacerts:/data/misc/keychain/certs-added"
        return pb
    }

    @JvmStatic
    @Synchronized
    fun start(context: Context, ownerTag: String = "manual", localPort: Int = 8080): Boolean {
        val cfg = loadConfig(context)
        val quick = cfg.isQuick()
        val login = cfg.isLogin()
        val fixedUrl = cfg.publicTsUrl()
        val token = sanitizeToken(cfg.token)
        if (cfg.mode == MODE_TOKEN && token.isEmpty()) {
            emit(State(Status.ERROR, "Chưa nhập Cloudflare Tunnel Token (hoặc chuyển sang Quick / Đăng nhập)", fixedUrl, null))
            return false
        }
        val bin = binaryFile(context)
        if (!bin.exists()) {
            emit(State(Status.ERROR, "Thiếu libcloudflared.so (chỉ đóng gói cho thiết bị ARM64)", fixedUrl, null))
            return false
        }
        if (setupThread?.isAlive == true) {
            if (currentPort == localPort) {
                owner = ownerTag
                emit(_state.value.copy(ownerTag = ownerTag))
                return true
            }
            stop()
        }
        if (process != null) {
            if (currentPort == localPort) {
                owner = ownerTag
                emit(_state.value.copy(ownerTag = ownerTag))
                return true
            }
            stop()
        }

        if (login) {
            return startLogin(context, ownerTag, localPort, cfg, bin, fixedUrl)
        }

        val gen: Int
        synchronized(this) {
            gen = ++generation
            stopping = false
            owner = ownerTag
            currentPort = localPort
        }
        emit(
            State(
                Status.CONNECTING,
                if (quick) "Đang tạo Quick Tunnel…" else "Đang mở Cloudflare Tunnel…",
                fixedUrl,
                ownerTag
            )
        )

        return try {
            val cmd = mutableListOf(
                bin.absolutePath,
                "tunnel",
                "--no-autoupdate",
                "--protocol", cfg.protocol
            )
            if (quick) {
                cmd += listOf("--url", "http://127.0.0.1:$localPort")
            } else {
                cmd += listOf("run", "--token", token)
            }
            val p = buildProcess(context, bin, cmd).start()
            process = p
            startLogReader(p, gen, quick, fixedUrl, ownerTag)
            true
        } catch (e: Exception) {
            process = null
            owner = null
            currentPort = 0
            emit(State(Status.ERROR, "Không chạy được cloudflared: ${e.message}", fixedUrl, null))
            false
        }
    }

    private fun startLogin(
        context: Context,
        ownerTag: String,
        localPort: Int,
        cfg: Config,
        bin: File,
        fixedUrl: String
    ): Boolean {
        val gen: Int
        synchronized(this) {
            gen = ++generation
            stopping = false
            owner = ownerTag
            currentPort = localPort
        }
        emit(State(Status.CONNECTING, "Đang chuẩn bị Cloudflare Tunnel…", fixedUrl, ownerTag))
        val t = Thread({
            loginSetupWorker(context, gen, ownerTag, localPort, cfg, bin, fixedUrl)
        }, "cf-login-setup").apply {
            isDaemon = true
        }
        setupThread = t
        t.start()
        return true
    }

    private fun alive(gen: Int): Boolean = !stopping && generation == gen

    private fun loginSetupWorker(
        context: Context,
        gen: Int,
        ownerTag: String,
        localPort: Int,
        cfg: Config,
        bin: File,
        fixedUrl: String
    ) {
        try {
            val home = context.filesDir
            val cfDir = File(home, ".cloudflared")
            if (!cfDir.exists()) cfDir.mkdirs()
            val cert = File(cfDir, "cert.pem")

            if (!cert.exists()) {
                if (!alive(gen)) return
                emit(State(Status.CONNECTING, "Đang tạo liên kết đăng nhập Cloudflare…", fixedUrl, ownerTag))
                val p = buildProcess(
                    context, bin,
                    listOf(bin.absolutePath, "tunnel", "login")
                ).start()
                synchronized(this) {
                    if (!alive(gen)) {
                        runCatching { p.destroy() }
                        return
                    }
                    process = p
                }
                var loginUrl = ""
                var lastLine = ""
                try {
                    BufferedReader(InputStreamReader(p.inputStream)).use { br ->
                        var line = br.readLine()
                        while (line != null) {
                            if (!alive(gen)) {
                                runCatching { p.destroy() }
                                return
                            }
                            val clean = ANSI_REGEX.replace(line, "").trim()
                            val m = LOGIN_URL_REGEX.find(clean)
                            if (m != null && loginUrl.isEmpty()) {
                                loginUrl = m.value.trim().trimEnd(',', '.', ')')
                                emit(
                                    State(
                                        Status.WAITING_LOGIN,
                                        "Mở URL đăng nhập Cloudflare trong trình duyệt để cấp quyền…",
                                        fixedUrl,
                                        ownerTag,
                                        loginUrl
                                    )
                                )
                            } else if (clean.contains("ERR ", ignoreCase = false) || clean.contains("failed", ignoreCase = true)) {
                                lastLine = clean.substringAfter("ERR ").take(180)
                                if (loginUrl.isEmpty()) {
                                    emit(State(Status.CONNECTING, lastLine, fixedUrl, ownerTag))
                                }
                            }
                            line = br.readLine()
                        }
                    }
                } catch (_: Exception) {
                }
                runCatching { p.waitFor() }
                synchronized(this) {
                    if (process === p) process = null
                }
                if (!alive(gen)) return
                if (!cert.exists()) {
                    val msg = if (lastLine.isNotBlank())
                        "Đăng nhập Cloudflare chưa hoàn tất: $lastLine"
                    else
                        "Đăng nhập Cloudflare chưa hoàn tất (không tìm thấy cert.pem)"
                    emit(State(Status.ERROR, msg, fixedUrl, ownerTag))
                    return
                }
            }

            if (!alive(gen)) return
            emit(State(Status.CONNECTING, "Đang tạo tunnel & DNS cho ${cfg.cleanDomain()}…", fixedUrl, ownerTag))

            val name = tunnelName(context)
            val cmd = listOf(
                bin.absolutePath,
                "tunnel",
                "--no-autoupdate",
                "--protocol", cfg.protocol,
                "--name", name,
                "--hostname", cfg.cleanDomain(),
                "--overwrite-dns",
                "--url", "http://127.0.0.1:$localPort"
            )
            val p = buildProcess(context, bin, cmd).start()
            synchronized(this) {
                if (!alive(gen)) {
                    runCatching { p.destroy() }
                    return
                }
                process = p
            }
            startLogReader(p, gen, false, fixedUrl, ownerTag)
        } catch (e: Exception) {
            if (alive(gen)) {
                emit(State(Status.ERROR, "Lỗi đăng nhập/tunnel: ${e.message}", fixedUrl, ownerTag))
            }
        }
    }

    private fun startLogReader(
        p: Process,
        gen: Int,
        quick: Boolean,
        fixedUrl: String,
        ownerTag: String
    ) {
        readerThread = Thread({
            var lastErr: String? = null
            var quickUrl: String = quickUrlFromState()
            var connected = false
            try {
                BufferedReader(InputStreamReader(p.inputStream)).use { br ->
                    var line = br.readLine()
                    while (line != null) {
                        val clean = ANSI_REGEX.replace(line, "")
                        if (quick) {
                            val m = QUICK_URL_REGEX.find(clean)
                            if (m != null) {
                                val found = m.value
                                if (found != quickUrl) {
                                    quickUrl = found
                                    if (connected) {
                                        emit(State(Status.CONNECTED, "Đã kết nối · $found", found, ownerTag))
                                    } else {
                                        emit(State(Status.CONNECTING, "Đang kết nối · $found", found, ownerTag))
                                    }
                                }
                            } else if (clean.contains("Registered tunnel connection", ignoreCase = true)) {
                                connected = true
                                lastErr = null
                                val u = quickUrl
                                emit(
                                    State(
                                        Status.CONNECTED,
                                        if (u.isNotEmpty()) "Đã kết nối · $u" else "Đã kết nối · đang lấy URL…",
                                        u,
                                        ownerTag
                                    )
                                )
                            } else if (clean.contains("ERR ", ignoreCase = false)) {
                                val msg = clean.substringAfter("ERR ").take(160)
                                lastErr = msg
                                if (_state.value.status != Status.CONNECTED) {
                                    emit(State(Status.CONNECTING, "Lỗi: $msg", quickUrl, ownerTag))
                                }
                            }
                        } else {
                            when {
                                clean.contains("Registered tunnel connection", ignoreCase = true) -> {
                                    connected = true
                                    lastErr = null
                                    emit(State(Status.CONNECTED, "Đã kết nối · $fixedUrl", fixedUrl, ownerTag))
                                }
                                clean.contains("Provided Tunnel token is not valid", ignoreCase = true) ||
                                    clean.contains("Unauthorized", ignoreCase = true) -> {
                                    lastErr = "Token không hợp lệ hoặc đã bị thu hồi"
                                    emit(State(Status.ERROR, lastErr!!, fixedUrl, ownerTag))
                                }
                                clean.contains("ERR ", ignoreCase = false) -> {
                                    val msg = clean.substringAfter("ERR ").take(160)
                                    lastErr = msg
                                    if (!connected) {
                                        emit(State(Status.CONNECTING, "Lỗi: $msg", fixedUrl, ownerTag))
                                    }
                                }
                            }
                        }
                        line = br.readLine()
                    }
                }
            } catch (_: Exception) {
            } finally {
                val code = runCatching { p.waitFor() }.getOrDefault(-1)
                synchronized(this@CloudflareTunnel) {
                    if (process === p && generation == gen) {
                        process = null
                        owner = null
                        currentPort = 0
                        val url = if (quick) quickUrl else fixedUrl
                        if (!stopping && connected) {
                            emit(State(Status.ERROR, "Tunnel đã dừng (mã $code)", url, null))
                        } else if (!stopping) {
                            val msg = lastErr ?: "Tunnel đã dừng (mã $code)"
                            emit(State(Status.ERROR, msg, url, null))
                        } else {
                            emit(State(Status.STOPPED, "Đã tắt Tunnel", url, null))
                        }
                    }
                }
            }
        }, "cf-tunnel-log").apply {
            isDaemon = true
            start()
        }
    }

    private fun quickUrlFromState(): String {
        val u = _state.value.publicUrl
        return if (u.contains("trycloudflare.com")) u else ""
    }

    @JvmStatic
    @Synchronized
    fun stopIfOwner(ownerTag: String) {
        if (owner == ownerTag) stop()
    }

    @JvmStatic
    @Synchronized
    fun stop() {
        stopping = true
        generation++
        val p = process
        process = null
        owner = null
        currentPort = 0
        if (p != null) {
            runCatching { p.destroy() }
            Thread {
                try {
                    Thread.sleep(500)
                    if (p.isAlive) p.destroyForcibly()
                } catch (_: Exception) {
                }
            }.start()
        }
        val cur = _state.value.publicUrl
        val url = if (cur.contains("trycloudflare.com")) "" else cur
        emit(State(Status.STOPPED, "Đã tắt Tunnel", url, null))
    }

    private fun emit(newState: State) {
        _state.value = newState
        main.post {
            for (l in listeners) {
                runCatching { l.onTunnelState(newState) }
            }
        }
    }
}
