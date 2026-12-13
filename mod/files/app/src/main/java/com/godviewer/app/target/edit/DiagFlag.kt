package com.godviewer.app.target.edit

import android.content.Context
import com.godviewer.app.shared.GvLog

/**
 * 目标进程内的「诊断日志」开关。
 *
 * 由宿主「设置 → 更多 → 诊断日志」开关通过广播下发（[com.godviewer.app.shared.control.HostControlBridge.ACTION_DIAG_STATE]），
 * 状态持久化在目标应用自己的私有 SharedPreferences 里，进程重启后仍生效。
 * 只影响 [GvLog.diag] 的输出（[GV-EDIT-DIAG] 那批高频日志），普通日志不受影响。
 */
object DiagFlag {

    private const val TAG = "DiagFlag"
    private const val PREFS = "godviewer_target"
    private const val KEY = "diag_log_enabled"

    @Volatile
    private var app: Context? = null

    @Volatile
    private var mem = false

    /** 进程启动时调用：读取上次保存的开关状态 */
    fun attach(context: Context) {
        app = context.applicationContext
        mem = runCatching {
            context.applicationContext
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY, false)
        }.getOrDefault(false)
        GvLog.diagEnabled = mem
        GvLog.d(TAG, "attach diag=$mem")
    }

    fun isEnabled(): Boolean = mem

    fun set(enabled: Boolean) {
        mem = enabled
        GvLog.diagEnabled = enabled
        runCatching {
            app?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                ?.edit()?.putBoolean(KEY, enabled)?.apply()
        }
        GvLog.i(TAG, "diag $enabled")
    }

    fun toggle(): Boolean {
        val on = !mem
        set(on)
        return on
    }
}
