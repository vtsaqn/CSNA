package com.myseng.app

import kotlin.system.exitProcess

/** Chạy trong tiến trình Shizuku, có quyền shell (adb). */
class ShellService : IShell.Stub() {
    override fun destroy() = exitProcess(0)

    override fun exec(cmd: String): String {
        val p = ProcessBuilder("sh", "-c", cmd).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText().trim()
        check(p.waitFor() == 0) { out }
        return out
    }
}
