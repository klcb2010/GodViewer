package com.godviewer.app.target.edit

import com.godviewer.app.shared.GvLog

/**
 * 「模块总开关」在目标进程内的镜像（只运行在被注入的目标进程）。
 *
 * 目标进程读不到宿主的 SharedPreferences，开关状态由宿主经
 * [com.godviewer.app.shared.control.HostControlBridge.ACTION_MODULE_STATE] 广播同步；
 * 进程冷启动且尚未收到广播时默认开启（与宿主默认值一致）。
 *
 * 关闭时：
 * - 立即退出编辑模式（红框 / 选中高亮 / 触摸拦截一并收起，见 [EditMode]）
 * - [com.godviewer.app.target.hook.hookers.ActivityLifecycleHooker] 的规则回放直接跳过
 *
 * 注意：已应用的规则效果不会因为关闭总开关而逐个还原（与「删除规则」语义不同），
 * 需要复原界面时走宿主的撤销 / 删除规则。
 */
object ModuleGate {

    private const val TAG = "ModuleGate"

    @Volatile
    private var enabled: Boolean = true

    fun isEnabled(): Boolean = enabled

    fun setEnabled(value: Boolean) {
        val changed = enabled != value
        enabled = value
        if (!changed) return
        GvLog.i(TAG, "module enabled -> $value")
        if (!value) {
            // 关闭总开关：立刻收起编辑模式（含红框与选中高亮）
            runCatching { EditMode.setEnabled(false) }
                .onFailure { GvLog.e(TAG, "exit edit mode on module disable failed", it) }
        }
    }
}
