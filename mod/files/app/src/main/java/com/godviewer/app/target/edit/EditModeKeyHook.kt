package com.godviewer.app.target.edit

import android.app.Activity
import android.os.SystemClock
import android.view.KeyEvent
import com.godviewer.app.shared.AndroidAppCompat
import com.godviewer.app.shared.GvLog
import com.godviewer.app.target.hook.GvHook
import com.godviewer.app.target.hook.GvMethodHook
import com.godviewer.app.target.hook.MethodHookParam

/**
 * 目标进程内的「编辑模式」快捷开关：**600ms 内连按两次音量下键** 切换编辑模式。
 *
 * 为什么需要它：宿主通知上的按钮依赖宿主进程存活 + PendingIntent 有效。
 * 某些 ROM（MIUI 等）在清理后台时会 force-stop 宿主，通知还在但按钮点不动，
 * 这时就完全没法进/出编辑模式。这个入口跑在目标 app 自己的进程里，
 * 不受宿主状态影响，永远可用。
 *
 * 不消费按键：音量本身照常变化，只是"第二次"被我们识别为手势。
 */
object EditModeKeyHook {

    private const val TAG = "EditKey"
    private const val DOUBLE_TAP_MS = 600L

    /**
     * 音量键手势总开关。
     *
     * 已按用户要求关闭（双击音量下切编辑模式 / 双击音量上切诊断日志都容易误触）。
     * 置回 true 即可恢复，代码保留。
     */
    private const val ENABLED = false

    @Volatile
    private var installed = false

    @Volatile
    private var lastDownAt = 0L

    @Volatile
    private var lastUpAt = 0L

    fun installIfNeeded() {
        if (!ENABLED) return
        if (installed) return
        val handle = GvHook.findAndHookMethod(
            Activity::class.java,
            "dispatchKeyEvent",
            object : GvMethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    runCatching { handleKey(param) }
                        .onFailure { GvLog.e(TAG, "key hook failed", it) }
                }
            },
            KeyEvent::class.java,
        )
        if (handle != null) {
            installed = true
            GvLog.i(TAG, "double-volume-down hook installed")
        }
    }

    private fun handleKey(param: MethodHookParam) {
        val event = param.args.getOrNull(0) as? KeyEvent ?: return
        if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount > 0) return
        val now = SystemClock.uptimeMillis()
        when (event.keyCode) {
            // 双击音量下：切换编辑模式（受模块总开关约束）
            KeyEvent.KEYCODE_VOLUME_DOWN -> {
                if (!ModuleGate.isEnabled()) return
                if (lastDownAt != 0L && now - lastDownAt in 1..DOUBLE_TAP_MS) {
                    lastDownAt = 0L
                    val on = EditMode.toggle()
                    toast(if (on) "GodViewer：编辑模式已开启" else "GodViewer：编辑模式已关闭")
                    GvLog.i(TAG, "double volume-down -> edit=$on")
                } else {
                    lastDownAt = now
                }
            }
            // 双击音量上：切换「诊断日志」开关（默认关，开 30 分钟）
            KeyEvent.KEYCODE_VOLUME_UP -> {
                if (lastUpAt != 0L && now - lastUpAt in 1..DOUBLE_TAP_MS) {
                    lastUpAt = 0L
                    val on = DiagFlag.toggle()
                    toast(if (on) "GodViewer：诊断日志已开启 30 分钟" else "GodViewer：诊断日志已关闭")
                } else {
                    lastUpAt = now
                }
            }
        }
    }

    private fun toast(msg: String) {
        runCatching {
            val app = AndroidAppCompat.currentApplication() ?: return
            android.widget.Toast.makeText(app, msg, android.widget.Toast.LENGTH_SHORT).show()
        }
    }
}
