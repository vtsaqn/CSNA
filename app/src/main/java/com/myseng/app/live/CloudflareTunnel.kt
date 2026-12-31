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
 * để mở cổng MPEG-TS cục bộ ra tên miền riêng (mặc định: live.sanq.fun).
 * Dùng chung giữa "Phát luồng màn hình" và "Studio Live (OBS)".
 */
object CloudflareTunnel {
    const val DEFAULT_DOMAIN = "live.sanq.fun"
    const val MODE_QUICK = "quick"
    const val MODE_TOKEN = "token"
    private const val PREF = "cf_tunnel"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_MODE = "mode"
    private const val KEY_DOMAIN = "domain"
    private const val KEY_TOKEN = "token"
    private const val KEY_PROTO = "protocol"

    @JvmField
    val PROTOCOLS = arrayOf("http2", "auto", "quic")

    @JvmField
    val MODES = arrayOf(MODE_QUICK, MODE_TOKEN)

    private val QUICK_URL_REGEX = Regex("https://[a-zA-Z0-9-]+\\.trycloudflare\\.com")

    data class Config(
        val enabled: Boolean = false,
        val mode: String = MODE_QUICK,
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

        fun isQuick(): Boolean = mode != MODE_TOKEN

        fun publicTsUrl(): String =
            if (isQuick()) "" else "https://${cleanDomain()}/live.ts"
    }

    enum class Status {
        STOPPED,
        CONNECTING,
        CONNECTED,
        ERROR
    }

    data class State(
        val status: Status = Status.STOPPED,
        val message: String = "Chưa chạy",
        val publicUrl: String = "",
        val ownerTag: String? = null
    ) {
        val isRunning: Boolean get() = status == Status.CONNECTING || status == Status.CONNECTED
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
    private var readerThread: Thread? = null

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
        val mode = sp.getString(KEY_MODE, MODE_QUICK) ?: MODE_QUICK
        return Config(
            enabled = sp.getBoolean(KEY_ENABLED, false),
            mode = if (mode == MODE_TOKEN) MODE_TOKEN else MODE_QUICK,
            domain = sp.getString(KEY_DOMAIN, DEFAULT_DOMAIN) ?: DEFAULT_DOMAIN,
            token = sp.getString(KEY_TOKEN, "") ?: "",
            protocol = if (proto in PROTOCOLS) proto else "http2"
        )
    }

    @JvmStatic
    fun saveConfig(context: Context, config: Config) {
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_ENABLED, config.enabled)
            .putString(KEY_MODE, if (config.mode == MODE_TOKEN) MODE_TOKEN else MODE_QUICK)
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

    @JvmStatic
    @Synchronized
    fun start(context: Context, ownerTag: String = "manual", localPort: Int = 8080): Boolean {
        val cfg = loadConfig(context)
        val quick = cfg.isQuick()
        val fixedUrl = cfg.publicTsUrl()
        val token = sanitizeToken(cfg.token)
        if (!quick && token.isEmpty()) {
            emit(State(Status.ERROR, "Chưa nhập Cloudflare Tunnel Token (hoặc chuyển sang Quick Tunnel)", fixedUrl, null))
            return false
        }
        val bin = binaryFile(context)
        if (!bin.exists()) {
            emit(State(Status.ERROR, "Thiếu libcloudflared.so (chỉ đóng gói cho thiết bị ARM64)", fixedUrl, null))
            return false
        }
        if (process != null) {
            if (currentPort == localPort) {
                owner = ownerTag
                val cur = _state.value
                emit(cur.copy(ownerTag = ownerTag))
                return true
            }
            stop()
        }

        stopping = false
        owner = ownerTag
        currentPort = localPort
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
            val pb = ProcessBuilder(cmd).redirectErrorStream(true)
            pb.environment()["HOME"] = context.filesDir.absolutePath
            pb.environment()["TMPDIR"] = context.cacheDir.absolutePath
            val p = pb.start()
            process = p

            readerThread = Thread({
                var lastErr: String? = null
                var quickUrl: String = quickUrlFromState()
                var connected = false
                try {
                    BufferedReader(InputStreamReader(p.inputStream)).use { br ->
                        var line = br.readLine()
                        while (line != null) {
                            when {
                                quick -> {
                                    val m = QUICK_URL_REGEX.find(line)
                                    if (m != null) {
                                        val found = m.value
                                        if (found != quickUrl) {
                                            quickUrl = found
                                            if (connected) {
                                                emit(State(Status.CONNECTED, "Đã kết nối · $found", found, owner))
                                            } else {
                                                emit(State(Status.CONNECTING, "Đang kết nối · $found", found, owner))
                                            }
                                        }
                                    } else if (line.contains("Registered tunnel connection", ignoreCase = true)) {
                                        connected = true
                                        lastErr = null
                                        val u = quickUrl
                                        emit(
                                            State(
                                                Status.CONNECTED,
                                                if (u.isNotEmpty()) "Đã kết nối · $u" else "Đã kết nối · đang lấy URL…",
                                                u,
                                                owner
                                            )
                                        )
                                    } else if (line.contains("ERR ", ignoreCase = false)) {
                                        val msg = line.substringAfter("ERR ").take(140)
                                        lastErr = msg
                                        if (_state.value.status != Status.CONNECTED) {
                                            emit(State(Status.CONNECTING, "Lỗi: $msg", quickUrl, owner))
                                        }
                                    }
                                }
                                line.contains("Registered tunnel connection", ignoreCase = true) -> {
                                    emit(State(Status.CONNECTED, "Đã kết nối · $fixedUrl", fixedUrl, owner))
                                }
                                line.contains("Provided Tunnel token is not valid", ignoreCase = true) ||
                                    line.contains("Unauthorized", ignoreCase = true) -> {
                                    lastErr = "Token không hợp lệ hoặc đã bị thu hồi"
                                    emit(State(Status.ERROR, lastErr!!, fixedUrl, owner))
                                }
                                line.contains("ERR ", ignoreCase = false) -> {
                                    val msg = line.substringAfter("ERR ").take(140)
                                    lastErr = msg
                                    if (_state.value.status != Status.CONNECTED) {
                                        emit(State(Status.CONNECTING, "Lỗi: $msg", fixedUrl, owner))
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
                        if (process === p) {
                            process = null
                            owner = null
                            currentPort = 0
                            val url = if (quick) quickUrl else fixedUrl
                            if (!stopping) {
                                val msg = lastErr ?: "Tunnel đã dừng (mã $code)"
                                emit(State(Status.ERROR, msg, url, null))
                            } else {
                                emit(State(Status.STOPPED, "Đã tắt Tunnel", url, null))
                            }
                        }
                    }
                }
            }, "cf-tunnel-log").apply { isDaemon = true; start() }
            true
        } catch (e: Exception) {
            process = null
            owner = null
            currentPort = 0
            emit(State(Status.ERROR, "Không chạy được cloudflared: ${e.message}", fixedUrl, null))
            false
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
