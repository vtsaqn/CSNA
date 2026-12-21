package com.myseng.app

private const val PKGS = "angle_gl_driver_selection_pkgs"
private const val VALUES = "angle_gl_driver_selection_values"

/** Android lưu lựa chọn thành 2 danh sách song song: gói và driver. */
object Angle {
    fun read(sh: IShell): Map<String, String> {
        fun list(key: String) = sh.exec("settings get global $key")
            .takeIf { it != "null" && it.isNotBlank() }?.split(",") ?: emptyList()
        return list(PKGS).zip(list(VALUES)).toMap()
    }

    fun set(sh: IShell, pkg: String, on: Boolean) {
        val map = read(sh).toMutableMap()
        map[pkg] = if (on) "angle" else "native"
        sh.exec("settings put global $PKGS '${map.keys.joinToString(",")}'")
        sh.exec("settings put global $VALUES '${map.values.joinToString(",")}'")
    }

    fun reset(sh: IShell) {
        sh.exec("settings delete global $PKGS")
        sh.exec("settings delete global $VALUES")
    }
}
