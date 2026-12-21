package com.myseng.app

/** Lệnh hiệu năng. Máy không hỗ trợ thì trả về false, không làm hỏng việc bật ANGLE. */
object Perf {
    fun game(sh: IShell, pkg: String, on: Boolean) = runCatching {
        sh.exec("cmd game mode ${if (on) "performance" else "standard"} $pkg")
    }.isSuccess

    // Áp dụng cho cả máy, mất sau khi khởi động lại.
    fun fixed(sh: IShell, on: Boolean) = runCatching {
        sh.exec("cmd power set-fixed-performance-mode-enabled $on")
    }.isSuccess
}
