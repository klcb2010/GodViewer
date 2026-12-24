package com.godviewer.app.target.hook.hookers

import android.app.Activity
import android.os.SystemClock
import android.view.View
import android.view.ViewTreeObserver
import com.godviewer.app.shared.GvLog
import com.godviewer.app.target.dialog.ModuleDialogUi
import com.godviewer.app.target.edit.EditMode
import com.godviewer.app.target.edit.EditModeTouchInterceptor
import com.godviewer.app.target.edit.ModuleGate
import com.godviewer.app.target.edit.RedFrameOverlay
import com.godviewer.app.target.edit.SelectedViewHighlight
import com.godviewer.app.target.edit.ViewPickBar
import com.godviewer.app.target.hook.GvHook
import com.godviewer.app.target.hook.GvMethodHook
import com.godviewer.app.target.hook.IHooker
import com.godviewer.app.target.hook.MethodHookParam
import com.godviewer.app.target.rule.RepeatableRuleReconciler
import com.godviewer.app.target.rule.ViewRuleManager
import com.godviewer.app.target.rule.ViewRuleWindows
import com.godviewer.app.target.rule.findViewBestMatchAttempt
import java.util.Collections
import java.util.WeakHashMap

/**
 * 重放持久化规则（GodMode ActivityLifecycleHook 移植，只使用公共 API）：
 *
 * - hook Activity.onStart：提前登记窗口、注册监听并做首轮预重放，减少冷启动首帧闪烁
 * - hook Activity.onPostResume：Activity 恢复时应用该 Activity 的全部规则并补抓缩略图
 * - 每个 Activity 注册一次 onGlobalLayoutListener 与 onPreDrawListener：
 *   布局变化后重新应用规则；绘制前若刚隐藏了原本可见的控件则取消该帧绘制（最多连续 1 次，防死循环）
 * - onDestroy 时成对移除监听，WeakHashMap 防泄漏
 */
class ActivityLifecycleHooker : IHooker {

    private val layoutListeners = WeakHashMap<Activity, ViewTreeObserver.OnGlobalLayoutListener>()
    private val preDrawListeners = WeakHashMap<Activity, ViewTreeObserver.OnPreDrawListener>()

    /** 每帧 replay 的节流时间戳（规则多的大 app 上必须节流，否则主线程被占满） */
    private val lastPreDrawReplayAt = WeakHashMap<Activity, Long>()

    /**
     * 重放间隔：规则越多，整树对账越贵。淘宝这类 100+ 条（多为列表项）规则的
     * 场景，每帧全量重放会占满主线程，连「切换编辑模式」的广播都处理不过来。
     */
    private fun replayIntervalMs(): Long {
        val n = runCatching { ViewRuleManager.allRules().size }.getOrDefault(0)
        return when {
            n <= 10 -> 60L
            n <= 40 -> 150L
            n <= 120 -> 300L
            else -> 500L
        }
    }

    companion object {
        private const val TAG = "Lifecycle"

        /** 最近一次 onPostResume 的 Activity（撤销时用于回放当前界面的视图） */
        @Volatile
        private var resumedActivity: Activity? = null

        /** 存活（已 onPostResume 且未 onDestroy）的 Activity，删除规则时用于还原各 Activity 中的视图 */
        private val liveActivities =
            Collections.newSetFromMap(WeakHashMap<Activity, Boolean>())

        /** 最近一次 onPostResume 的时间戳（用于「刚切回前台」的宽限判断） */
        @Volatile
        private var lastResumeAt = 0L

        fun resumedActivity(): Activity? = resumedActivity

        fun liveActivities(): Set<Activity> = liveActivities

        /** Activity 进入 pause：清掉前台标记，避免切到后台的 app 仍被判定为"在前台" */
        fun notePaused(activity: Activity) {
            if (resumedActivity === activity) resumedActivity = null
        }

        /**
         * 本进程当前是否可视为"前台"：有 resumed Activity，或最近 3 秒内刚 resume 过
         * （广播到达时宿主可能比 Activity 生命周期快一拍）。
         */
        fun isForeground(): Boolean {
            val a = resumedActivity
            if (a != null && !a.isFinishing) return true
            return System.currentTimeMillis() - lastResumeAt < 3000L
        }
    }

    override fun onHook() {
        GvHook.findAndHookMethod(
            Activity::class.java,
            "onStart",
            object : GvMethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    runCatching {
                        val activity = param.thisObject as? Activity ?: return
                        liveActivities.add(activity)
                        ViewRuleWindows.noteActivity(activity)
                        RecyclerBindingHooker.installIfNeeded(activity)
                        replay(activity, captureThumbs = false)
                        registerLayoutListener(activity)
                    }.onFailure {
                        GvLog.e(TAG, "onStart hook failed", it)
                    }
                }
            },
        )
        GvHook.findAndHookMethod(
            Activity::class.java,
            "onPostResume",
            object : GvMethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    // 绝不能让规则重放 / window 访问异常拖垮目标 Activity
                    runCatching {
                        val activity = param.thisObject as? Activity ?: return
                        GvLog.d(TAG, "onPostResume ${activity.javaClass.name}")
                        resumedActivity = activity
                        lastResumeAt = System.currentTimeMillis()
                        liveActivities.add(activity)
                        ViewRuleWindows.noteActivity(activity)
                        // 弹窗 BadToken 回退：View.context 不是 Activity 时用
                        ModuleDialogUi.noteResumedActivity(activity)
                        // repeatable（列表项）规则绑定期精确应用：仅当该包已有
                        // repeatable 规则或编辑模式开启时安装（幂等，见类注释）
                        RecyclerBindingHooker.installIfNeeded(activity)
                        replay(activity, captureThumbs = true)
                        registerLayoutListener(activity)
                        installQuickToggle()
                        // 编辑模式跨 Activity 切换：红框 / 触摸拦截层 / click 包装都要重挂到新 Activity
                        if (EditMode.isEnabled()) {
                            runCatching { RedFrameOverlay.attach(activity) }
                            runCatching { com.godviewer.app.target.edit.EditTouchLayer.attach(activity) }
                            runCatching { EditModeTouchInterceptor.refreshActivity(activity) }
                            GvLog.diag(
                TAG,
                "[GV-EDIT-DIAG] postResume.editAttach cls=" + activity.javaClass.name +
                                    " layer=" + com.godviewer.app.target.edit.EditTouchLayer.isAttached(),
                            )
                        }
                    }.onFailure {
                        GvLog.e(TAG, "onPostResume hook failed", it)
                    }
                }
            },
        )
        GvHook.findAndHookMethod(
            Activity::class.java,
            "onDestroy",
            object : GvMethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    runCatching {
                        val activity = param.thisObject as? Activity ?: return
                        if (resumedActivity === activity) {
                            resumedActivity = null
                            ModuleDialogUi.noteResumedActivity(null)
                        }
                        liveActivities.remove(activity)
                        ViewRuleWindows.forgetActivity(activity)
                        unregisterLayoutListener(activity)
                        SelectedViewHighlight.clearIfActivity(activity)
                        RedFrameOverlay.detachIfActivity(activity)
                        runCatching { com.godviewer.app.target.edit.EditTouchLayer.detachIfActivity(activity) }
                        runCatching { com.godviewer.app.target.flutter.FlutterPickBar.hideIfActivity(activity) }
                        lastPreDrawReplayAt.remove(activity)
                    }.onFailure {
                        GvLog.e(TAG, "onDestroy hook failed", it)
                    }
                }
            },
        )
    }

    /** 目标进程内的编辑模式快捷开关（双按音量下），不依赖宿主进程存活 */
    private fun installQuickToggle() {
        runCatching { com.godviewer.app.target.edit.EditModeKeyHook.installIfNeeded() }
            .onFailure { GvLog.e(TAG, "install quick toggle failed", it) }
    }

    private fun registerLayoutListener(activity: Activity) {
        val decor = runCatching { activity.window?.decorView }.getOrNull() ?: return
        val vto = runCatching { decor.viewTreeObserver }.getOrNull() ?: return
        if (!layoutListeners.containsKey(activity)) {
            val listener = ViewTreeObserver.OnGlobalLayoutListener {
                runCatching { replay(activity, captureThumbs = false) }
                    .onFailure { GvLog.e(TAG, "layout replay failed", it) }
            }
            runCatching { vto.addOnGlobalLayoutListener(listener) }
                .onSuccess { layoutListeners[activity] = listener }
                .onFailure { GvLog.e(TAG, "addOnGlobalLayoutListener failed", it) }
        }
        if (!preDrawListeners.containsKey(activity)) {
            var skippedConsecutive = 0
            val preDraw = ViewTreeObserver.OnPreDrawListener {
                val now = SystemClock.uptimeMillis()
                val last = lastPreDrawReplayAt[activity] ?: 0L
                if (now - last < replayIntervalMs()) {
                    return@OnPreDrawListener true
                }
                lastPreDrawReplayAt[activity] = now
                val hidVisible = runCatching { replay(activity, captureThumbs = false) }
                    .onFailure { GvLog.e(TAG, "preDraw replay failed", it) }
                    .getOrDefault(false)
                // 本帧刚把原本可见的待隐藏视图设为不可见时取消这一帧绘制，避免原貌闪现；
                // 连续最多取消 1 帧，防止动态页面反复改 visibility 造成绘制饿死。
                if (hidVisible && skippedConsecutive < 1) {
                    skippedConsecutive++
                    false
                } else {
                    skippedConsecutive = 0
                    true
                }
            }
            runCatching { vto.addOnPreDrawListener(preDraw) }
                .onSuccess { preDrawListeners[activity] = preDraw }
                .onFailure { GvLog.e(TAG, "addOnPreDrawListener failed", it) }
        }
    }

    private fun unregisterLayoutListener(activity: Activity) {
        val vto = runCatching { activity.window?.decorView?.viewTreeObserver }.getOrNull()
        layoutListeners.remove(activity)?.let { listener ->
            runCatching {
                if (vto != null && vto.isAlive) {
                    vto.removeOnGlobalLayoutListener(listener)
                }
            }
        }
        preDrawListeners.remove(activity)?.let { listener ->
            runCatching {
                if (vto != null && vto.isAlive) {
                    vto.removeOnPreDrawListener(listener)
                }
            }
        }
    }

    /**
     * 对 [activity] 重放规则。
     * @return 本轮是否有原本 [View.VISIBLE] 的视图被隐藏为非可见（供 OnPreDraw 决定是否跳过闪现帧）。
     */
    private fun replay(activity: Activity, captureThumbs: Boolean = true): Boolean {
        // 总开关关闭：规则整体不生效（等价上帝模式里停用模块）
        if (!ModuleGate.isEnabled()) return false
        val activityClass = runCatching { activity.componentName?.className }.getOrNull()
            ?: return false
        val rules = runCatching { ViewRuleManager.rulesForActivity(activityClass) }
            .getOrDefault(emptyList())
        val pkgName = runCatching { activity.packageName }.getOrNull().orEmpty()
        if (rules.isEmpty()) {
            // 「规则都保存了但重进不生效」的第一嫌疑点：规则绑定的 Activity 类名
            // 和现在跑的不是同一个（比如应用有多个主界面）
            if (captureThumbs) {
                val samePkg = runCatching {
                    ViewRuleManager.allRules().count { it.packageName == pkgName }
                }.getOrDefault(0)
                if (samePkg > 0) {
                    GvLog.w(
                        TAG,
                        "replay act=$activityClass has NO rules (samePkg=$samePkg) -> class mismatch?",
                    )
                }
            }
            return false
        }
        var applied = 0
        var hidVisible = false
        val missed = ArrayList<String>()
        for (rule in rules) {
            // repeatable（列表项）规则由尾部对账统一处理，独立窗口规则由 ViewRuleWindows 重放
            if (rule.repeatable || rule.windowKey != null) continue
            runCatching {
                val attempt = findViewBestMatchAttempt(activity, rule)
                val view = attempt.view
                if (view == null) {
                    // 布局监听每帧都会跑：仅 Activity 恢复路径记 miss，避免刷屏。
                    // "重启后规则没生效"的第一嫌疑点就在这条日志里（reason 为诊断码）
                    if (captureThumbs) {
                        missed += rule.viewClass.substringAfterLast('.') +
                            "#" + rule.depth.joinToString(".") + ":" + attempt.reason
                        GvLog.d(
                            TAG,
                            "replay miss view key=${rule.key()} activity=$activityClass " +
                                "reason=${attempt.reason}",
                        )
                    }
                    return@runCatching
                }
                val wasVisible = view.visibility == View.VISIBLE
                ViewRuleManager.applyRuleToView(view, rule)
                if (wasVisible && view.visibility != View.VISIBLE) {
                    hidVisible = true
                }
                applied++
                if (captureThumbs) {
                    // 仅 Activity 恢复时补抓一次缩略图（已有则跳过）；布局过程中跳过，
                    // 避免地图类等高频重布局场景每帧重抓导致掉帧。
                    ViewRuleManager.captureThumbnail(view, rule)
                }
            }.onFailure {
                GvLog.e(TAG, "apply rule failed key=${rule.key()}", it)
            }
        }
        if (captureThumbs) {
            val samePkg = runCatching {
                ViewRuleManager.allRules().count { it.packageName == pkgName }
            }.getOrDefault(rules.size)
            GvLog.i(
                TAG,
                "replay act=$activityClass rules=${rules.size} " +
                    "repeatable=${rules.count { it.repeatable }} samePkg=$samePkg " +
                    "applied=$applied missed=${missed.size}" +
                    (if (missed.isEmpty()) "" else " miss=[" + missed.take(8).joinToString(";") + "]"),
            )
        }
        // repeatable（列表项）规则布局期对账：应用新命中的同类项、还原失效项。
        // 无 repeatable 规则时其内部直接返回，逐帧零开销。
        RepeatableRuleReconciler.reconcile(activity)
        return hidVisible
    }
}
