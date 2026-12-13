package com.godviewer.app.host.control

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.godviewer.app.BuildConfig
import com.godviewer.app.host.prefs.HostPrefs
import com.godviewer.app.host.service.LspService
import com.godviewer.app.shared.GvLog
import com.godviewer.app.shared.control.HostControlBridge

/**
 * 主动跟踪前台应用：本体通知显示期间定时问一次系统「谁在前台」，变了就把通知目标切过去。
 *
 * 三条硬规则：
 * 1. **只认 LSPosed 作用域里的应用**。探针能看到任何 app 的前台事件（Firefox、电信客户端、
 *    桌面…），跟着它们走就是「乱读非目标 APP」；不在作用域里的一律不采纳。
 * 2. **目标端上报优先**。15 秒内收到过上报就以它为准 —— 探针分不清「后台被拉起的
 *    瞬时前台」，容易把通知顶到别的应用上。
 * 3. 探针兜底时要求**连续两次观测到同一个新包名**才采纳，过滤瞬时抢前台。
 */
object ForegroundTracker {

    private const val TAG = "ForegroundTracker"
    private const val INTERVAL_MS = 1500L

    /** 目标端上报的「新鲜期」：这段时间内探针不参与 */
    private const val REPORT_TRUST_MS = 15_000L

    /** 连续多少次查不到就自动停（没授权 / 系统不给数据时别白耗电） */
    private const val MAX_MISS = 20

    private val handler = Handler(Looper.getMainLooper())
    private var app: Context? = null
    private var running = false
    private var miss = 0
    private var pendingPkg: String? = null
    private var pendingCount = 0

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            runCatching { poll() }
            if (running) handler.postDelayed(this, INTERVAL_MS)
        }
    }

    fun start(context: Context) {
        val ctx = context.applicationContext
        app = ctx
        if (running) return
        running = true
        miss = 0
        pendingPkg = null
        pendingCount = 0
        handler.postDelayed(tick, INTERVAL_MS)
        GvLog.d(TAG, "tracker started")
    }

    fun stop() {
        if (!running) return
        running = false
        handler.removeCallbacks(tick)
        pendingPkg = null
        pendingCount = 0
        GvLog.d(TAG, "tracker stopped")
    }

    private fun poll() {
        val ctx = app ?: return
        if (!HostPrefs.isHostNotifyEnabled(ctx)) {
            stop()
            return
        }
        val actual = ForegroundProbe.currentPackage(ctx)
        if (actual == null || actual == BuildConfig.PACKAGE_NAME) {
            if (++miss >= MAX_MISS) {
                GvLog.d(TAG, "no foreground info after $miss tries, stop")
                stop()
            }
            return
        }
        miss = 0

        val scope = LspService.scope()
        val current = HostControlBridge.currentTarget(ctx)

        // 1) 当前目标本身不在作用域里（历史版本被探针误采纳过）：纠正回最近的合法目标
        val curPkg = current?.packageName
        if (scope.isNotEmpty() && curPkg != null && curPkg !in scope) {
            val fallback = HostControlBridge.recentTargets(ctx, exclude = curPkg, maxAgeMs = 0L)
                .firstOrNull { it in scope }
            if (fallback != null) {
                HostControlBridge.saveTargetState(
                    ctx,
                    fallback,
                    ForegroundProbe.labelOf(ctx, fallback),
                    editEnabled = HostControlBridge.rememberedEditEnabled(ctx, fallback) ?: false,
                    markReported = false,
                )
            } else {
                HostControlBridge.clearTargetState(ctx)
            }
            HostControlNotifier.refresh(ctx)
            GvLog.i(TAG, "target out of scope ($curPkg) -> ${fallback ?: "none"}")
            return
        }

        // 2) 作用域未知时不采纳探针（宁可不跟随，也不乱猜）
        if (scope.isEmpty()) {
            GvLog.diag(TAG, "[GV-EDIT-DIAG] scope unknown, skip probe $actual")
            return
        }
        // 探针结果不在作用域：忽略（不能把 Firefox 之类当成目标）
        if (actual !in scope) {
            GvLog.diag(TAG, "[GV-EDIT-DIAG] probe skip out-of-scope $actual")
            pendingPkg = null
            pendingCount = 0
            return
        }

        // 3) 与当前目标一致：无需处理
        if (curPkg == actual) {
            pendingPkg = null
            pendingCount = 0
            return
        }

        // 4) 目标端刚上报过：以它为准，探针不抢
        if (current != null && System.currentTimeMillis() - current.updatedAt < REPORT_TRUST_MS) {
            pendingPkg = null
            pendingCount = 0
            return
        }

        // 5) 连续两次同一个结果才采纳
        if (pendingPkg == actual) {
            pendingCount++
        } else {
            pendingPkg = actual
            pendingCount = 1
        }
        if (pendingCount < 2) return
        pendingPkg = null
        pendingCount = 0

        HostControlBridge.saveTargetState(
            ctx,
            actual,
            ForegroundProbe.labelOf(ctx, actual),
            // 用该应用最近一次已知的编辑态，避免切回来时通知显示成「未开启」
            editEnabled = HostControlBridge.rememberedEditEnabled(ctx, actual) ?: false,
            markReported = false,
        )
        HostControlNotifier.refresh(ctx)
        GvLog.i(TAG, "foreground changed -> $actual (was $curPkg)")
    }
}
