package com.godviewer.app.target.edit

import android.app.Activity
import android.app.Application
import com.godviewer.app.shared.GvLog
import com.godviewer.app.shared.control.HostControlBridge
import com.godviewer.app.target.diag.TargetCrashProbe
import com.godviewer.app.target.flutter.FlutterBridge
import com.godviewer.app.target.flutter.FlutterPickBar
import com.godviewer.app.target.hook.hookers.ActivityLifecycleHooker

/**
 * 编辑模式开关（只运行在被注入的目标进程内）。
 *
 * **每次启动默认关闭。** 仅宿主控制通知（或目标侧弹窗）触发后进入编辑。
 *
 * 未开启时模块不得改写目标触摸 / clickable / ListenerInfo
 * （仅勾选 LSPosed 作用域也应可正常使用地图等应用）。
 *
 * 开关语义：
 * - [toggle]：目标端按自己的真实状态翻转（宿主按钮/通知点击走这里，
 *   避免宿主缓存状态过期导致「点了没反应」）；
 * - [setEnabled]：明确设置，且**幂等**——状态没变化时也会重挂 hook、刷新所有存活
 *   Activity、重画红框，用于 Activity 重建 / hook 丢失 / 连续点击同一按钮的场景；
 * - 总开关 [ModuleGate] 关闭时拒绝重新进入编辑模式。
 */
object EditMode {

    private var app: Application? = null

    @Volatile
    private var enabled: Boolean = false

    fun init(app: Application) {
        this.app = app
        enabled = false
    }

    fun isEnabled(): Boolean = enabled

    /**
     * 翻转编辑模式，返回翻转后的状态。
     * 目标进程内的真实状态是唯一权威，宿主侧缓存只用于展示。
     */
    fun toggle(): Boolean {
        runCatching { setEnabled(!enabled) }
            .onFailure { GvLog.e(TAG, "toggle failed", it) }
        return enabled
    }

    fun setEnabled(value: Boolean) {
        val diagT0 = System.currentTimeMillis()
        val diagBefore = enabled
        runCatching {
            runCatching {
                val r = ActivityLifecycleHooker.resumedActivity()
                GvLog.diag(
                TAG,
                "[GV-EDIT-DIAG] edit.setEnabled.in value=" + value +
                    " before=" + diagBefore + " module=" + ModuleGate.isEnabled() +
                    " resumed=" + r?.javaClass?.simpleName +
                    " liveA=" + ActivityLifecycleHooker.liveActivities().size +
                    " knownA=" + EditModeTouchInterceptor.knownActivities().size)
            }
            if (value && !ModuleGate.isEnabled()) {
                GvLog.d(TAG, "ignore enable: module disabled")
                // 关键：被总开关拒绝时也要回报真实状态（false），
                // 否则宿主侧乐观更新会把通知永久卡在「编辑模式已开启」，点退出也没反应
                app?.let { a ->
                    runCatching { HostControlBridge.reportForeground(a, a.packageName, false) }
                    runCatching {
                        android.widget.Toast.makeText(
                            a,
                            "模块总开关已关闭：请在上帝视角首页打开后再试",
                            android.widget.Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
                return
            }
            val changed = enabled != value
            enabled = value

            if (value) {
                if (changed) {
                    GvLog.i(TAG, "edit mode -> true pkg=${app?.packageName}")
                    // 首次开启才安装 dispatchTouchEvent / setOnClickListener / Popup hook
                    runCatching { EditModeTouchInterceptor.installIfNeeded() }
                        .onFailure { GvLog.e(TAG, "install edit hooks failed", it) }
                } else {
                    // 状态已开但界面可能已重建/hook 丢失：重新安装并包装当前 Activity
                    GvLog.d(TAG, "re-enable refresh (already on) pkg=${app?.packageName}")
                }
            } else {
                if (changed) GvLog.i(TAG, "edit mode -> false pkg=${app?.packageName}")
                // 退出编辑：去掉选中高亮、红框布局与精准定位条，避免残留在目标界面
                runCatching { EditTouchLayer.detach() }
                    .onFailure { GvLog.e(TAG, "detach touch layer failed", it) }
                runCatching { RedFrameOverlay.detach() }
                    .onFailure { GvLog.e(TAG, "detach red frame failed", it) }
                runCatching { ViewPickBar.hide() }
                    .onFailure { GvLog.e(TAG, "hide pick bar failed", it) }
                runCatching { FlutterPickBar.hide() }
                    .onFailure { GvLog.e(TAG, "hide flutter pick bar failed", it) }
                runCatching { SelectedViewHighlight.clear() }
                    .onFailure { GvLog.e(TAG, "clear highlight failed", it) }
            }

            // 关键：刷新所有存活 Activity（只刷 resumed 时，弹窗/多窗口场景会「点了没反应」）
            val activities = refreshAllActivities(value)

            runCatching {
                GvLog.diag(
                TAG,
                "[GV-EDIT-DIAG] edit.setEnabled.mid enabled=" + enabled +
                    " changed=" + changed + " refreshed=" + activities.size +
                    " touchHooked=" + EditModeTouchInterceptor.isTouchHooked())
            }
            if (value) {
                val anchor = ActivityLifecycleHooker.resumedActivity() ?: activities.firstOrNull()
                runCatching { RedFrameOverlay.attach(anchor) }
                    .onFailure { GvLog.e(TAG, "attach red frame failed", it) }
                // 全屏触摸拦截层：不依赖 dispatchTouchEvent hook，确保点击一定被吃掉
                runCatching { EditTouchLayer.attach(anchor ?: activities.firstOrNull()) }
                    .onFailure { GvLog.e(TAG, "attach touch layer failed", it) }
            }

            // Flutter 语义树随编辑开关（有 flutter 规则时退出编辑仍保持开启）
            runCatching { FlutterBridge.onEditModeChanged(value) }
                .onFailure { GvLog.e(TAG, "flutter onEditModeChanged failed", it) }

            app?.let { a ->
                runCatching { EditModeNotification.refresh(a) }
                val diag = runCatching {
                    val live = ActivityLifecycleHooker.liveActivities().size
                    val known = EditModeTouchInterceptor.knownActivities().size
                    val res = ActivityLifecycleHooker.resumedActivity()
                    "changed=" + changed + " liveA=" + live + " knownA=" + known +
                        " resumed=" + (res?.javaClass?.name ?: "null") +
                        " refreshed=" + activities.size +
                        " touchHooked=" + EditModeTouchInterceptor.isTouchHooked() +
                        " redFrame=" + RedFrameOverlay.isAttached()
                }.getOrDefault("diag-error")
                GvLog.diag(
                TAG,
                "[GV-EDIT-DIAG] edit.setEnabled.report " + diag)
                runCatching {
                    HostControlBridge.reportForeground(
                        context = a,
                        packageName = a.packageName,
                        editEnabled = enabled,
                        debug = diag,
                    )
                }
                // 开关编辑是关键节点：强制推一次全量 debug ring
                runCatching {
                    TargetCrashProbe.pushDiagSnapshot(
                        a,
                        stage = "editMode=$enabled",
                        force = true,
                    )
                }
            }
            runCatching {
                GvLog.diag(
                TAG,
                "[GV-EDIT-DIAG] edit.setEnabled.out enabled=" + enabled +
                    " took=" + (System.currentTimeMillis() - diagT0) + "ms")
            }
        }.onFailure {
            GvLog.e(TAG, "[GV-EDIT-DIAG] edit.setEnabled.FAIL value=" + value, it)
            GvLog.e(TAG, "setEnabled($value) failed", it)
        }
    }

    /**
     * 把编辑状态同步到所有存活 Activity：编辑关时解包 click wrapper，
     * 编辑开时重新包装并刷新高亮。返回本次处理过的 Activity 列表。
     */
    private fun refreshAllActivities(editOn: Boolean): List<Activity> {
        val activities = runCatching {
            val live = ActivityLifecycleHooker.liveActivities().toList()
            val resumed = ActivityLifecycleHooker.resumedActivity()
            val known = EditModeTouchInterceptor.knownActivities()
            // 三路合并去重：框架登记的存活表 + 当前 resumed + 我们 hook 过的 Activity。
            // 任一路为空都不影响退出编辑时的 click wrapper 解包（否则会"退不出编辑"）。
            val merged = ArrayList<Activity>(live.size + known.size + 2)
            for (a in live + listOfNotNull(resumed) + known) {
                if (merged.none { it === a }) merged.add(a)
            }
            merged
        }.getOrDefault(emptyList())
        if (activities.isEmpty()) {
            GvLog.w(TAG, "no live activity to refresh (edit=$editOn)")
            return activities
        }
        for (activity in activities) {
            runCatching {
                EditModeTouchInterceptor.refreshActivity(activity, forceClickable = editOn)
            }.onFailure {
                GvLog.e(TAG, "refreshActivity failed ${activity.javaClass.simpleName}", it)
            }
        }
        return activities
    }

    private const val TAG = "EditMode"
}
