package com.godviewer.app.target.edit

import android.app.Activity
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import com.godviewer.app.shared.IGNORE_HOOK
import com.godviewer.app.shared.GvLog
import com.godviewer.app.target.dispatch.ViewDispatcher
import java.lang.ref.WeakReference

/**
 * 编辑模式的「精准定位条」（对标上帝模式的 node selector）。
 *
 * 点选控件后不立刻弹编辑框，而是先在屏幕底部挂一条定位条：
 * - SeekBar：按**先序遍历顺序**在整屏所有可编辑节点间移动（拖到哪就选中哪个，含父子/兄弟层级）；
 * - 「父」「子」：沿 View 树跳一级；「上」「下」：相邻节点；「编辑」：对当前节点打开属性弹窗。
 *
 * 约束：
 * - 整条 bar 及其子 View 全部打 [IGNORE_HOOK]，不参与命中、不会被红框/选中框画到、也不进节点列表；
 * - 只用系统控件 + 代码绘制的背景（不引用模块 @drawable/@color —— 注入侧引用会被目标资源表解析炸掉）；
 * - 节点列表上限 [MAX_NODES]，避免超大界面卡顿。
 */
object ViewPickBar {

    private const val TAG = "PickBar"
    private const val MAX_NODES = 3000

    private const val BG_COLOR = 0xE61C1C1E.toInt()
    private const val BTN_COLOR = 0xFF2C2C2E.toInt()
    private const val BTN_ACCENT = 0xFF3A3A3C.toInt()
    private const val TEXT_COLOR = 0xFFFFFFFF.toInt()
    private const val TEXT_DIM = 0xFFB0B0B6.toInt()

    private var barRef: WeakReference<LinearLayout>? = null
    private var decorRef: WeakReference<ViewGroup>? = null
    private var infoRef: WeakReference<TextView>? = null
    private var seekRef: WeakReference<SeekBar>? = null

    private var nodes: MutableList<WeakReference<View>> = ArrayList()
    private var index = 0

    fun isShowing(): Boolean = barRef?.get()?.getParent() != null

    fun currentTarget(): View? = nodes.getOrNull(index)?.get()

    /**
     * 显示定位条并定位到 [anchor]。
     * @return true 表示成功显示（调用方据此决定是否跳过原本的「直接弹编辑框」行为）
     */
    fun show(activity: Activity?, anchor: View): Boolean {
        return runCatching {
            if (!EditMode.isEnabled()) return false
            val decor = activity?.window?.decorView as? ViewGroup ?: return false
            if (!anchor.isAttachedToWindow) return false
            val list = collectNodes(decor)
            if (list.isEmpty()) return false
            val found = list.indexOfFirst { it.get() === anchor }
            nodes = list
            index = if (found >= 0) found else 0
            if (isShowing() && decorRef?.get() === decor) {
                refreshUi()
                select(index, highlight = true)
                return true
            }
            hide()
            val bar = buildBar(decor.context)
            decor.addView(
                bar,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM,
                ).apply {
                    val m = dp(decor.context, 10f).toInt()
                    setMargins(m, 0, m, dp(decor.context, 28f).toInt())
                },
            )
            barRef = WeakReference(bar)
            decorRef = WeakReference(decor)
            refreshUi()
            select(index, highlight = true)
            GvLog.d(TAG, "shown nodes=${nodes.size} index=$index")
            true
        }.onFailure { GvLog.e(TAG, "show failed", it) }.getOrDefault(false)
    }

    /** 重新收集节点（布局变化后调用），尽量保持当前选中项 */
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
            refreshUi()
        }.onFailure { GvLog.e(TAG, "refreshNodes failed", it) }
    }

    fun hide() {
        runCatching {
            barRef?.get()?.let { bar -> (bar.getParent() as? ViewGroup)?.removeView(bar) }
            barRef = null
            decorRef = null
            infoRef = null
            seekRef = null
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
            setPadding(dp(context, 10f).toInt(), dp(context, 8f).toInt(), dp(context, 10f).toInt(), dp(context, 8f).toInt())
            background = GradientDrawable().apply {
                cornerRadius = dp(context, 14f).toFloat()
                setColor(BG_COLOR)
            }
            // bar 自身不消费编辑点击（子 View 才可点）
            isClickable = false
        }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            tag = IGNORE_HOOK
        }
        val info = TextView(context).apply {
            tag = IGNORE_HOOK
            setTextColor(TEXT_COLOR)
            textSize = 13f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, 0, dp(context, 8f).toInt(), 0)
        }
        header.addView(info, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(
            makeButton(context, "×", secondary = true) { hide() },
        )
        infoRef = WeakReference(info)
        bar.addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val seek = SeekBar(context).apply {
            tag = IGNORE_HOOK
            max = 0
            progress = 0
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) select(progress, highlight = true)
                }

                override fun onStartTrackingTouch(sb: SeekBar?) = Unit
                override fun onStopTrackingTouch(sb: SeekBar?) = Unit
            })
        }
        seekRef = WeakReference(seek)
        bar.addView(seek, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            tag = IGNORE_HOOK
        }
        fun addAction(label: String, accent: Boolean = false, action: () -> Unit) {
            val btn = makeButton(context, label, secondary = !accent) { action() }
            val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            lp.marginEnd = dp(context, 4f).toInt()
            row.addView(btn, lp)
        }
        addAction("↑") { move(-1) }
        addAction("↓") { move(1) }
        addAction("父") { jumpParent() }
        addAction("子") { jumpChild() }
        addAction("编辑", accent = true) { editCurrent() }
        bar.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        return bar
    }

    private fun makeButton(
        context: Context,
        label: String,
        secondary: Boolean,
        onClick: () -> Unit,
    ): TextView = TextView(context).apply {
        tag = IGNORE_HOOK
        text = label
        setTextColor(if (secondary) TEXT_DIM else TEXT_COLOR)
        textSize = 13f
        gravity = Gravity.CENTER
        setPadding(dp(context, 6f).toInt(), dp(context, 6f).toInt(), dp(context, 6f).toInt(), dp(context, 6f).toInt())
        background = GradientDrawable().apply {
            cornerRadius = dp(context, 8f).toFloat()
            setColor(if (secondary) BTN_COLOR else BTN_ACCENT)
        }
        isClickable = true
        setOnClickListener { onClick() }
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
        seekRef?.get()?.let { if (it.progress != index) it.progress = index }
        updateInfo(target)
        if (highlight && EditMode.isEnabled()) {
            runCatching { SelectedViewHighlight.show(target) }
            runCatching { RedFrameOverlay.refresh() }
        }
    }

    private fun move(step: Int) {
        select(index + step, highlight = true)
    }

    private fun jumpParent() {
        val current = currentTarget() ?: return
        var parent = current.getParent() as? View
        while (parent != null && (parent.tag == IGNORE_HOOK || parent.width <= 0 || parent.height <= 0)) {
            parent = parent.getParent() as? View
        }
        val target = parent ?: return
        val found = nodes.indexOfFirst { it.get() === target }
        if (found >= 0) {
            select(found, highlight = true)
        } else {
            // 节点列表可能已过期：重建后再试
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
        GvLog.d(TAG, "edit current ${target.javaClass.name}")
        val dispatched = runCatching { ViewDispatcher.dispatch(target) }.getOrDefault(false)
        if (dispatched) {
            runCatching { hide() }
        }
    }

    private fun refreshUi() {
        val seek = seekRef?.get() ?: return
        runCatching {
            seek.max = (nodes.size - 1).coerceAtLeast(0)
            if (seek.progress != index) seek.progress = index
        }
        currentTarget()?.let { updateInfo(it) }
    }

    private fun updateInfo(target: View) {
        val info = infoRef?.get() ?: return
        val depth = depthOf(target)
        val name = target.javaClass.simpleName.ifBlank { target.javaClass.name }
        val id = runCatching { target.resources.getResourceEntryName(target.id) }.getOrNull()
        val idPart = if (!id.isNullOrBlank()) "#$id " else ""
        info.text = buildString {
            append('#').append(index + 1).append('/').append(nodes.size)
            append("  d").append(depth)
            append("  ").append(idPart).append(name)
            append("  ").append(target.width).append('x').append(target.height)
        }
    }

    private fun depthOf(view: View): Int {
        var depth = 0
        var parent = view.getParent()
        while (parent is View) {
            depth++
            parent = parent.getParent()
        }
        return depth
    }

    /**
     * 先序遍历收集可编辑节点（父在前、子随后、兄弟按顺序），与 SeekBar 的进度顺序一致。
     * 跳过不可见 / 零尺寸 / 模块自有 UI（[IGNORE_HOOK]）子树。
     */
    private fun collectNodes(decor: ViewGroup): MutableList<WeakReference<View>> {
        val out = ArrayList<WeakReference<View>>(256)
        fun walk(view: View) {
            if (out.size >= MAX_NODES) return
            if (view.tag == IGNORE_HOOK) return
            if (view.visibility != View.VISIBLE) return
            if (view.width <= 0 || view.height <= 0) return
            out.add(WeakReference(view))
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) {
                    val child = view.getChildAt(i) ?: continue
                    walk(child)
                    if (out.size >= MAX_NODES) return
                }
            }
        }
        for (i in 0 until decor.childCount) {
            val child = decor.getChildAt(i) ?: continue
            walk(child)
            if (out.size >= MAX_NODES) break
        }
        return out
    }

    private fun dp(context: Context, value: Float): Float = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        value,
        context.resources.displayMetrics,
    )
}
