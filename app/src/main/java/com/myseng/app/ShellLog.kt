package com.myseng.app

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

object ShellLog {
    val lines = MutableStateFlow<List<String>>(emptyList())
    fun add(text: String) {
        val time = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        lines.update { (listOf("$time  $text") + it).take(300) }
    }
}

/** Ghi lại mọi lệnh gửi qua Shizuku cùng kết quả. */
class LoggingShell(private val real: IShell) : IShell.Stub() {
    override fun destroy() = real.destroy()
    override fun exec(cmd: String): String = try {
        real.exec(cmd).also { ShellLog.add("✓ $cmd" + if (it.isEmpty()) "" else "\n$it") }
    } catch (e: Exception) {
        ShellLog.add("✗ $cmd\n${e.message}")
        throw e
    }
}
