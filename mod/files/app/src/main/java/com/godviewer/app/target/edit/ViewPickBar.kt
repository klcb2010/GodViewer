package com.godviewer.app.target.edit

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.SeekBar
import com.godviewer.app.R
import com.godviewer.app.shared.GvLog
import com.godviewer.app.shared.IGNORE_HOOK
import com.godviewer.app.target.dispatch.ViewDispatcher
import com.godviewer.app.target.rule.ViewRuleManager
import com.godviewer.app.shared.model.ViewRule
import com.godviewer.app.target.hook.ModuleRes.moduleRes
import java.lang.ref.WeakReference

/**
 * 编辑模式的「精准定位条」——完全对标上帝模式 Xposed-GodMode 的 node selector。
 *
 * 版式照抄 GodMode `res/layout/layout_node_selector.xml`：
 * 右侧贴边、64dp 宽 × 420dp 高、白底 8dp 圆角（translationZ 9dp），自上而下：
 *
 *   ┌────────┐
 *   │  ║     │  ← 竖直 SeekBar（原控件 160x64，rotation=-90、layoutDirection=rtl）
 *   │  ║     │     遍历整屏节点，拖动即选中（那个"蓝点"就是它的 thumb）
 *   ├────────┤
 *   │   ⊘    │  ← 49dp 浅灰区（#f5f5f5，上直角下圆角）：屏蔽当前控件
 *   │   ↩    │  ← 撤销上一次屏蔽
 *   │   ⇄    │  ← 面板左右换边（避开被遮挡区域）
 *   │   ↑    │  ← 上一个节点
 *   │   ↓    │  ← 下一个节点
 *   └────────┘
 *
 * 与 GodMode 的差异（本模块需要）：
 * - 再次点击「当前已选中的那个控件」= 打开属性编辑弹窗（上帝模式没有属性弹窗）；
 * - 屏蔽只作用于当前进程（直接 GONE），撤销把它还原，不写任何规则文件；
 * - 整条面板打 [IGNORE_HOOK]，触摸由 [hitTest] 在编辑拦截器里整段放行。
 */
object ViewPickBar {

    private const val TAG = "PickBar"
    private const val MAX_NODES = 3000
    private const val MAX_DEPTH = 48

    // 颜色（对齐 GodMode 的 rounded_bg_full / rounded_bg_bottom_background）
    private const val BG_WHITE = 0xFFFFFFFF.toInt()
    private const val ZONE_GRAY = 0xFFF5F5F5.toInt()
    private const val ACCENT = 0xFF4A9EFF.toInt()

    private var panelRef: WeakReference<LinearLayout>? = null
    private var decorRef: WeakReference<ViewGroup>? = null
    private var sliderRef: WeakReference<SeekBar>? = null

    private var nodes: MutableList<WeakReference<View>> = ArrayList()
    private var index = 0
    private val blockedRules = ArrayList<ViewRule>()
    private var lastActivityRef: WeakReference<Activity>? = null
    private var atLeft = false

    fun isShowing(): Boolean = panelRef?.get()?.getParent() != null

    /** 把定位条提到父容器最上层（触摸拦截层/新加视图可能把它盖住） */
    fun bringToFront() {
        runCatching { panelRef?.get()?.let { if (it.getParent() != null) it.bringToFront() } }
    }

    fun currentTarget(): View? = nodes.getOrNull(index)?.get()

    /** 坐标是否落在定位条上（编辑拦截器据此整段放行，保证滑块与按钮收得到触摸） */
    fun hitTest(rawX: Float, rawY: Float): Boolean {
        val panel = panelRef?.get() ?: return false
        if (panel.getParent() == null || panel.visibility != View.VISIBLE) return false
        val loc = IntArray(2)
        panel.getLocationOnScreen(loc)
        return rawX >= loc[0] && rawX < loc[0] + panel.width &&
            rawY >= loc[1] && rawY < loc[1] + panel.height
    }

    /**
     * 显示定位条并定位到 [anchor]。
     * @return true 表示已接管本次点击（调用方跳过原本的「直接弹编辑框」）
     */
    fun show(activity: Activity?, anchor: View): Boolean {
        GvLog.d(TAG, "show enter enabled=${EditMode.isEnabled()} anchor=${anchor.javaClass.simpleName}")
        if (!EditMode.isEnabled()) return false
        val decor = activity?.window?.decorView as? ViewGroup ?: run {
            GvLog.w(TAG, "show: no decor")
            return false
        }
        if (!anchor.isAttachedToWindow) {
            GvLog.w(TAG, "show: anchor detached")
            return false
        }
        // 再次点同一个控件 = 进入属性编辑（本模块特有的入口）
        if (isShowing() && decorRef?.get() === decor && currentTarget() === anchor) {
            GvLog.d(TAG, "second tap on same view -> edit")
            editCurrent()
            return true
        }
        val list = runCatching { collectNodes(decor) }.getOrElse {
            GvLog.e(TAG, "collectNodes failed", it)
            return false
        }
        if (list.isEmpty()) {
            GvLog.w(TAG, "show: empty nodes")
            return false
        }
        nodes = list
        val found = list.indexOfFirst { it.get() === anchor }
        index = if (found >= 0) found else 0

        if (isShowing() && decorRef?.get() === decor) {
            sliderRef?.get()?.let { if (it.max != nodes.size - 1) it.max = nodes.size - 1 }
            if (sliderRef?.get()?.progress != index) sliderRef?.get()?.progress = index
            select(index, highlight = true)
            return true
        }

        hide()
        val panel = runCatching { buildPanel(decor.context) }.getOrElse {
            GvLog.e(TAG, "buildPanel failed", it)
            return false
        }
        val lp = FrameLayout.LayoutParams(
            d(dp(decor.context, 64f)),
            d(dp(decor.context, 420f)),
            if (atLeft) Gravity.CENTER_VERTICAL or Gravity.START
            else Gravity.CENTER_VERTICAL or Gravity.END,
        )
        val ok = runCatching { decor.addView(panel, lp) }
            .onFailure { GvLog.e(TAG, "addView failed", it) }
            .isSuccess
        if (!ok) return false
        panelRef = WeakReference(panel)
        decorRef = WeakReference(decor)
        select(index, highlight = true)
        GvLog.d(TAG, "shown nodes=${nodes.size} index=$index anchor=${anchor.javaClass.simpleName}")
        panel.post { GvLog.d(TAG, "attached=${panel.getParent() != null} ${panel.width}x${panel.height}") }
        return true
    }

    /** 布局变化后重建节点列表，尽量保持当前选中项 */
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
            sliderRef?.get()?.max = (nodes.size - 1).coerceAtLeast(0)
            select(index, highlight = false)
        }.onFailure { GvLog.e(TAG, "refreshNodes failed", it) }
    }

    fun hide() {
        runCatching {
            panelRef?.get()?.let { p -> (p.getParent() as? ViewGroup)?.removeView(p) }
            panelRef = null
            decorRef = null
            sliderRef = null
            nodes = ArrayList()
            index = 0
            blockedRules.clear()
            lastActivityRef = null
        }.onFailure { GvLog.e(TAG, "hide failed", it) }
    }

    fun hideIfActivity(activity: Activity) {
        runCatching {
            val decor = activity.window?.decorView
            if (decor != null && decorRef?.get() === decor) hide()
        }.onFailure { GvLog.e(TAG, "hideIfActivity failed", it) }
    }

    // ---------------- UI（照抄 layout_node_selector.xml） ----------------

    private fun buildPanel(context: Context): LinearLayout {
        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            tag = IGNORE_HOOK
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(context, 8f)
                setColor(BG_WHITE)
            }
            elevation = dp(context, 9f)
            clipToPadding = false
            clipChildren = false
            isClickable = false
        }

        // ① 竖直 SeekBar：外层 160dp 高，控件 160x64 旋转 -90
        val sliderFrame = FrameLayout(context).apply { tag = IGNORE_HOOK }
        val slider = SeekBar(context).apply {
            tag = IGNORE_HOOK
            rotation = -90f
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            isClickable = true
            max = (nodes.size - 1).coerceAtLeast(0)
            progress = index
            progressTintList = ColorStateList.valueOf(ACCENT)
            thumbTintList = ColorStateList.valueOf(ACCENT)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                    if (fromUser) select(progress, highlight = true)
                }

                override fun onStartTrackingTouch(sb: SeekBar) {
                    panelRef?.get()?.alpha = 0.35f
                }

                override fun onStopTrackingTouch(sb: SeekBar) {
                    panelRef?.get()?.alpha = 1f
                }
            })
        }
        sliderFrame.addView(slider, FrameLayout.LayoutParams(
            d(dp(context, 160f)), d(dp(context, 64f)), Gravity.CENTER))
        val sfLp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, d(dp(context, 160f)))
        sfLp.topMargin = d(dp(context, 10f))
        sfLp.bottomMargin = d(dp(context, 10f))
        panel.addView(sliderFrame, sfLp)
        sliderRef = WeakReference(slider)

        // ② 屏蔽区：49dp 浅灰，上直角下圆角，内含 48x53 的 ic_block
        val blockFrame = FrameLayout(context).apply {
            tag = IGNORE_HOOK
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadii = floatArrayOf(0f, 0f, 0f, 0f, dp(context, 8f), dp(context, 8f), dp(context, 8f), dp(context, 8f))
                setColor(ZONE_GRAY)
            }
        }
        val blockBtn = iconButton(context, R.drawable.pickbar_block, "⊘") { blockCurrent() }
        blockFrame.addView(blockBtn, FrameLayout.LayoutParams(
            d(dp(context, 48f)), d(dp(context, 53f)), Gravity.CENTER))
        panel.addView(blockFrame, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, d(dp(context, 49f))))

        // ③ 撤销 / 换边 / 上 / 下
        val revoke = iconButton(context, R.drawable.pickbar_revoke, "↩") { revokeLast() }
        panel.addView(revoke, LinearLayout.LayoutParams(
            d(dp(context, 48f)), d(dp(context, 48f))).apply { gravity = Gravity.CENTER_HORIZONTAL })

        val exchange = iconButton(context, R.drawable.pickbar_exchange, "⇄") { flipSide() }
        panel.addView(exchange, LinearLayout.LayoutParams(
            d(dp(context, 48f)), d(dp(context, 48f))).apply { gravity = Gravity.CENTER_HORIZONTAL })

        val up = iconButton(context, R.drawable.pickbar_up, "↑") { step(-1) }
        panel.addView(up, LinearLayout.LayoutParams(
            d(dp(context, 48f)), d(dp(context, 48f))).apply { gravity = Gravity.CENTER_HORIZONTAL })

        val down = iconButton(context, R.drawable.pickbar_down, "↓") { step(1) }
        panel.addView(down, LinearLayout.LayoutParams(
            d(dp(context, 48f)), d(dp(context, 48f))).apply { gravity = Gravity.CENTER_HORIZONTAL })

        return panel
    }

    private fun iconButton(context: Context, resId: Int, fallback: String, onClick: () -> Unit): View {
        val drawable = runCatching { moduleRes.getDrawable(resId, null) }.getOrNull()
        val ripple = RippleDrawable(ColorStateList.valueOf(0x33000000), null, null)
        if (drawable != null) {
            return ImageButton(context).apply {
                tag = IGNORE_HOOK
                setImageDrawable(drawable)
                scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                setPadding(d(dp(context, 12f)), d(dp(context, 12f)), d(dp(context, 12f)), d(dp(context, 12f)))
                background = ripple
                contentDescription = fallback
                isClickable = true
                setOnClickListener { onClick() }
            }
        }
        // 资源没打进包时退化成符号按钮，保证仍可点
        GvLog.w(TAG, "drawable $resId missing, fallback=$fallback")
        return android.widget.TextView(context).apply {
            tag = IGNORE_HOOK
            text = fallback
            textSize = 20f
            gravity = Gravity.CENTER
            setTextColor(0xFF333333.toInt())
            background = ripple
            isClickable = true
            setOnClickListener { onClick() }
        }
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
        sliderRef?.get()?.let { if (it.progress != index) it.progress = index }
        if (highlight && EditMode.isEnabled()) {
            runCatching { SelectedViewHighlight.show(target) }
            runCatching { RedFrameOverlay.refresh() }
        }
    }

    private fun step(delta: Int) {
        if (nodes.isEmpty()) return
        select(index + delta, highlight = true)
    }

    /**
     * ⊘ 屏蔽：写一条 **visibility=GONE 的持久化规则**（走本模块规则系统，
     * 规则管理里能看到、能删、重启后仍然生效），而不是裸改 visibility。
     */
    private fun blockCurrent() {
        val view = currentTarget() ?: return
        val before = runCatching { ViewRuleManager.allRules().size }.getOrDefault(-1)
        var savedKey = ""
        runCatching {
            SelectedViewHighlight.clear()
            val activity = ViewRuleManager.activityFor(view)
            val rule = ViewRuleManager.createRule(view)
                ?: throw IllegalStateException("cannot build rule key for this view")
            rule.modified = rule.modified.copy(visibility = View.GONE)
            rule.changedVisibility = true
            ViewRuleManager.saveRule(rule)
            if (activity != null) {
                lastActivityRef = WeakReference(activity)
                ViewRuleManager.applyRuleToView(view, rule)
            } else {
                view.visibility = View.GONE
            }
            blockedRules.add(rule)
            savedKey = rule.key().toString()
            GvLog.d(TAG, "block rule saved ${view.javaClass.simpleName} key=$savedKey")
        }.onFailure {
            GvLog.e(TAG, "block failed, fallback to plain GONE", it)
            runCatching { view.visibility = View.GONE }
        }
        // 可见反馈：让"到底有没有写成规则"当场可见，不用等重启才知道
        val after = runCatching { ViewRuleManager.allRules().size }.getOrDefault(-1)
        val persistState = runCatching { ViewRuleManager.isPersistent() }.getOrDefault(false)
        val msg = when {
            savedKey.isEmpty() -> "✖ 规则未生成（该控件无法定位），仅临时隐藏"
            after > before -> "✔ 已记录规则：$before → $after 条${if (persistState) "" else "（⚠未落盘）"}"
            else -> "⚠ 规则已覆盖写入（仍是 $after 条）${if (persistState) "" else "（⚠未落盘）"}"
        }
        toast(decorRef?.get()?.context, msg)
        nodes.removeAt(index)
        index = index.coerceIn(0, (nodes.size - 1).coerceAtLeast(0))
        sliderRef?.get()?.max = (nodes.size - 1).coerceAtLeast(0)
        if (nodes.isNotEmpty()) select(index, highlight = true) else hide()
    }

    /** ↩ 撤销上一次屏蔽：删掉那条规则并把视图还原 */
    private fun revokeLast() {
        while (blockedRules.isNotEmpty()) {
            val rule = blockedRules.removeAt(blockedRules.size - 1)
            runCatching {
                val activity = lastActivityRef?.get()
                ViewRuleManager.deleteRule(rule, listOfNotNull(activity))
                GvLog.d(TAG, "revoke rule ${rule.viewClass}")
            }.onFailure { GvLog.e(TAG, "revoke failed", it) }
            refreshNodes()
            return
        }
    }

    /** ⇄ 面板左右换边（避开被遮挡区域，上帝模式同款语义） */
    private fun flipSide() {
        atLeft = !atLeft
        val panel = panelRef?.get() ?: return
        val lp = panel.layoutParams as? FrameLayout.LayoutParams ?: return
        lp.gravity = if (atLeft) Gravity.CENTER_VERTICAL or Gravity.START
        else Gravity.CENTER_VERTICAL or Gravity.END
        panel.layoutParams = lp
        GvLog.d(TAG, "flip side atLeft=$atLeft")
    }

    private fun editCurrent() {
        val target = currentTarget() ?: return
        hide()
        runCatching { ViewDispatcher.dispatch(target) }
    }

    /** 先序遍历收集可编辑节点（与 GodMode ViewHelper.buildViewNodes 顺序一致） */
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

    private fun toast(context: Context?, msg: String) {
        val ctx = context ?: return
        runCatching { android.widget.Toast.makeText(ctx, msg, android.widget.Toast.LENGTH_SHORT).show() }
    }

    private fun dp(context: Context, v: Float): Float = v * context.resources.displayMetrics.density

    private fun d(px: Float): Int = px.toInt()
}
