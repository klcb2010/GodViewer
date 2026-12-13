package com.godviewer.app.host.control

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import com.godviewer.app.shared.GvLog

/**
 * 「谁在前台」的直接查询（UsageStatsManager）。
 *
 * 为什么需要它：目标进程的前台上报走广播，系统（尤其 MIUI 这类 ROM）会把宿主进程
 * 冻结、把广播排到队里，导致通知栏长时间停留在上一个应用。这里直接问系统
 * "最近进入前台的是谁"，不依赖那条时延不确定的链路。
 *
 * 注意：**不做权限前置判断**。部分 ROM 上 `unsafeCheckOpNoThrow` 会抛
 * SecurityException 或返回 MODE_DEFAULT，即使系统里已经授权；因此这里直接查询，
 * 查得到就用，查不到返回 null（调用方回退到旧逻辑）。
 */
object ForegroundProbe {

    private const val TAG = "ForegroundProbe"

    /** 事件回看窗口 */
    private const val WINDOW_MS = 10 * 60 * 1000L

    /** 设置页展示用：能查到结果即视为可用 */
    fun canProbe(context: Context): Boolean = currentPackage(context) != null

    /** 最近一次进入前台的包名；查不到或就是自己时返回 null */
    fun currentPackage(context: Context): String? {
        val app = context.applicationContext
        val self = app.packageName
        val usm = app.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
        val now = System.currentTimeMillis()

        var pkg: String? = null
        var ts = 0L
        var count = 0
        runCatching {
            val events = usm?.queryEvents(now - WINDOW_MS, now) ?: return@runCatching
            val event = UsageEvents.Event()
            while (events.hasNextEvent()) {
                events.getNextEvent(event)
                count++
                // MOVE_TO_FOREGROUND == ACTIVITY_RESUMED（同为 1）
                if (event.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND && event.timeStamp >= ts) {
                    ts = event.timeStamp
                    pkg = event.packageName
                }
            }
        }.onFailure { GvLog.w(TAG, "queryEvents failed", it) }

        if (pkg == null || pkg == self) {
            // 兜底：按 lastTimeUsed 取最新的第三方应用（排除自己和桌面）
            val fallback = runCatching {
                val launcher = launcherPackage(app)
                usm?.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, now - 3_600_000L, now)
                    ?.asSequence()
                    ?.filter {
                        it.lastTimeUsed > 0 && it.packageName != self && it.packageName != launcher
                    }
                    ?.maxByOrNull { it.lastTimeUsed }
                    ?.packageName
            }.getOrNull()
            if (pkg == null) pkg = fallback
        }

        val result = pkg?.takeIf { it.isNotBlank() && it != self }
        GvLog.diag(
            TAG,
            "[GV-EDIT-DIAG] probe events=$count last=$result ts=$ts op=${opMode(app)}",
        )
        return result
    }

    /** 包名 → 应用名（取不到回退包名） */
    fun labelOf(context: Context, pkg: String): String = runCatching {
        val pm = context.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    }.getOrDefault(pkg)

    /** 仅用于日志：AppOps 里记录的权限状态 */
    private fun opMode(context: Context): Int = runCatching {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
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
    }.getOrDefault(-1)

    private fun launcherPackage(context: Context): String? = runCatching {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        context.packageManager
            .resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
            ?.activityInfo?.packageName
    }.getOrNull()
}
