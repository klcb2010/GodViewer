package com.godviewer.app.target.edit

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.os.SystemClock
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import com.godviewer.app.shared.GvLog
import com.godviewer.app.shared.IGNORE_HOOK
import java.lang.ref.WeakReference

/**
 * 编辑模式下的「红框布局视图」。
 *
 * 在 Activity 的 decorView 上盖一层 module 自绘 overlay，把当前界面上所有可见控件的
 * 边框统一画成红色（类似上帝模式 / 系统「显示布局边界」），用来快速看出哪里能点能选。
 *
 * 设计要点：
 * - **不改目标 View 的 background / foreground**，只在 overlay 的 Canvas 上画矩形，
 *   不影响规则回放、缩略图与目标自身绘制；
 * - overlay 打 [IGNORE_HOOK]，不参与命中判定、不参与 click 包装，也不被自己再画一遍；
 * - 重绘节流：OnPreDraw 每帧回调，但最多每 [REFRESH_INTERVAL_MS] 触发一次 invalidate，
 *   节点数超过 [MAX_NODES] 时截断，避免大列表 / 地图应用里逐帧遍历整棵树掉帧；
 * - 只在编辑模式开启时挂载，退出编辑 / Activity 销毁时摘除。
 */
object RedFrameOverlay {

    private const val TAG = "RedFrame"

    /** 单帧最多描边的节点数（超出截断，保证不卡死） */
    private const val MAX_NODES = 4000

    /** 递归深度上限（防御异常深的视图树） */
    private const val MAX_DEPTH = 48

    /** 重绘最小间隔（ms）：约 8fps，红框跟随布局足够顺滑又不烧 CPU */
    private const val REFRESH_INTERVAL_MS = 120L

    private const val FRAME_COLOR = 0xFFFF2D55.toInt()
    private const val STROKE_DP = 1f

    private var overlayRef: WeakReference<FrameOverlayView>? = null
    private var decorRef: WeakReference<ViewGroup>? = null
    private var preDrawListener: ViewTreeObserver.OnPreDrawListener? = null

    fun isAttached(): Boolean = overlayRef?.get() != null

    /** 在当前 Activity 的 decor 上挂红框层（已挂同一 decor 则只刷新一次） */
    fun attach(activity: Activity?) {
        runCatching {
            if (!EditMode.isEnabled()) return
            val decor = activity?.window?.decorView as? ViewGroup ?: return
            val current = overlayRef?.get()
            if (current != null && current.parent === decor) {
                current.invalidate()
                return
            }
            detach()
            val overlay = FrameOverlayView(decor.context).apply {
                tag = IGNORE_HOOK
                isClickable = false
                isFocusable = false
                isFocusableInTouchMode = false
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            decor.addView(
                overlay,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
            overlayRef = WeakReference(overlay)
            decorRef = WeakReference(decor)
            val listener = ViewTreeObserver.OnPreDrawListener {
                // 布局 / 滚动 / 动画都会走 preDraw，这里做节流后触发重绘
                runCatching {
                    val view = overlayRef?.get() ?: return@OnPreDrawListener true
                    if (!EditMode.isEnabled()) {
                        detach()
                        return@OnPreDrawListener true
                    }
                    val now = SystemClock.uptimeMillis()
                    if (now - view.lastInvalidateAt >= REFRESH_INTERVAL_MS) {
                        view.lastInvalidateAt = now
                        view.invalidate()
                    }
                }
                true
            }
            preDrawListener = listener
            runCatching { decor.viewTreeObserver.addOnPreDrawListener(listener) }
            overlay.invalidate()
            GvLog.d(TAG, "attached to ${activity?.javaClass?.simpleName}")
        }.onFailure { GvLog.e(TAG, "attach failed", it) }
    }

    /** 重挂到当前存活的 Activity（Activity 切换 / 弹窗关闭后调用） */
    fun refresh() {
        runCatching {
            if (!EditMode.isEnabled()) {
                detach()
                return
            }
            val current = overlayRef?.get()
            val decor = decorRef?.get()
            if (current != null && decor != null && decor.isAttachedToWindow) {
                current.invalidate()
                return
            }
            attach(currentActivity())
        }.onFailure { GvLog.e(TAG, "refresh failed", it) }
    }

    fun detach() {
        runCatching {
            val decor = decorRef?.get()
            val listener = preDrawListener
            if (decor != null && listener != null) {
                runCatching { decor.viewTreeObserver.removeOnPreDrawListener(listener) }
            }
            preDrawListener = null
            val overlay = overlayRef?.get()
            (overlay?.parent as? ViewGroup)?.removeView(overlay)
            overlayRef = null
            decorRef = null
        }.onFailure { GvLog.e(TAG, "detach failed", it) }
    }

    /** Activity 销毁时若红框挂在该 Activity 上则摘除 */
    fun detachIfActivity(activity: Activity) {
        runCatching {
            val decor = activity.window?.decorView
            if (decor != null && decorRef?.get() === decor) {
                detach()
            }
        }.onFailure { GvLog.e(TAG, "detachIfActivity failed", it) }
    }

    private fun currentActivity(): Activity? {
        // 优先当前 resumed，其次任意存活 Activity（避免 resumed 为 null 时红框直接没了）
        return runCatching {
            com.godviewer.app.target.hook.hookers.ActivityLifecycleHooker.resumedActivity()
                ?: com.godviewer.app.target.hook.hookers.ActivityLifecycleHooker.liveActivities()
                    .firstOrNull { !it.isFinishing && !it.isDestroyed }
        }.getOrNull()
    }

    /**
     * 自绘层：在 [onDraw] 里遍历 decor 子树，给每个可见控件描红边。
     */
    private class FrameOverlayView(context: Context) : View(context) {

        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = FRAME_COLOR
            strokeWidth = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP,
                STROKE_DP,
                resources.displayMetrics,
            ).coerceAtLeast(1f)
        }

        var lastInvalidateAt: Long = 0L

        override fun onDraw(canvas: Canvas) {
            val decor = parent as? ViewGroup ?: return
            val counter = intArrayOf(0)
            canvas.save()
            drawChildren(canvas, decor, 0f, 0f, 0, counter)
            canvas.restore()
        }

        private fun drawChildren(
            canvas: Canvas,
            parent: ViewGroup,
            offsetX: Float,
            offsetY: Float,
            depth: Int,
            counter: IntArray,
        ) {
            if (depth > MAX_DEPTH) return
            val scrollX = parent.scrollX.toFloat()
            val scrollY = parent.scrollY.toFloat()
            for (i in 0 until parent.childCount) {
                if (counter[0] >= MAX_NODES) return
                val child = parent.getChildAt(i) ?: continue
                if (child === this) continue
                if (child.visibility != View.VISIBLE) continue
                if (child.tag == IGNORE_HOOK) continue
                val childWidth = child.width
                val childHeight = child.height
                if (childWidth <= 0 || childHeight <= 0) continue
                val left = offsetX + child.left - scrollX
                val top = offsetY + child.top - scrollY
                counter[0]++
                canvas.drawRect(
                    left + 0.5f,
                    top + 0.5f,
                    left + childWidth - 0.5f,
                    top + childHeight - 0.5f,
                    paint,
                )
                if (child is ViewGroup) {
                    drawChildren(
                        canvas,
                        child,
                        left,
                        top,
                        depth + 1,
                        counter,
                    )
                }
            }
        }
    }
}
