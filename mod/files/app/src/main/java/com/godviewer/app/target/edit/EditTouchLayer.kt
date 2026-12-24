package com.godviewer.app.target.edit

import android.app.Activity
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import com.godviewer.app.shared.GvLog
import com.godviewer.app.shared.IGNORE_HOOK
import java.lang.ref.WeakReference
import kotlin.math.abs

/**
 * 编辑模式的**全屏触摸拦截层**。
 *
 * 为什么需要它：`Activity.dispatchTouchEvent` 的 hook 在部分 app（淘宝这类自研容器 /
 * 加固框架）上根本收不到触摸，导致「编辑模式下点击照常生效、弹窗照常弹出」。
 * 这里改为在 decor 上直接盖一层全屏 View，自己消费触摸再换算成编辑动作，
 * 完全不依赖任何 hook，只要 decor 在，就一定拦得住。
 *
 * 层级：decor → RedFrameOverlay（红框，透明画布）→ **本层**（透明、可点）
 *      → ViewPickBar / 属性弹窗（后加，在上层，正常可点）
 *
 * 生命周期：只在编辑模式开启期间存在；[EditMode.setEnabled] 关闭时立即 [detach]。
 */
object EditTouchLayer {

    private const val TAG = "TouchLayer"

    private var layerRef: WeakReference<View>? = null

    fun isAttached(): Boolean = layerRef?.get()?.getParent() != null

    fun attach(activity: Activity?) {
        val decor = activity?.window?.decorView as? ViewGroup ?: return
        if (layerRef?.get()?.getParent() === decor) return
        detach()
        runCatching {
            val slop = ViewConfiguration.get(decor.context).scaledTouchSlop
            val layer = object : View(decor.context) {
                private var downX = 0f
                private var downY = 0f
                private var downAt = 0L
                private var moved = false

                override fun onTouchEvent(event: MotionEvent): Boolean {
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            downX = event.rawX
                            downY = event.rawY
                            downAt = SystemClock.uptimeMillis()
                            moved = false
                        }

                        MotionEvent.ACTION_MOVE -> {
                            if (abs(event.rawX - downX) > slop || abs(event.rawY - downY) > slop) {
                                moved = true
                            }
                        }

                        MotionEvent.ACTION_UP -> {
                            val dt = SystemClock.uptimeMillis() - downAt
                            if (!moved && dt < 700L && EditMode.isEnabled()) {
                                runCatching {
                                    EditModeTouchInterceptor.performEditTap(
                                        activity,
                                        event.rawX,
                                        event.rawY,
                                    )
                                }.onFailure { GvLog.e(TAG, "performEditTap failed", it) }
                            }
                        }
                    }
                    // 全消费：编辑模式期间目标 app 不再收到任何触摸（滚动/长按也不透传，
                    // 与上帝模式的选择态一致；退出编辑即拆除本层，恢复正常交互）
                    return true
                }
            }
            layer.tag = IGNORE_HOOK
            layer.isClickable = true
            layer.isFocusable = false
            decor.addView(
                layer,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
            layerRef = WeakReference(layer)
            // 定位条可能已经挂在同一 decor 上：刚 addView 的 layer 会盖住它，重新提到最上层
            if (ViewPickBar.isShowing()) {
                ViewPickBar.bringToFront()
                GvLog.d(TAG, "layer attach after pickbar -> bringToFront")
            }
            GvLog.d(
                TAG,
                "layer attach decor=" + decor.javaClass?.name +
                    " size=" + decor.width + "x" + decor.height +
                    " pickbarShowing=" + ViewPickBar.isShowing(),
            )
        }.onFailure { GvLog.e(TAG, "attach failed", it) }
    }

    fun detach() {
        runCatching {
            layerRef?.get()?.let { layer ->
                (layer.getParent() as? ViewGroup)?.removeView(layer)
                GvLog.diag(
                TAG,
                "[GV-EDIT-DIAG] layer.detach")
            }
            layerRef = null
        }.onFailure { GvLog.e(TAG, "detach failed", it) }
    }

    fun detachIfActivity(activity: Activity) {
        runCatching {
            val decor = activity.window?.decorView
            if (decor != null && layerRef?.get()?.getParent() === decor) detach()
        }.onFailure { GvLog.e(TAG, "detachIfActivity failed", it) }
    }
}
