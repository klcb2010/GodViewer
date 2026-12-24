package com.godviewer.app.target.edit

import android.app.Activity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.ViewGroup
import com.godviewer.app.shared.APP_FIELD_FORCE_CLICKABLE
import com.godviewer.app.shared.AndroidAppCompat
import com.godviewer.app.shared.GvLog
import com.godviewer.app.shared.control.HostControlBridge
import com.godviewer.app.target.dispatch.ViewDispatcher
import com.godviewer.app.target.flutter.FlutterAreaSelector
import com.godviewer.app.target.flutter.FlutterBridge
import com.godviewer.app.target.flutter.FlutterEditCoordinator
import com.godviewer.app.target.flutter.FlutterMaskController
import com.godviewer.app.target.hook.GvHook
import com.godviewer.app.target.hook.GvMethodHook
import com.godviewer.app.target.hook.MethodHookParam
import com.godviewer.app.target.hook.hookers.ClickListenerHook
import com.godviewer.app.target.hook.hookers.PopupWindowClickHook
import com.godviewer.app.target.util.findMethodBestMatch
import com.godviewer.app.target.util.getInjectedField
import com.godviewer.app.target.util.setGlobalHookClick
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import kotlin.math.abs

/**
 * 仅在「编辑模式开启」时介入触摸与 click 包装。
 *
 * 仅勾选 LSPosed、未开编辑：不 hook dispatchTouchEvent / setOnClickListener / Popup，
 * 不遍历 View 树，不创建 ListenerInfo —— 目标应用触摸应与未注入一致。
 *
 * 命中使用 [ViewHitUtil]，跳过淘宝 WaterMask 等全屏穿透遮罩。
 */
object EditModeTouchInterceptor {
    private val downByActivity = WeakHashMap<Activity, DownState>()

    /**
     * 我们真正 hook 过 / 处理过触摸的 Activity。
     * 退出编辑时必须逐个 [refreshActivity] 解包 click wrapper，否则 wrapper 还在，
     * 点控件会继续弹属性框 —— 表现就是"退不出编辑模式"。
     * （`ActivityLifecycleHooker.liveActivities()` 在某些 app 上可能为空，这里做独立兜底）
     */
    private val knownActivityRefs = java.util.concurrent.CopyOnWriteArrayList<WeakReference<Activity>>()

    /** 诊断用：dispatchTouchEvent hook 是否已安装 */
    fun isTouchHooked(): Boolean = touchHooked

    fun knownActivities(): List<Activity> {
        // 注意：CopyOnWriteArrayList 的 iterator 是快照，不支持 remove()
        // （在 iterator 上 remove 会抛 UnsupportedOperationException，把整个
        //  refreshAllActivities 打成空列表 = 退出编辑时拆不掉 click wrapper）
        val out = ArrayList<Activity>(knownActivityRefs.size)
        val dead = ArrayList<WeakReference<Activity>>()
        for (ref in knownActivityRefs) {
            val a = ref.get()
            if (a == null || a.isFinishing) dead.add(ref) else out.add(a)
        }
        if (dead.isNotEmpty()) knownActivityRefs.removeAll(dead)
        return out
    }
    private var touchHooked = false

    private const val TAG = "Touch"

    private data class DownState(
        val downTime: Long,
        val rawX: Float,
        val rawY: Float,
        val pointerId: Int,
    )

    /** 首次开启编辑时安装全部与编辑相关的 Xposed hook */
    fun installIfNeeded() {
        GvLog.i(TAG, "installIfNeeded click+popup+dispatchTouch")
        ClickListenerHook.installIfNeeded()
        PopupWindowClickHook.installIfNeeded()
        installTouchHookIfNeeded()
    }

    private fun installTouchHookIfNeeded() {
        if (touchHooked) {
            GvLog.d(TAG, "dispatchTouchEvent already hooked")
            return
        }
        val handle = GvHook.findAndHookMethod(
            Activity::class.java,
            "dispatchTouchEvent",
            object : GvMethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    // 退出编辑后 hook 仍在：必须首行返回，零额外逻辑
                    if (!EditMode.isEnabled()) return
                    try {
                        val activity = param.thisObject as? Activity ?: return
                        val event = param.args.getOrNull(0) as? MotionEvent ?: return
                        if (handleEditTap(activity, event)) {
                            // 跳过原方法，直接消费本次触摸
                            param.setResult(true)
                        }
                    } catch (t: Throwable) {
                        GvLog.e(TAG, "dispatchTouchEvent hook body failed", t)
                    }
                }
            },
            MotionEvent::class.java,
        )
        if (handle != null) {
            touchHooked = true
            GvLog.i(TAG, "dispatchTouchEvent hooked (active only while edit on)")
        }
    }

    /**
     * 同步当前 Activity 的 click 包装状态。
     * 编辑关：仅 unwrap 已有 wrapper；编辑开：wrap + 可选 forceClickable。
     */
    fun refreshActivity(activity: Activity?, forceClickable: Boolean = true) {
        if (activity != null) remember(activity)
        val decor = activity?.window?.decorView as? ViewGroup
        if (decor == null) {
            GvLog.w(TAG, "refreshActivity skip: no decor activity=$activity")
            return
        }
        val editOn = EditMode.isEnabled()
        if (editOn) {
            installIfNeeded()
        }
        val userForce = if (editOn) {
            runCatching {
                AndroidAppCompat.currentApplication()
                    ?.getInjectedField(APP_FIELD_FORCE_CLICKABLE, false) ?: false
            }.getOrDefault(false)
        } else {
            false
        }
        val force = editOn && (forceClickable || userForce)
        GvLog.d(
            TAG,
            "refreshActivity ${activity?.javaClass?.simpleName} edit=$editOn wrap=$editOn force=$force",
        )
        val diagT0 = System.currentTimeMillis()
        val diagChildren = decor.childCount
        runCatching {
            decor.setGlobalHookClick(
                enabled = editOn,
                traversalChildren = true,
                forceClickable = force,
            )
        }.onFailure { GvLog.e(TAG, "setGlobalHookClick failed", it) }
        runCatching {
            GvLog.diag(
                TAG,
                "[GV-EDIT-DIAG] refresh.act cls=" + activity?.javaClass?.name +
                " decor=" + decor.javaClass?.name + " decorChildren=" + diagChildren +
                " decorSize=" + decor.width + "x" + decor.height +
                " shown=" + decor.isShown + " attached=" + decor.isAttachedToWindow +
                " edit=" + editOn + " wrap=" + editOn + " force=" + force +
                " touchHooked=" + touchHooked +
                " took=" + (System.currentTimeMillis() - diagT0) + "ms")
        }
        if (!editOn) {
            downByActivity.clear()
            runCatching { SelectedViewHighlight.clear() }
            runCatching { FlutterAreaSelector.cancel() }
            runCatching { FlutterEditCoordinator.clearHighlight() }
        } else {
            runCatching { SelectedViewHighlight.update() }
            // 精准定位条显示中：Activity 恢复后布局可能已变，重建节点列表并重新定位
            if (ViewPickBar.isShowing()) {
                runCatching { ViewPickBar.refreshNodes() }
            }
        }
        // Activity 切换后 decor 可能重建，flutter 遮罩需要在新 decor 上重挂
        runCatching { FlutterMaskController.refresh() }
    }

    /**
     * 编辑模式下「一次有效点击」的统一处理（供 [EditTouchLayer] 全屏拦截层调用）。
     * 与 dispatchTouchEvent hook 内的逻辑一致：命中 → 定位条 / 属性框；未命中 → 消费。
     */
    fun performEditTap(activity: Activity, rawX: Float, rawY: Float): Boolean {
        val target = ViewHitUtil.findEditTarget(activity.window.decorView, rawX, rawY) ?: run {
            GvLog.diag(
                TAG,
                "[GV-EDIT-DIAG] layer.tap.miss consumed at " + rawX + "," + rawY)
            return true
        }
        GvLog.diag(
                TAG,
                "[GV-EDIT-DIAG] layer.tap.hit cls=" + target.javaClass.name +
            " size=" + target.width + "x" + target.height)
        if (FlutterBridge.engineCaptured && FlutterBridge.isFlutterSurface(target)) {
            runCatching { FlutterEditCoordinator.handleEditTap(activity, rawX, rawY) }
                .onFailure { GvLog.e(TAG, "flutter edit tap failed", it) }
            return true
        }
        val picked = runCatching { ViewPickBar.show(activity, target) }.getOrDefault(false)
        if (picked) {
            HostControlBridge.reportControlIntercepted(activity, activity.packageName)
            return true
        }
        val dispatched = runCatching { ViewDispatcher.dispatch(target) }.getOrDefault(false)
        if (dispatched) HostControlBridge.reportControlIntercepted(activity, activity.packageName)
        return dispatched
    }

    private fun remember(activity: Activity) {
        if (knownActivityRefs.any { it.get() === activity }) return
        knownActivityRefs.add(WeakReference(activity))
    }

    private fun handleEditTap(activity: Activity, event: MotionEvent): Boolean {
        remember(activity)
        // 手动框选区域浮层激活期间：完全放行触摸给框选层处理
        if (FlutterAreaSelector.isActive()) return false
        val slop = ViewConfiguration.get(activity).scaledTouchSlop
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                runCatching {
                    GvLog.diag(
                TAG,
                "[GV-EDIT-DIAG] touch.down raw=" + event.rawX + "," + event.rawY +
                        " pickBarHit=" + ViewPickBar.hitTest(event.rawX, event.rawY))
                }
                // 精准定位条上的触摸：整段放行，交给条自身按钮处理
                if (ViewPickBar.hitTest(event.rawX, event.rawY) ||
                    com.godviewer.app.target.flutter.FlutterPickBar.hitTest(event.rawX, event.rawY)
                ) return false
                downByActivity[activity] = DownState(
                    downTime = event.eventTime,
                    rawX = event.rawX,
                    rawY = event.rawY,
                    pointerId = event.getPointerId(0),
                )
                return false
            }
            MotionEvent.ACTION_POINTER_DOWN,
            MotionEvent.ACTION_MOVE,
            -> {
                val down = downByActivity[activity] ?: return false
                val idx = event.findPointerIndex(down.pointerId)
                if (idx < 0) {
                    downByActivity.remove(activity)
                    return false
                }
                if (abs(event.getRawX(idx) - down.rawX) > slop ||
                    abs(event.getRawY(idx) - down.rawY) > slop
                ) {
                    downByActivity.remove(activity)
                }
                return false
            }
            MotionEvent.ACTION_UP -> {
                if (ViewPickBar.hitTest(event.rawX, event.rawY) ||
                    com.godviewer.app.target.flutter.FlutterPickBar.hitTest(event.rawX, event.rawY)
                ) {
                    downByActivity.remove(activity)
                    return false
                }
                val down = downByActivity.remove(activity) ?: return false
                val idx = event.findPointerIndex(down.pointerId)
                if (idx < 0) return false
                if (abs(event.getRawX(idx) - down.rawX) > slop ||
                    abs(event.getRawY(idx) - down.rawY) > slop
                ) {
                    return false
                }
                if (event.eventTime - down.downTime > 700L) {
                    GvLog.d(
                        TAG,
                        "edit tap discarded: long press ${event.eventTime - down.downTime}ms",
                    )
                    return false
                }

                // 跳过 WaterMask 等穿透层，优先命中下方真实控件
                val target = ViewHitUtil.findEditTarget(
                    root = activity.window.decorView,
                    rawX = event.getRawX(idx),
                    rawY = event.getRawY(idx),
                ) ?: run {
                    // 编辑模式下的一次有效点击：即使没命中可编辑控件，也不把点击透给目标 app
                    // （否则「编辑状态下还能点出弹窗/跳页面」）
                    GvLog.diag(
                TAG,
                "[GV-EDIT-DIAG] touch.miss consumed (not passed through) at " +
                        event.getRawX(idx) + "," + event.getRawY(idx))
                    GvLog.d(
                        TAG,
                        "edit tap miss -> consumed at " +
                            "${event.getRawX(idx)},${event.getRawY(idx)}",
                    )
                    return true
                }

                // Flutter 表面：原生树对 Flutter 只有一整块 Surface（命中 FlutterView 本身），
                // 改走语义 hitTest → 节点操作弹窗。原生弹窗等覆盖层命中非 FlutterView，不进此分支。
                if (FlutterBridge.engineCaptured && FlutterBridge.isFlutterSurface(target)) {
                    val handled = runCatching {
                        FlutterEditCoordinator.handleEditTap(
                            activity,
                            event.getRawX(idx),
                            event.getRawY(idx),
                        )
                    }.onFailure {
                        GvLog.e(TAG, "flutter edit tap failed", it)
                    }.getOrDefault(false)
                    if (handled) return true
                    // 语义 hitTest 落空（该区域无语义节点）→ 不再走原生兜底：
                    // 原生目标就是这块 Surface，dispatch 无意义
                    GvLog.d(TAG, "flutter hitTest miss at ${event.getRawX(idx)},${event.getRawY(idx)}")
                    return false
                }
                GvLog.diag(
                TAG,
                "[GV-EDIT-DIAG] touch.hit cls=" + target.javaClass.name +
                    " size=" + target.width + "x" + target.height)
                GvLog.d(
                    TAG,
                    "edit tap -> ${target.javaClass.name} ${target.width}x${target.height}",
                )
                // 精准定位条：点选后先进入「选中 + 层级微调」态，点条上的「编辑」才弹属性框
                // （对标上帝模式的 node selector；条不可用时退回原来的「直接弹编辑框」）
                val picked = runCatching { ViewPickBar.show(activity, target) }.getOrDefault(false)
                runCatching { GvLog.diag(
                TAG,
                "[GV-EDIT-DIAG] touch.pickbar picked=" + picked) }
                if (picked) {
                    // 触摸被消费 = 控件点击被拦截：上报宿主累计首页「已拦截次数」
                    HostControlBridge.reportControlIntercepted(activity, activity.packageName)
                    return true
                }
                val dispatched = runCatching {
                    ViewDispatcher.dispatch(target)
                }.getOrDefault(false)
                if (dispatched) {
                    HostControlBridge.reportControlIntercepted(activity, activity.packageName)
                }
                return dispatched
            }
            MotionEvent.ACTION_CANCEL,
            MotionEvent.ACTION_POINTER_UP,
            -> {
                downByActivity.remove(activity)
                return false
            }
        }
        return false
    }
}
