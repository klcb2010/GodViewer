package com.godviewer.app.target.flutter

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Rect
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
import com.godviewer.app.target.edit.EditMode
import com.godviewer.app.target.hook.ModuleRes.moduleRes
import java.lang.ref.WeakReference

/**
 * Flutter 页面的「精准定位条」——和原生 [com.godviewer.app.target.edit.ViewPickBar] 同款版式，
 * 数据源换成 Flutter 语义树节点。
 *
 * 为什么需要它：Flutter 页面整屏是一个 FlutterView，没有原生 View 层级，点中的永远是最深的
 * 语义节点（一个图标/一段字）。想隐藏「整个背景/整张卡」时，父容器节点根本选不到。
 * 定位条用 SeekBar 遍历语义树（先序，**父容器排在子节点前面**），滑到容器节点再点 ⊘ 即可：
 * - 节点有 identifier/label/value → 存语义规则（精确）
 * - 没有标识的纯容器 → 存区域规则（按归一化矩形遮罩）
 *
 * 和原生条一样：⊘ 隐藏、↩ 撤销上一步隐藏、⇄ 左右换边、↑/↓ 步进。
 */
object FlutterPickBar {

    private const val TAG = "FlutterPickBar"
    private const val BG_WHITE = 0xFFFFFFFF.toInt()
    private const val ZONE_GRAY = 0xFFF5F5F5.toInt()
    private const val ACCENT = 0xFF4A9EFF.toInt()

    private var panelRef: WeakReference<LinearLayout>? = null
    private var decorRef: WeakReference<ViewGroup>? = null
    private var sliderRef: WeakReference<SeekBar>? = null
    private var activityRef: WeakReference<Activity>? = null

    private var items: List<FlutterBridge.PickNode> = emptyList()
    private var index = 0
    private var bounds = Rect()
    private var atLeft = false
    private val undoKeys = ArrayList<String>()

    fun isShowing(): Boolean = panelRef?.get()?.getParent() != null

    /** 坐标是否落在定位条上（编辑拦截器据此整段放行触摸） */
    fun hitTest(rawX: Float, rawY: Float): Boolean {
        val panel = panelRef?.get() ?: return false
        if (panel.getParent() == null || panel.visibility != View.VISIBLE) return false
        val loc = IntArray(2)
        panel.getLocationOnScreen(loc)
        return rawX >= loc[0] && rawX < loc[0] + panel.width &&
            rawY >= loc[1] && rawY < loc[1] + panel.height
    }

    fun currentItem(): FlutterBridge.PickNode? = items.getOrNull(index)

    /** 显示（或更新）定位条并定位到 [anchor]；返回 true 表示已接管本次点击 */
    fun show(activity: Activity, anchor: FlutterSemanticsNode): Boolean {
        if (!EditMode.isEnabled()) return false
        val decor = activity.window?.decorView as? ViewGroup ?: run {
            GvLog.w(TAG, "show: no decor")
            return false
        }
        if (!FlutterBridge.flutterViewBounds(bounds)) {
            GvLog.w(TAG, "show: no flutter bounds")
            return false
        }
        val list = runCatching { FlutterBridge.pickableNodes(bounds) }
            .getOrDefault(emptyList())
        if (list.isEmpty()) {
            GvLog.w(TAG, "show: empty nodes")
            return false
        }
        items = list
        val found = list.indexOfFirst { it.node === anchor || it.node.id == anchor.id }
        index = if (found >= 0) found else 0
        activityRef = WeakReference(activity)

        if (isShowing() && decorRef?.get() === decor) {
            sliderRef?.get()?.let {
                it.max = (items.size - 1).coerceAtLeast(0)
                it.progress = index
            }
            select(index)
            return true
        }

        hide()
        val context = decor.context
        val panel = runCatching { buildPanel(context) }.getOrElse {
            GvLog.e(TAG, "buildPanel failed", it)
            return false
        }
        val lp = FrameLayout.LayoutParams(
            d(dp(context, 64f)),
            d(dp(context, 420f)),
            if (atLeft) Gravity.CENTER_VERTICAL or Gravity.START
            else Gravity.CENTER_VERTICAL or Gravity.END,
        )
        val ok = runCatching { decor.addView(panel, lp) }.isSuccess
        if (!ok) return false
        panelRef = WeakReference(panel)
        decorRef = WeakReference(decor)
        select(index)
        GvLog.d(TAG, "shown nodes=${items.size} index=$index anchor=${anchor.id}")
        return true
    }

    fun hide() {
        runCatching {
            panelRef?.get()?.let { p -> (p.getParent() as? ViewGroup)?.removeView(p) }
            sliderRef?.get()?.let { s -> (s.parent as? ViewGroup)?.removeView(s) }
            runCatching { FlutterEditCoordinator.clearHighlight() }
            panelRef = null
            decorRef = null
            sliderRef = null
            activityRef = null
            items = emptyList()
            index = 0
        }.onFailure { GvLog.w(TAG, "hide failed", it) }
    }

    fun hideIfActivity(activity: Activity) {
        runCatching {
            val decor = activity.window?.decorView
            if (decor != null && decorRef?.get() === decor) hide()
        }.onFailure { GvLog.w(TAG, "hideIfActivity failed", it) }
    }

    // ---------------- 逻辑 ----------------

    private fun select(newIndex: Int) {
        if (items.isEmpty()) return
        index = newIndex.coerceIn(0, items.size - 1)
        sliderRef?.get()?.let { if (it.progress != index) it.progress = index }
        val act = activityRef?.get() ?: return
        val item = items.getOrNull(index) ?: return
        runCatching { FlutterEditCoordinator.showHighlight(act, item.rect) }
    }

    private fun step(delta: Int) {
        if (items.isEmpty()) return
        select(index + delta)
    }

    /** ⊘ 隐藏当前节点：有标识存语义规则，纯容器存区域规则 */
    private fun blockCurrent() {
        val act = activityRef?.get() ?: return
        val item = items.getOrNull(index) ?: return
        val node = item.node
        val rule = runCatching {
            if (FlutterRuleManager.canCapture(node)) {
                FlutterRuleManager.saveHideRule(act, node)
            } else {
                FlutterRuleManager.saveAreaRule(act, item.rect, bounds)
            }
        }.getOrNull()
        if (rule == null) {
            toast(act, "✖ 无法隐藏（节点无标识且区域过小）")
            return
        }
        undoKeys.add(rule.key())
        val how = if (rule.isAreaRule()) "区域" else "节点"
        GvLog.d(TAG, "hide saved how=$how key=${rule.key()}")
        toast(act, "✔ 已隐藏（$how），可点 ↩ 撤销")
        // 本节点已从界面上消失：从列表里摘掉，避免滑块停在空节点上
        val remain = items.filterIndexed { i, _ -> i != index }
        if (remain.isEmpty()) {
            FlutterEditCoordinator.clearHighlight()
            hide()
        } else {
            items = remain
            index = index.coerceIn(0, items.size - 1)
            sliderRef?.get()?.max = (items.size - 1).coerceAtLeast(0)
            select(index)
        }
    }

    /** ↩ 撤销上一次隐藏 */
    private fun revokeLast() {
        val act = activityRef?.get() ?: return
        while (undoKeys.isNotEmpty()) {
            val key = undoKeys.removeAt(undoKeys.size - 1)
            val rule = FlutterRuleManager
                .rulesForActivity(act.componentName.className)
                .firstOrNull { it.key() == key }
            if (rule != null) {
                runCatching { FlutterRuleManager.deleteRule(rule) }
                toast(act, "↩ 已撤销")
                return
            }
        }
        toast(act, "没有可撤销的记录")
    }

    private fun flipSide() {
        atLeft = !atLeft
        val panel = panelRef?.get() ?: return
        val lp = panel.layoutParams as? FrameLayout.LayoutParams ?: return
        lp.gravity = if (atLeft) Gravity.CENTER_VERTICAL or Gravity.START
        else Gravity.CENTER_VERTICAL or Gravity.END
        panel.layoutParams = lp
    }

    /** 打开该节点的完整操作弹窗（画板改字 / 点击它 / 框选区域 / 恢复显示） */
    private fun openNodeDialog() {
        val act = activityRef?.get() ?: return
        val item = items.getOrNull(index) ?: return
        runCatching {
            FlutterEditCoordinator.showNodeDialog(act, item.node, item.rect, bounds)
        }.onFailure { GvLog.w(TAG, "openNodeDialog failed", it) }
    }

    // ---------------- UI ----------------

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

        // ① 竖直 SeekBar
        val sliderFrame = FrameLayout(context).apply { tag = IGNORE_HOOK }
        val slider = SeekBar(context).apply {
            tag = IGNORE_HOOK
            rotation = -90f
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            isClickable = true
            max = (items.size - 1).coerceAtLeast(0)
            progress = index
            progressTintList = ColorStateList.valueOf(ACCENT)
            thumbTintList = ColorStateList.valueOf(ACCENT)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                    if (fromUser) select(progress)
                }

                override fun onStartTrackingTouch(sb: SeekBar) {
                    panelRef?.get()?.alpha = 0.35f
                }

                override fun onStopTrackingTouch(sb: SeekBar) {
                    panelRef?.get()?.alpha = 1f
                }
            })
        }
        sliderFrame.addView(
            slider,
            FrameLayout.LayoutParams(d(dp(context, 160f)), d(dp(context, 64f)), Gravity.CENTER),
        )
        val sfLp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, d(dp(context, 160f)),
        )
        sfLp.topMargin = d(dp(context, 10f))
        sfLp.bottomMargin = d(dp(context, 10f))
        panel.addView(sliderFrame, sfLp)
        sliderRef = WeakReference(slider)

        // ② ⊘ 屏蔽区
        val blockFrame = FrameLayout(context).apply {
            tag = IGNORE_HOOK
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadii = floatArrayOf(
                    0f, 0f, 0f, 0f,
                    dp(context, 8f), dp(context, 8f), dp(context, 8f), dp(context, 8f),
                )
                setColor(ZONE_GRAY)
            }
        }
        val blockBtn = iconButton(context, R.drawable.pickbar_block, "⊘") { blockCurrent() }
        blockFrame.addView(
            blockBtn,
            FrameLayout.LayoutParams(d(dp(context, 48f)), d(dp(context, 53f)), Gravity.CENTER),
        )
        panel.addView(
            blockFrame,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, d(dp(context, 49f))),
        )

        // ③ 撤销 / 换边 / 上 / 下 / 编辑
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

        // ④ 编辑（打开完整弹窗：改字 / 点击 / 框选 / 恢复）
        val edit = iconButton(context, 0, "✎") { openNodeDialog() }
        panel.addView(edit, LinearLayout.LayoutParams(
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
                setPadding(
                    d(dp(context, 12f)), d(dp(context, 12f)),
                    d(dp(context, 12f)), d(dp(context, 12f)),
                )
                background = ripple
                contentDescription = fallback
                isClickable = true
                setOnClickListener { onClick() }
            }
        }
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

    private fun toast(context: Context?, msg: String) {
        val ctx = context ?: return
        runCatching { android.widget.Toast.makeText(ctx, msg, android.widget.Toast.LENGTH_SHORT).show() }
    }

    private fun dp(context: Context, v: Float): Float = v * context.resources.displayMetrics.density

    private fun d(px: Float): Int = px.toInt()
}
