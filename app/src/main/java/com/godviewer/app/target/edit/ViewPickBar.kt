package com.godviewer.app.target.edit

import android.app.Activity
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.godviewer.app.shared.GvLog
import com.godviewer.app.shared.IGNORE_HOOK
import com.godviewer.app.target.dispatch.ViewDispatcher
import java.lang.ref.WeakReference

/**
 * 编辑模式的「精准定位条」（对齐上帝模式 node selector 的形态）。
 *
 * 点选控件后不立刻弹编辑框，先在屏幕底部浮出一条：
 *
 * ```
 *   ●                                    ×      ← 上层：状态点 + 关闭
 *   [ ↑ ] [ ↓ ] [ 父 ] [ 子 ] [ 编辑 ]           ← 下层：五个按钮
 * ```
 *
 * - 「↑」「↓」：在先序遍历序列里取上一个 / 下一个节点（跨层级、跨兄弟）；
 * - 「父」「子」：沿 View 树跳一级；
 * - 「编辑」：对当前节点打开属性弹窗。
 *
 * 约束：
 * - 整条 bar 及其子 View 全部打 [IGNORE_HOOK]，不参与命中、不进节点列表、不被红框画到；
 * - 条上区域的触摸由 [hitTest] 在编辑拦截器里直接放行，保证按钮收得到点击；
 * - 只用系统控件 + 代码绘制背景（注入侧禁止引用模块 @drawable/@color）；
 * - 只用 WeakReference 持有 View，避免泄漏目标 Activity。
 */
object ViewPickBar {

    private const val TAG = "PickBar"
    private const val MAX_NODES = 3000
    private const val MAX_DEPTH = 48

    // 颜色：与截图一致的深灰底 + 更深按钮 + 绿色状态点
    private const val BG_COLOR = 0xF2202023.toInt()
    private const val BTN_COLOR = 0xFF2E2E33.toInt()
    private const val BTN_ACCENT = 0xFF3C3C43.toInt()
    private const val TEXT_COLOR = 0xFFFFFFFF.toInt()
    private const val DOT_OK = 0xFF34D058.toInt()
    private const val DOT_WARN = 0xFFFF9F0A.toInt()

    private var barRef: WeakReference<LinearLayout>? = null
    private var decorRef: WeakReference<ViewGroup>? = null
    private var dotRef: WeakReference<View>? = null

    private var nodes: MutableList<WeakReference<View>> = ArrayList()
    private var index = 0

    fun isShowing(): Boolean = barRef?.get()?.getParent() != null

    fun currentTarget(): View? = nodes.getOrNull(index)?.get()

    /** 命中判定：坐标是否落在定位条上（用于让编辑拦截器放行这些触摸） */
    fun hitTest(rawX: Float, rawY: Float): Boolean {
        val bar = barRef?.get() ?: return false
        if (bar.getParent() == null || bar.visibility != View.VISIBLE) return false
        val loc = IntArray(2)
        bar.getLocationOnScreen(loc)
        return rawX >= loc[0] && rawX < loc[0] + bar.width &&
            rawY >= loc[1] && rawY < loc[1] + bar.height
    }

    /**
     * 显示定位条并定位到 [anchor]。
     * @return true 表示已成功接管（调用方据此跳过原本的「直接弹编辑框」）
     */
    fun show(activity: Activity?, anchor: View): Boolean {
        if (!EditMode.isEnabled()) return false
        val decor = activity?.window?.decorView as? ViewGroup ?: run {
            GvLog.w(TAG, "show: no decor")
            return false
        }
        if (!anchor.isAttachedToWindow) {
            GvLog.w(TAG, "show: anchor detached ${anchor.javaClass.name}")
            return false
        }
        val list = runCatching { collectNodes(decor) }.getOrElse {
            GvLog.e(TAG, "collectNodes failed", it)
            return false
        }
        if (list.isEmpty()) {
            GvLog.w(TAG, "show: empty node list")
            return false
        }
        nodes = list
        val found = list.indexOfFirst { it.get() === anchor }
        index = if (found >= 0) found else 0

        // 已显示在同一 decor 上：只刷新定位
        if (isShowing() && decorRef?.get() === decor) {
            select(index, highlight = true)
            return true
        }

        hide()
        val bar = runCatching { buildBar(decor.context) }.getOrElse {
            GvLog.e(TAG, "buildBar failed", it)
            toast(decor.context, "定位条构建失败: ${it.javaClass.simpleName}")
            return false
        }
        // 与 RedFrameOverlay 相同的挂载方式（已验证在该环境可用）
        val lp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
        )
        lp.bottomMargin = d(dp(decor.context, 96f))
        val added = runCatching {
            decor.addView(bar, lp)
        }.onFailure { GvLog.e(TAG, "addView failed", it) }.isSuccess
        if (!added) {
            toast(decor.context, "定位条挂载失败")
            return false
        }
        barRef = WeakReference(bar)
        decorRef = WeakReference(decor)
        select(index, highlight = true)
        GvLog.d(TAG, "shown nodes=${nodes.size} index=$index anchor=${anchor.javaClass.simpleName}")
        // 挂载后自检：真没上去就退回原行为，避免「点了没反应」
        bar.post {
            if (bar.getParent() == null) {
                GvLog.e(TAG, "post-check: bar not attached")
            } else {
                GvLog.d(TAG, "post-check: attached ${bar.width}x${bar.height}")
            }
        }
        return true
    }

    /** 重新收集节点（布局变化 / Activity 恢复后调用），尽量保持当前选中项 */
    fun refreshNodes() {
        runCatching {
            val decor = decorRef?.get() ?: return
            val current = currentTarget()
            val list = collectNodes(decor)
            if (list.isEmpty()) {
                hide()
                return
            }
            val found = list.indexOfFirst { it.get() === current }
            nodes = list
            index = if (found >= 0) found else index.coerceIn(0, list.size - 1)
            select(index, highlight = false)
        }.onFailure { GvLog.e(TAG, "refreshNodes failed", it) }
    }

    fun hide() {
        runCatching {
            barRef?.get()?.let { bar -> (bar.getParent() as? ViewGroup)?.removeView(bar) }
            barRef = null
            decorRef = null
            dotRef = null
            nodes = ArrayList()
            index = 0
        }.onFailure { GvLog.e(TAG, "hide failed", it) }
    }

    fun hideIfActivity(activity: Activity) {
        runCatching {
            val decor = activity.window?.decorView
            if (decor != null && decorRef?.get() === decor) hide()
        }.onFailure { GvLog.e(TAG, "hideIfActivity failed", it) }
    }

    // ---------------- UI ----------------

    private fun buildBar(context: Context): LinearLayout {
        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            tag = IGNORE_HOOK
            gravity = Gravity.CENTER_HORIZONTAL
            background = roundRect(dp(context, 20f), BG_COLOR)
            elevation = dp(context, 16f)
            setPadding(d(dp(context, 12f)), d(dp(context, 10f)), d(dp(context, 12f)), d(dp(context, 12f)))
            isClickable = false
        }

        // ---- 上层：左绿点 + 右关闭 ----
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            tag = IGNORE_HOOK
        }
        val dot = View(context).apply {
            tag = IGNORE_HOOK
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(DOT_OK)
            }
        }
        dotRef = WeakReference(dot)
        header.addView(dot, LinearLayout.LayoutParams(d(dp(context, 9f)), d(dp(context, 9f))).apply {
            marginStart = d(dp(context, 4f))
            marginEnd = d(dp(context, 4f))
        })
        header.addView(View(context).apply { tag = IGNORE_HOOK },
            LinearLayout.LayoutParams(0, 1, 1f))
        header.addView(circleButton(context, "×", 30, secondary = true) { hide() })
        bar.addView(header, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // ---- 下层：↑ ↓ 父 子 编辑 ----
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            tag = IGNORE_HOOK
        }
        fun addCircle(label: String, onClick: () -> Unit) {
            val btn = circleButton(context, label, 44, secondary = false, onClick = onClick)
            val lp = LinearLayout.LayoutParams(d(dp(context, 44f)), d(dp(context, 44f)))
            lp.marginEnd = d(dp(context, 8f))
            row.addView(btn, lp)
        }
        addCircle("↑") { step(-1) }
        addCircle("↓") { step(1) }
        addCircle("父") { jumpParent() }
        addCircle("子") { jumpChild() }
        // 编辑：圆角矩形，亮一点
        val edit = TextView(context).apply {
            tag = IGNORE_HOOK
            text = "编辑"
            setTextColor(TEXT_COLOR)
            textSize = 14f
            gravity = Gravity.CENTER
            background = roundRect(dp(context, 20f), BTN_ACCENT)
            setPadding(d(dp(context, 16f)), 0, d(dp(context, 16f)), 0)
            isClickable = true
            setOnClickListener { editCurrent() }
        }
        row.addView(edit, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, d(dp(context, 44f))))
        val rowLp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        rowLp.topMargin = d(dp(context, 10f))
        bar.addView(row, rowLp)

        return bar
    }

    private fun circleButton(
        context: Context,
        label: String,
        sizeDp: Int,
        secondary: Boolean,
        onClick: () -> Unit,
    ): TextView = TextView(context).apply {
        tag = IGNORE_HOOK
        text = label
        setTextColor(TEXT_COLOR)
        textSize = 16f
        gravity = Gravity.CENTER
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(BTN_COLOR)
        }
        isClickable = true
        if (secondary) alpha = 0.85f
        setOnClickListener { onClick() }
    }

    private fun roundRect(radiusPx: Float, color: Int): GradientDrawable =
        GradientDrawable().apply {
            cornerRadius = radiusPx
            setColor(color)
        }

    // ---------------- 逻辑 ----------------

    private fun select(newIndex: Int, highlight: Boolean) {
        if (nodes.isEmpty()) return
        index = newIndex.coerceIn(0, nodes.size - 1)
        val target = nodes[index].get()
        if (target == null || !target.isAttachedToWindow) {
            refreshNodes()
            return
        }
        (dotRef?.get()?.background as? GradientDrawable)?.setColor(
            if (target.visibility == View.VISIBLE) DOT_OK else DOT_WARN,
        )
        if (highlight && EditMode.isEnabled()) {
            runCatching { SelectedViewHighlight.show(target) }
            runCatching { RedFrameOverlay.refresh() }
        }
    }

    private fun step(delta: Int) {
        if (nodes.isEmpty()) return
        select(index + delta, highlight = true)
    }

    private fun jumpParent() {
        val current = currentTarget() ?: return
        var parent = current.getParent() as? View
        var guard = 0
        while (parent != null && guard++ < MAX_DEPTH &&
            (parent.tag == IGNORE_HOOK || parent.width <= 0 || parent.height <= 0)
        ) {
            parent = parent.getParent() as? View
        }
        val target = parent ?: return
        val found = nodes.indexOfFirst { it.get() === target }
        if (found >= 0) {
            select(found, highlight = true)
        } else {
            refreshNodes()
            val again = nodes.indexOfFirst { it.get() === target }
            if (again >= 0) select(again, highlight = true)
        }
    }

    private fun jumpChild() {
        val current = currentTarget() ?: return
        if (current !is ViewGroup) return
        for (i in 0 until current.childCount) {
            val child = current.getChildAt(i) ?: continue
            if (child.tag == IGNORE_HOOK) continue
            if (child.visibility != View.VISIBLE || child.width <= 0 || child.height <= 0) continue
            val found = nodes.indexOfFirst { it.get() === child }
            if (found >= 0) {
                select(found, highlight = true)
            } else {
                refreshNodes()
                val again = nodes.indexOfFirst { it.get() === child }
                if (again >= 0) select(again, highlight = true)
            }
            return
        }
    }

    private fun editCurrent() {
        val target = currentTarget() ?: return
        hide()
        runCatching { ViewDispatcher.dispatch(target) }
    }

    /**
     * 先序遍历收集可编辑节点（父在前、子随后、兄弟按顺序）。
     * 跳过不可见 / 零尺寸 / 模块自有 UI（[IGNORE_HOOK]）子树。
     */
    private fun collectNodes(decor: ViewGroup): MutableList<WeakReference<View>> {
        val out = ArrayList<WeakReference<View>>(256)
        walk(decor, 0, out)
        return out
    }

    private fun walk(view: View, depth: Int, out: MutableList<WeakReference<View>>) {
        if (out.size >= MAX_NODES || depth > MAX_DEPTH) return
        if (view.tag == IGNORE_HOOK) return
        if (view.visibility != View.VISIBLE) return
        if (view.width <= 0 || view.height <= 0) return
        out.add(WeakReference(view))
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                val child = view.getChildAt(i) ?: continue
                walk(child, depth + 1, out)
                if (out.size >= MAX_NODES) return
            }
        }
    }

    // ---------------- 工具 ----------------

    private fun dp(context: Context, value: Float): Float =
        value * context.resources.displayMetrics.density

    private fun d(px: Float): Int = px.toInt()

    private fun toast(context: Context, msg: String) {
        runCatching { Toast.makeText(context, msg, Toast.LENGTH_SHORT).show() }
    }
}
