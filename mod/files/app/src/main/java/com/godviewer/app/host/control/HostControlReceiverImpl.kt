package com.godviewer.app.host.control

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.widget.Toast
import com.godviewer.app.BuildConfig
import com.godviewer.app.R
import com.godviewer.app.host.control.HostControlNotifier
import com.godviewer.app.host.diag.HostCrashStore
import com.godviewer.app.host.diag.HostDiagStore
import com.godviewer.app.host.prefs.HostPrefs
import com.godviewer.app.shared.GvLog
import com.godviewer.app.shared.control.HostControlBridge
import com.godviewer.app.shared.diag.CrashReportProtocol
import com.godviewer.app.shared.diag.DiagReportProtocol

/**
 * Host-side control receiver:
 * - target foreground / edit-state reports
 * - notification body / actions（开启仅在未开时下发；已开只刷新通知）
 * - target **full debug ring** + crash dump（best-effort，供设置页复制）
 */
open class HostControlReceiverImpl : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        if (context == null || intent == null) return
        val app = context.applicationContext
        val action = intent.action ?: return

        when (action) {
            DiagReportProtocol.ACTION_TARGET_DIAG -> {
                val token = intent.getStringExtra(DiagReportProtocol.EXTRA_TOKEN)
                if (token != DiagReportProtocol.DIAG_TOKEN) {
                    GvLog.w(TAG, "reject target diag: bad token")
                    return
                }
                val pkg = intent.getStringExtra(DiagReportProtocol.EXTRA_PACKAGE).orEmpty()
                if (pkg.isBlank()) return
                val body = intent.getStringExtra(DiagReportProtocol.EXTRA_BODY).orEmpty()
                if (body.isBlank()) return
                val meta = HostDiagStore.DiagMeta(
                    packageName = pkg,
                    processName = intent.getStringExtra(DiagReportProtocol.EXTRA_PROCESS)
                        .orEmpty().ifBlank { pkg },
                    stage = intent.getStringExtra(DiagReportProtocol.EXTRA_STAGE)
                        .orEmpty().ifBlank { "diag" },
                    timeMs = intent.getLongExtra(
                        DiagReportProtocol.EXTRA_TIME,
                        System.currentTimeMillis(),
                    ),
                    moduleVc = intent.getIntExtra(DiagReportProtocol.EXTRA_MODULE_VC, 0),
                    moduleVn = intent.getStringExtra(DiagReportProtocol.EXTRA_MODULE_VN).orEmpty(),
                    lineCount = intent.getIntExtra(DiagReportProtocol.EXTRA_LINE_COUNT, 0),
                    body = body,
                )
                val ok = HostDiagStore.save(app, meta)
                GvLog.d(
                    TAG,
                    "target diag received pkg=$pkg ok=$ok stage=${meta.stage} lines=${meta.lineCount}",
                )
            }

            CrashReportProtocol.ACTION_TARGET_CRASH -> {
                val token = intent.getStringExtra(CrashReportProtocol.EXTRA_TOKEN)
                if (token != CrashReportProtocol.CRASH_TOKEN) {
                    GvLog.w(TAG, "reject crash report: bad token")
                    return
                }
                val pkg = intent.getStringExtra(CrashReportProtocol.EXTRA_PACKAGE).orEmpty()
                if (pkg.isBlank()) return
                val meta = HostCrashStore.CrashMeta(
                    packageName = pkg,
                    processName = intent.getStringExtra(CrashReportProtocol.EXTRA_PROCESS)
                        .orEmpty().ifBlank { pkg },
                    threadName = intent.getStringExtra(CrashReportProtocol.EXTRA_THREAD)
                        .orEmpty().ifBlank { "?" },
                    summary = intent.getStringExtra(CrashReportProtocol.EXTRA_SUMMARY).orEmpty(),
                    timeMs = intent.getLongExtra(
                        CrashReportProtocol.EXTRA_TIME,
                        System.currentTimeMillis(),
                    ),
                    moduleVc = intent.getIntExtra(CrashReportProtocol.EXTRA_MODULE_VC, 0),
                    moduleVn = intent.getStringExtra(CrashReportProtocol.EXTRA_MODULE_VN).orEmpty(),
                    stack = intent.getStringExtra(CrashReportProtocol.EXTRA_STACK).orEmpty(),
                    ring = intent.getStringExtra(CrashReportProtocol.EXTRA_RING).orEmpty(),
                )
                val ok = HostCrashStore.save(app, meta)
                GvLog.i(
                    TAG,
                    "target crash received pkg=$pkg ok=$ok summary=${meta.summary.take(160)}",
                )
            }

            HostControlBridge.ACTION_TARGET_FOREGROUND -> {
                val token = intent.getStringExtra(HostControlBridge.EXTRA_TOKEN)
                if (token != HostControlBridge.CONTROL_TOKEN) {
                    GvLog.w(TAG, "reject foreground: bad token")
                    return
                }
                val pkg = intent.getStringExtra(HostControlBridge.EXTRA_PACKAGE).orEmpty()
                if (pkg.isBlank()) return
                val label = intent.getStringExtra(HostControlBridge.EXTRA_LABEL).orEmpty()
                val editEnabled = intent.getBooleanExtra(HostControlBridge.EXTRA_EDIT_ENABLED, false)
                runCatching {
                    val prev = HostControlBridge.currentTarget(app)
                    GvLog.diag(
                TAG,
                "[GV-EDIT-DIAG] host.recv.foreground pkg=" + pkg +
                        " edit=" + editEnabled + " prevPkg=" + prev?.packageName +
                        " changed=" + (prev?.packageName != pkg) +
                        " debug=" + intent.getStringExtra(HostControlBridge.EXTRA_DEBUG))
                }
                HostControlBridge.saveTargetState(app, pkg, label, editEnabled)
                // 目标不再发布自己的编辑模式通知，这里只需按开关刷新本体控制通知
                HostControlNotifier.refresh(app)
                // 目标刚上报前台 = 其动态接收器已存活：重发此前被死进程丢弃的
                // 编辑/导入命令（upsert 幂等），确认后自动出队 —— 离线导入打开即生效
                PendingCommandStore.flush(app, pkg)
                // 目标进程冷启动时总开关默认「开启」，这里补发宿主当前状态
                // （目标进程读不到宿主 prefs，只能靠这条广播补齐）
                HostControlBridge.dispatchModuleState(app, pkg, HostPrefs.isModuleEnabled(app))
                // 诊断日志开关同样由宿主掌管，目标进程冷启动后补发一次
                HostControlBridge.dispatchDiagState(app, pkg, HostPrefs.isDiagLogEnabled(app))
                GvLog.d(TAG, "foreground pkg=$pkg edit=$editEnabled")
            }

            HostControlNotifier.ACTION_ENABLE -> {
                var target = HostControlBridge.currentTarget(app)
                // 先按「使用情况访问」核对真实前台：ROM 的前台上报会被后台冻结拖延，
                // 通知栏可能还停在上一个应用。点一下就把目标纠正到真正的前台应用，
                // 同时刷新通知，避免「点了没反应、要等通知自己变过来」。
                // 目标端 8 秒内刚上报过：以它为准，探针（只看 UsageStats 事件，
                // 分不清后台被拉起的瞬时 Activity）不覆盖真实上报。
                val freshReport = target != null &&
                    System.currentTimeMillis() - target.updatedAt < 8_000L
                val scope = com.godviewer.app.host.service.LspService.scope()
                val probed = if (freshReport) null else ForegroundProbe.currentPackage(app)
                // 只认 LSPosed 作用域里的应用（作用域未知时才放行），避免把 Firefox
                // 这类不在作用域里的应用当成目标
                val actual = probed?.takeIf { scope.isEmpty() || it in scope }
                if (actual != null && actual != target?.packageName) {
                    if (actual == BuildConfig.PACKAGE_NAME) {
                        // 用户在本体界面点的通知按钮：不切换目标
                        HostControlNotifier.refresh(app)
                        return
                    }
                    runCatching {
                        HostControlBridge.saveTargetState(
                            app,
                            actual,
                            ForegroundProbe.labelOf(app, actual),
                            editEnabled = HostControlBridge.rememberedEditEnabled(app, actual) ?: false,
                            markReported = false,
                        )
                        HostControlNotifier.refresh(app)
                    }
                    target = HostControlBridge.currentTarget(app)
                    GvLog.i(TAG, "foreground probe corrected target -> $actual")
                    ForegroundTracker.start(app)
                }
                if (target == null) {
                    Toast.makeText(app, R.string.host_control_no_target, Toast.LENGTH_SHORT).show()
                    HostControlNotifier.refresh(app)
                    return
                }
                if (!HostPrefs.isModuleEnabled(app)) {
                    Toast.makeText(app, R.string.module_disabled_toast, Toast.LENGTH_SHORT).show()
                    HostControlNotifier.refresh(app)
                    return
                }
                // 翻转语义：宿主缓存的 editEnabled 可能过期（目标进程被杀后未回报），
                // 按缓存取反下发；目标端 setEnabled 幂等，完成后会回报真实状态
                val desired = !target.editEnabled
                val lastReportAt = target.updatedAt
                GvLog.diag(
                TAG,
                "[GV-EDIT-DIAG] host.send pkg=" + target.packageName +
                    " action=ENABLE_EDIT desired=" + desired +
                    " cached=" + target.editEnabled + " at=" + System.currentTimeMillis())
                val ok = HostControlBridge.dispatchEditModeState(app, target.packageName, desired)
                if (ok) {
                    // 乐观更新本地缓存，让通知文案/按钮立刻反映点击结果（目标上报后再校正）
                    HostControlBridge.saveTargetState(
                        app,
                        target.packageName,
                        target.label,
                        desired,
                        markReported = false,
                    )
                    // 兜底：1.5s 内目标没有回报真实状态（说明这一下没送到/没生效），
                    // 再按「目标自己的真实状态翻转」重发一次，避免点一次没反应
                    // 立即向「最近上报过的其他目标」也发一次 toggle：
                    // ROM 的前台上报常有延迟，宿主记录的目标可能还是上一个 app，
                    // 多播 + 目标侧前台门控 => 当前 app 立刻响应，不必等通知刷新。
                    val others = HostControlBridge.recentTargets(
                        app,
                        exclude = target.packageName,
                        maxAgeMs = 30 * 60 * 1000L,
                    ).take(2)
                    if (others.isNotEmpty()) {
                        for (o in others) HostControlBridge.dispatchEditModeToggle(app, o)
                        GvLog.diag(TAG, "[GV-EDIT-DIAG] host.send.multicast others=$others")
                    }
                    verifyToggleLater(app, target.packageName, lastReportAt)
                } else {
                    Toast.makeText(app, R.string.host_control_no_target, Toast.LENGTH_SHORT).show()
                }
                GvLog.diag(
                TAG,
                "[GV-EDIT-DIAG] host.send.result pkg=" + target.packageName + " ok=" + ok)
                GvLog.i(TAG, "edit toggle: pkg=${target.packageName} enabled=$desired ok=$ok")
                HostControlNotifier.refresh(app)
            }

            HostControlNotifier.ACTION_UNDO,
            HostControlNotifier.ACTION_MANAGE_RULES,
            -> {
                val targetAction = when (action) {
                    HostControlNotifier.ACTION_UNDO -> HostControlBridge.ACTION_UNDO
                    else -> HostControlBridge.ACTION_MANAGE_RULES
                }
                val ok = HostControlBridge.dispatchToTarget(app, targetAction)
                if (!ok) {
                    Toast.makeText(app, R.string.host_control_no_target, Toast.LENGTH_SHORT).show()
                }
            }

            HostControlNotifier.ACTION_CLOSE_POPUPS -> {
                // 「检测到弹窗」通知携带目标包名（定向关闭，不依赖「最近目标」）；
                // 常驻通知的「关闭弹窗」按钮已移除，包名为空仅旧版残留 PendingIntent 才会走到，
                // 回退到最近目标
                val pkg = intent.getStringExtra(HostControlBridge.EXTRA_PACKAGE).orEmpty()
                val ok = if (pkg.isNotBlank()) {
                    HostControlBridge.dispatchToPackage(
                        app,
                        pkg,
                        HostControlBridge.ACTION_CLOSE_POPUPS,
                    )
                } else {
                    HostControlBridge.dispatchToTarget(app, HostControlBridge.ACTION_CLOSE_POPUPS)
                }
                // 动作通知用完即收 + Toast 回执（无目标时仍提示失败原因）
                GvLog.i(TAG, "close popups click pkg=$pkg dispatch=$ok")
                PopupDetectNotifier.cancel(app)
                if (ok) {
                    Toast.makeText(app, R.string.close_popups_toast, Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(app, R.string.host_control_no_target, Toast.LENGTH_SHORT).show()
                }
            }

            HostControlNotifier.ACTION_POPUP_NOTIFY_DISMISS -> {
                val pkg = intent.getStringExtra(HostControlBridge.EXTRA_PACKAGE).orEmpty()
                GvLog.d(TAG, "popup detect canceled by user pkg=$pkg")
                PopupDetectNotifier.cancel(app)
                Toast.makeText(app, R.string.cancel_popups_toast, Toast.LENGTH_SHORT).show()
            }

            HostControlBridge.ACTION_POPUP_DETECTED -> {
                val token = intent.getStringExtra(HostControlBridge.EXTRA_TOKEN)
                if (token != HostControlBridge.CONTROL_TOKEN) {
                    GvLog.w(TAG, "reject popup detect: bad token")
                    return
                }
                val pkg = intent.getStringExtra(HostControlBridge.EXTRA_PACKAGE).orEmpty()
                if (pkg.isBlank()) return
                val label = intent.getStringExtra(HostControlBridge.EXTRA_LABEL).orEmpty()
                    .ifBlank { "?" }
                // 目标端不再查开关（Provider 被包可见性挡住），这里是唯一闸门；
                // 检测通知按每应用设置判定（单应用规则页维护，未设置沿用全局）
                if (!HostPrefs.isPopupDetectEnabledFor(app, pkg)) {
                    GvLog.d(TAG, "popup detect off, drop detect pkg=$pkg")
                    return
                }
                PopupDetectNotifier.show(app, pkg, label)
            }

            HostControlBridge.ACTION_POPUP_INTERCEPTED -> {
                val token = intent.getStringExtra(HostControlBridge.EXTRA_TOKEN)
                if (token != HostControlBridge.CONTROL_TOKEN) {
                    GvLog.w(TAG, "reject popup intercepted: bad token")
                    return
                }
                val pkg = intent.getStringExtra(HostControlBridge.EXTRA_PACKAGE).orEmpty()
                if (pkg.isBlank()) return
                PopupLogStore.add(
                    app,
                    PopupLogStore.Entry(
                        packageName = pkg,
                        label = intent.getStringExtra(HostControlBridge.EXTRA_LABEL).orEmpty()
                            .ifBlank { "?" },
                        kind = intent.getStringExtra(HostControlBridge.EXTRA_KIND)
                            ?: HostControlBridge.KIND_MANUAL,
                        time = System.currentTimeMillis(),
                    ),
                )
                // 首页统计卡「已拦截次数」累计（弹窗部分）；记录只留最近 20 条，计数不封顶
                HostPrefs.addPopupInterceptCount(app)
            }

            HostControlBridge.ACTION_CONTROL_INTERCEPTED -> {
                val token = intent.getStringExtra(HostControlBridge.EXTRA_TOKEN)
                if (token != HostControlBridge.CONTROL_TOKEN) {
                    GvLog.w(TAG, "reject control intercepted: bad token")
                    return
                }
                val pkg = intent.getStringExtra(HostControlBridge.EXTRA_PACKAGE).orEmpty()
                if (pkg.isBlank()) return
                // 首页统计卡「已拦截次数」累计（控件部分：编辑模式点击被消费）
                HostPrefs.addControlInterceptCount(app)
                GvLog.d(TAG, "control intercepted pkg=$pkg")
            }

            HostControlBridge.ACTION_POPUP_INTERCEPT_REQUEST -> {
                val token = intent.getStringExtra(HostControlBridge.EXTRA_TOKEN)
                if (token != HostControlBridge.CONTROL_TOKEN) {
                    GvLog.w(TAG, "reject popup intercept request: bad token")
                    return
                }
                val pkg = intent.getStringExtra(HostControlBridge.EXTRA_PACKAGE).orEmpty()
                if (pkg.isBlank()) return
                // 记下拉取过的包：开关切换时向它们主动推送最新开关状态
                HostPrefs.addPopupInterceptWatcher(app, pkg)
                val enabled = HostPrefs.isPopupInterceptEnabled(app)
                HostControlBridge.dispatchPopupInterceptState(
                    app, pkg, enabled, HostPrefs.getPopupWindowSecondsFor(app, pkg),
                )
                GvLog.d(TAG, "popup intercept requested pkg=$pkg -> $enabled")
            }

            else -> Unit
        }
    }

    companion object {
        /** 区分宿主/目标/通知三个进程侧的 Control 日志（原同名 tag 在 logcat 撞车） */
        private const val TAG = "Control.Host"
    }

    /**
     * 点击后的回执校验：若 [lastReportAt] 之后目标始终没有上报过状态，说明这次下发
     * 没有被目标接收（进程被杀 / 广播丢失 / 状态机拒绝），补发一次「翻转」请求。
     */
    private fun verifyToggleLater(app: Context, pkg: String, lastReportAt: Long) {
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        // 最多补发 3 次：目标进程被冻结时第一次广播常常送不到，唤醒后才有机会收到
        val delays = longArrayOf(1200L, 2600L, 4200L)
        for (delay in delays) {
            handler.postDelayed({
                runCatching {
                    val cur = HostControlBridge.currentTarget(app)
                    if (cur == null || cur.packageName != pkg) return@postDelayed
                    if (cur.updatedAt <= lastReportAt) {
                        GvLog.w(TAG, "toggle verify(${delay}ms): no report from $pkg, resend toggle")
                        HostControlBridge.dispatchEditModeToggle(app, pkg)
                    } else {
                        GvLog.d(TAG, "toggle verify(${delay}ms): target reported, ok")
                    }
                    if (delay == delays.last() && cur.updatedAt <= lastReportAt) {
                        // 三次都没回报：宿主记录的目标可能已经过期（比如实际前台换了 app
                        // 而这次上报被 ROM 丢掉）。向最近 10 分钟内上报过的其他目标补发，
                        // 让"当前真正的那个 app"也能收到切换指令。
                        val others = HostControlBridge.recentTargets(
                            app,
                            exclude = pkg,
                            maxAgeMs = 10 * 60 * 1000L,
                        ).take(2)
                        if (others.isNotEmpty()) {
                            GvLog.w(TAG, "toggle verify: $pkg 无响应，补发到 $others")
                            for (o in others) HostControlBridge.dispatchEditModeToggle(app, o)
                            Toast.makeText(
                                app,
                                "目标未响应，已尝试最近的其他应用：${others.joinToString()}",
                                Toast.LENGTH_SHORT,
                            ).show()
                        } else {
                            Toast.makeText(
                                app,
                                "目标未响应：请把目标应用切到前台再试一次",
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                    }
                }
            }, delay)
        }
    }

}
