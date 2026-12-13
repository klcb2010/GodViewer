package com.godviewer.app.host.control

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.godviewer.app.BuildConfig
import com.godviewer.app.host.prefs.HostPrefs
import com.godviewer.app.shared.GvLog
import com.godviewer.app.shared.control.HostControlBridge

/**
 * 主动跟踪前台应用：本体通知显示期间定时问一次系统"谁在前台"，变了就把通知目标切过去。
 *
 * 与目标端上报的关系（重要）：
 * - **上报优先**。目标进程在 Activity onResume 时会上报，只要 15 秒内收到过上报，
 *   就完全不听探针的 —— 探针只看得到 UsageStats 事件，分不清"后台被拉起的瞬时前台"，
 *   跟着它走会出现"淘宝在前台却显示别家/桌面"并让通知反复刷新。
 * - 探针只在"目标端一声不吭"时兜底，并且要**连续两次观测到同一个新包名**才采纳，
 *   过滤掉后台应用瞬间抢前台的情况。
 */
object ForegroundTracker {

    private const val TAG = "ForegroundTracker"
    private const val INTERVAL_MS = 1500L

    /** 目标端上报的"新鲜期"：这段时间内探针不参与 */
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

        val current = HostControlBridge.currentTarget(ctx)
        if (current?.packageName == actual) {
            pendingPkg = null
            pendingCount = 0
            return
        }
        // 目标端刚上报过：以后上报为准，探针不抢（否则会把刚上报的真实前台顶掉）
        if (current != null && System.currentTimeMillis() - current.updatedAt < REPORT_TRUST_MS) {
            pendingPkg = null
            pendingCount = 0
            return
        }
        // 连续两次同一个结果才采纳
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
        GvLog.i(TAG, "foreground changed -> $actual (was ${current?.packageName})")
    }
}
