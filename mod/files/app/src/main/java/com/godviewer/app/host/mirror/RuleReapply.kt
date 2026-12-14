package com.godviewer.app.host.mirror

import android.content.Context
import com.godviewer.app.host.control.PendingCommandStore
import com.godviewer.app.shared.GvLog

/**
 * 把本机镜像里的规则重新写回各目标应用。
 *
 * 为什么需要它：规则的真实数据存放在各目标应用自己的私有目录（只有这样在目标端才生效），
 * 本机的只是只读镜像。用备份工具恢复「上帝视角」这个 app 的程序和数据时，
 * 镜像回来了、目标应用里却没有规则 —— 表现就是「规则列表有、屏蔽不生效」。
 *
 * 这里把镜像规则**入队**（[PendingCommandStore.submitImport]，upsert 语义、幂等），
 * 目标应用不在前台时会留在待同步队列，等它下次上报前台自动 flush。
 */
object RuleReapply {

    private const val TAG = "RuleReapply"

    /** 把所有镜像应用的规则入队下发；返回 (应用数, 规则数)。幂等，可重复调用。 */
    fun queueAll(context: Context): Pair<Int, Int> {
        val app = context.applicationContext
        var apps = 0
        var rules = 0
        val packages = runCatching { RuleMirrorStore.listPackages(app) }
            .getOrDefault(emptyList())
        for (p in packages) {
            val viewRules = runCatching { RuleMirrorStore.loadRules(app, p.packageName) }
                .getOrDefault(emptyList())
            val dialogRules = runCatching { RuleMirrorStore.loadDialogRules(app, p.packageName) }
                .getOrDefault(emptyList())
            if (viewRules.isEmpty() && dialogRules.isEmpty()) continue
            // 已有待同步命令时跳过，避免每次启动都把同一批重复入队
            val pending = runCatching { PendingCommandStore.pendingCount(app, p.packageName) }
                .getOrDefault(0)
            if (pending > 0) continue
            // 注意：submitImport 的返回值是「本次是否已投递到目标」，目标不在前台时为 false，
            // 但命令已经入队 —— 不能拿它当成功判据。
            runCatching {
                PendingCommandStore.submitImport(
                    app,
                    p.packageName,
                    viewRules,
                    dialogRules,
                    overwrite = false,
                )
            }.onFailure { GvLog.w(TAG, "queue failed pkg=${p.packageName}", it) }
            apps++
            rules += viewRules.size + dialogRules.size
        }
        GvLog.i(TAG, "queued apps=$apps rules=$rules")
        return apps to rules
    }
}
