package com.godviewer.app.host.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.godviewer.app.R
import com.godviewer.app.databinding.ActivitySettingsInfoBinding
import com.godviewer.app.host.control.ForegroundProbe
import com.godviewer.app.host.control.PendingCommandStore
import com.godviewer.app.host.diag.HostDiag
import com.godviewer.app.host.mirror.RuleMirrorStore
import com.godviewer.app.host.prefs.HostPrefs
import com.godviewer.app.shared.control.HostControlBridge

/**
 * 设置二级页「更多」：诊断日志开关 / 前台应用识别（使用情况访问授权）/
 * 用户协议 / 诊断日志复制与清空。
 */
class SettingsInfoActivity : HostActivity() {
    private val binding by lazy { ActivitySettingsInfoBinding.inflate(layoutInflater) }

    /** 程序化设置 isChecked 时抑制监听，避免把自己写回去 */
    private var suppressSwitch = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(binding.root)
        binding.toolbar.setNavigationOnClickListener { finish() }

        binding.diagLogSwitch.setOnCheckedChangeListener { _, checked ->
            if (suppressSwitch) return@setOnCheckedChangeListener
            HostPrefs.setDiagLogEnabled(this, checked)
            com.godviewer.app.shared.GvLog.diagEnabled = checked
            pushDiagState(checked)
            if (checked) {
                Toast.makeText(this, R.string.settings_diag_log_on_toast, Toast.LENGTH_SHORT).show()
            }
        }

        binding.usageAccessRow.setOnClickListener {
            if (ForegroundProbe.canProbe(this)) {
                Toast.makeText(this, R.string.settings_usage_access_granted, Toast.LENGTH_SHORT).show()
            } else {
                val intent = Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)
                runCatching { startActivity(intent) }
                    .onFailure {
                        Toast.makeText(this, R.string.settings_usage_access_failed, Toast.LENGTH_SHORT).show()
                    }
            }
        }

        binding.reapplyRulesRow.setOnClickListener { reapplyRulesToTargets() }

        binding.userAgreementRow.setOnClickListener {
            startActivity(
                Intent(this, SimpleTextActivity::class.java)
                    .putExtra(SimpleTextActivity.EXTRA_TITLE_RES, R.string.settings_user_agreement_title)
                    .putExtra(SimpleTextActivity.EXTRA_BODY_RES, R.string.user_agreement_body),
            )
        }
        binding.copyDiagRow.setOnClickListener {
            val ok = HostDiag.copyToClipboard(this)
            Toast.makeText(
                this,
                if (ok) R.string.settings_copy_diag_done else R.string.settings_copy_diag_failed,
                Toast.LENGTH_SHORT,
            ).show()
        }
        binding.clearDiagRow.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle(R.string.settings_clear_diag_confirm_title)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.settings_clear_diag_confirm) { _, _ ->
                    val ok = HostDiag.clearLogs(this)
                    Toast.makeText(
                        this,
                        if (ok) R.string.settings_clear_diag_done else R.string.settings_clear_diag_failed,
                        Toast.LENGTH_SHORT,
                    ).show()
                }
                .show()
        }
    }

    override fun onResume() {
        super.onResume()
        suppressSwitch = true
        binding.diagLogSwitch.isChecked = HostPrefs.isDiagLogEnabled(this)
        suppressSwitch = false
        refreshUsageAccessRow()
    }

    private fun refreshUsageAccessRow() {
        binding.usageAccessStatus.setText(
            if (ForegroundProbe.canProbe(this)) {
                R.string.settings_usage_access_granted
            } else {
                R.string.settings_usage_access_subtitle
            },
        )
    }

    /**
     * 把本机镜像里的规则重新写回各目标应用。
     *
     * 规则的真实数据存放在各目标应用自己的私有目录，本机只是只读镜像；
     * 从备份恢复本应用后镜像回来了、目标应用里却没有规则，表现为「规则列表有、
     * 屏蔽不生效」。这里按镜像逐应用下发（upsert，不删目标端已有规则）。
     */
    private fun reapplyRulesToTargets() {
        val pkgs = runCatching { RuleMirrorStore.listPackages(this) }.getOrDefault(emptyList())
        var apps = 0
        var rules = 0
        for (p in pkgs) {
            val viewRules = runCatching { RuleMirrorStore.loadRules(this, p.packageName) }
                .getOrDefault(emptyList())
            val dialogRules = runCatching { RuleMirrorStore.loadDialogRules(this, p.packageName) }
                .getOrDefault(emptyList())
            if (viewRules.isEmpty() && dialogRules.isEmpty()) continue
            val ok = runCatching {
                PendingCommandStore.submitImport(
                    this,
                    p.packageName,
                    viewRules,
                    dialogRules,
                    overwrite = false,
                )
            }.getOrDefault(false)
            if (ok) {
                apps++
                rules += viewRules.size + dialogRules.size
            }
        }
        val msg = if (apps == 0) {
            getString(R.string.settings_reapply_rules_empty)
        } else {
            getString(R.string.settings_reapply_rules_done, rules, apps)
        }
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
    }

    /** 把诊断日志开关下发给当前目标 + 最近上报过的目标（目标进程读不到宿主 prefs） */
    private fun pushDiagState(enabled: Boolean) {
        val app = applicationContext
        val targets = LinkedHashSet<String>()
        HostControlBridge.currentTarget(app)?.packageName?.let { targets.add(it) }
        runCatching { targets.addAll(HostControlBridge.recentTargets(app, maxAgeMs = 30 * 60 * 1000L)) }
        for (pkg in targets) {
            runCatching { HostControlBridge.dispatchDiagState(app, pkg, enabled) }
        }
    }
}
