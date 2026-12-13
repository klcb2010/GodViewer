package com.godviewer.app.host.control

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Build
import android.os.Process
import com.godviewer.app.shared.GvLog

/**
 * 「谁在前台」的直接查询（UsageStatsManager）。
 *
 * 为什么需要它：目标进程的前台上报走的是广播，系统（尤其 MIUI 这类 ROM）会把
 * 后台宿主进程冻结，导致上报排队、通知栏长时间停留在上一个应用 —— 表现就是
 * 「切了 APP 通知不变，点了也没反应」。这里在用户点通知按钮时直接问系统
 * "最近进入前台的是谁"，把目标纠正过来，不依赖那条规定时延不确定的链路。
 *
 * 需要用户授予「使用情况访问」（PACKAGE_USAGE_STATS）。未授权时全部返回 null，
 * 调用方按旧逻辑工作，不影响既有功能。
 */
object ForegroundProbe {

    private const val TAG = "ForegroundProbe"

    /** 是否已授予「使用情况访问」 */
    fun hasUsageAccess(context: Context): Boolean {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager
            ?: return false
        val mode = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                appOps.unsafeCheckOpNoThrow(
                    AppOpsManager.OPSTR_GET_USAGE_STATS,
                    Process.myUid(),
                    context.packageName,
                )
            } else {
                @Suppress("DEPRECATION")
                appOps.checkOpNoThrow(
                    AppOpsManager.OPSTR_GET_USAGE_STATS,
                    Process.myUid(),
                    context.packageName,
                )
            }
        }.getOrDefault(AppOpsManager.MODE_ERRORED)
        return mode == AppOpsManager.MODE_ALLOWED
    }

    /** 最近一次进入前台的包名；无权限 / 查不到时返回 null */
    fun currentPackage(context: Context): String? {
        if (!hasUsageAccess(context)) return null
        val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
            ?: return null
        val now = System.currentTimeMillis()
        val events = runCatching { usm.queryEvents(now - 120_000L, now) }.getOrNull()
            ?: return null
        val event = UsageEvents.Event()
        var pkg: String? = null
        var ts = 0L
        runCatching {
            while (events.hasNextEvent()) {
                events.getNextEvent(event)
                // MOVE_TO_FOREGROUND == ACTIVITY_RESUMED（同为 1）
                if (event.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND && event.timeStamp >= ts) {
                    ts = event.timeStamp
                    pkg = event.packageName
                }
            }
        }.onFailure { GvLog.w(TAG, "queryEvents failed", it) }
        return pkg?.takeIf { it.isNotBlank() }
    }

    /** 包名 → 应用名（取不到回退包名） */
    fun labelOf(context: Context, pkg: String): String = runCatching {
        val pm = context.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    }.getOrDefault(pkg)
}
