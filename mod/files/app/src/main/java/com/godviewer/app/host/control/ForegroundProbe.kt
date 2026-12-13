package com.godviewer.app.host.control

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import com.godviewer.app.shared.GvLog

/**
 * 「谁在前台」的直接查询（UsageStatsManager）。
 *
 * 只认**用户应用**：桌面（launcher）、系统界面、系统应用、以及宿主自己一律跳过 ——
 * 否则用户按一下 Home 通知就会变成「系统桌面」，比不跟随还糟。
 *
 * 不做权限前置判断：部分 ROM 上 `unsafeCheckOpNoThrow` 会抛异常或返回 MODE_DEFAULT，
 * 即使系统里已授权。这里直接查询，查得到就用，查不到返回 null。
 */
object ForegroundProbe {

    private const val TAG = "ForegroundProbe"

    /** 事件回看窗口 */
    private const val WINDOW_MS = 10 * 60 * 1000L

    /** 设置页展示用：能查到结果即视为可用 */
    fun canProbe(context: Context): Boolean = currentPackage(context) != null

    /** 最近一次进入前台的可控应用包名；查不到返回 null（调用方保持原目标不变） */
    fun currentPackage(context: Context): String? {
        val app = context.applicationContext
        val usm = app.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
        val now = System.currentTimeMillis()

        var pkg: String? = null
        var ts = 0L
        var count = 0
        var skipped = 0
        runCatching {
            val events = usm?.queryEvents(now - WINDOW_MS, now) ?: return@runCatching
            val event = UsageEvents.Event()
            while (events.hasNextEvent()) {
                events.getNextEvent(event)
                count++
                // MOVE_TO_FOREGROUND == ACTIVITY_RESUMED（同为 1）
                if (event.eventType != UsageEvents.Event.MOVE_TO_FOREGROUND) continue
                if (event.timeStamp < ts) continue
                val name = event.packageName ?: continue
                if (!isTrackable(app, name)) {
                    skipped++
                    continue
                }
                ts = event.timeStamp
                pkg = name
            }
        }.onFailure { GvLog.w(TAG, "queryEvents failed", it) }

        if (pkg == null) {
            // 兜底：按 lastTimeUsed 取最近的用户应用
            pkg = runCatching {
                usm?.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, now - 3_600_000L, now)
                    ?.asSequence()
                    ?.filter { it.lastTimeUsed > 0 && isTrackable(app, it.packageName) }
                    ?.maxByOrNull { it.lastTimeUsed }
                    ?.packageName
            }.getOrNull()
        }

        GvLog.diag(
            TAG,
            "[GV-EDIT-DIAG] probe events=$count skip=$skipped last=$pkg ts=$ts",
        )
        return pkg
    }

    /** 包名 → 应用名（取不到回退包名） */
    fun labelOf(context: Context, pkg: String): String = runCatching {
        val pm = context.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    }.getOrDefault(pkg)

    // ---------- 过滤 ----------

    private val trackableCache = HashMap<String, Boolean>()

    /** 是否值得当作「前台可控应用」 */
    private fun isTrackable(context: Context, pkg: String): Boolean {
        if (pkg.isBlank() || pkg == context.packageName) return false
        if (pkg == "com.android.systemui" || pkg == "android") return false
        synchronized(trackableCache) { trackableCache[pkg] }?.let { return it }
        val ok = runCatching {
            if (pkg == launcherPackage(context)) return@runCatching false
            val ai = context.packageManager.getApplicationInfo(pkg, 0)
            val isSystem = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0 &&
                (ai.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0
            !isSystem
        }.getOrDefault(true)
        synchronized(trackableCache) { trackableCache[pkg] = ok }
        return ok
    }

    private fun launcherPackage(context: Context): String? = runCatching {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        context.packageManager
            .resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
            ?.activityInfo?.packageName
    }.getOrNull()
}
