package com.godviewer.app.target.edit

import com.godviewer.app.shared.GvLog

/**
 * 目标进程内的「诊断日志」开关（默认关闭）。
 *
 * 开启方式：**600ms 内连按两次音量上键** → 开启 30 分钟（Toast 提示），
 * 到期自动关闭；再次双击可提前关闭。
 *
 * 只影响 [GvLog.diag] 的输出（[GV-EDIT-DIAG] 那批高频日志），
 * 不影响普通运行日志。
 */
object DiagFlag {

    private const val TAG = "DiagFlag"
    private const val WINDOW_MS = 30 * 60 * 1000L

    @Volatile
    private var until = 0L

    fun isEnabled(): Boolean = System.currentTimeMillis() < until

    fun toggle(): Boolean {
        val on = !isEnabled()
        until = if (on) System.currentTimeMillis() + WINDOW_MS else 0L
        GvLog.diagEnabled = on
        GvLog.i(TAG, "diag " + (if (on) "enabled 30min" else "disabled"))
        return on
    }

    /** 进程启动时把全局出口对齐到本开关状态（默认关） */
    fun apply() {
        GvLog.diagEnabled = isEnabled()
    }
}
