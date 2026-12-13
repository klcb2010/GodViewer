package com.godviewer.app.host.control

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.godviewer.app.BuildConfig
import com.godviewer.app.host.prefs.HostPrefs
import com.godviewer.app.shared.GvLog
import com.godviewer.app.shared.control.HostControlBridge

/**
 * 主动跟踪前台应用：本体通知显示期间每 [INTERVAL_MS] 问一次系统"谁在前台"，
 * 变了就把通知目标切过去。
 *
 * 这样即使目标进程的上报被 ROM 冻结、迟迟送不到宿主，通知栏里的应用名也能
 * 在几秒内跟上，不用等用户去点它。
 */
object ForegroundTracker {

    private const val TAG = "ForegroundTracker"
    private const val INTERVAL_MS = 2500L

    /** 连续多少次查不到就自动停（没授权时别白耗电） */
    private const val MAX_MISS = 12

    private val handler = Handler(Looper.getMainLooper())
    private var app: Context? = null
    private var running = false
    private var miss = 0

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
        handler.postDelayed(tick, INTERVAL_MS)
        GvLog.d(TAG, "tracker started")
    }

    fun stop() {
        if (!running) return
        running = false
        handler.removeCallbacks(tick)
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
        if (current?.packageName == actual) return
        // 前台换了：切目标并立即刷新通知（编辑态未知，先按未开启展示，
        // 目标进程稍后上报 resume 会把它校正过来）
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
