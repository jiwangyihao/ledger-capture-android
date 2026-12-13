package top.jwyihao.ledgercapture.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.EditText
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import net.ankio.auto.xposed.XposedModule
import top.jwyihao.ledgercapture.LedgerCaptureApp
import top.jwyihao.ledgercapture.R
import top.jwyihao.ledgercapture.bridge.LocalBridgeService
import top.jwyihao.ledgercapture.capture.RootCaptureRuntime
import top.jwyihao.ledgercapture.config.IngestEndpointConfig
import top.jwyihao.ledgercapture.config.SecureConfigStore
import top.jwyihao.ledgercapture.data.PendingRawEventEntity
import top.jwyihao.ledgercapture.databinding.ActivityMainBinding
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var app: LedgerCaptureApp
    private lateinit var eventsAdapter: RecentEventsAdapter
    private var statusRefreshJob: Job? = null
    private val dateTimeFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivityMainBinding.inflate(layoutInflater)
        MainWindowInsets.install(binding.root)
        setContentView(binding.root)
        app = application as LedgerCaptureApp

        setupNavigation()
        setupStatusTab()
        setupEventsTab()
        setupSettingsTab()

        loadSettingsIntoViews()
        observeLiveStatus()
    }

    override fun onResume() {
        super.onResume()
        app.automaticCapture.refresh()
    }

    private fun setupNavigation() {
        binding.bottomNav.setOnItemSelectedListener { item ->
            binding.panelStatus.visibility = if (item.itemId == R.id.nav_status) View.VISIBLE else View.GONE
            binding.panelEvents.visibility = if (item.itemId == R.id.nav_events) View.VISIBLE else View.GONE
            binding.panelSettings.visibility = if (item.itemId == R.id.nav_settings) View.VISIBLE else View.GONE
            if (item.itemId == R.id.nav_status || item.itemId == R.id.nav_events) {
                refreshStatusAndEvents()
            }
            true
        }
    }

    private fun setupStatusTab() {
        binding.btnFlushNow.setOnClickListener {
            binding.btnFlushNow.isEnabled = false
            lifecycleScope.launch {
                val summary = app.uploader.flushPendingBatches()
                binding.btnFlushNow.isEnabled = true
                val msg = if (summary.success) {
                    "上报完成: 发送 ${summary.uploadedEvents} 条 (accepted=${summary.acceptedCount}, dup=${summary.duplicateCount})"
                } else {
                    "上报失败: ${safeStatusDetail(summary.error)}"
                }
                Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                refreshStatusAndEvents()
            }
        }

        binding.btnTestConnection.setOnClickListener {
            binding.btnTestConnection.isEnabled = false
            lifecycleScope.launch {
                val probe = app.uploader.sendConnectivityProbe()
                binding.btnTestConnection.isEnabled = true
                MaterialAlertDialogBuilder(this@MainActivity)
                    .setTitle(if (probe.ok) "连通性测试通过" else "连通性测试失败")
                    .setMessage(safeStatusDetail(probe.detail))
                    .setPositiveButton("确定", null)
                    .show()
                refreshStatusAndEvents()
            }
        }

        binding.switchAutomaticCapture.isChecked = app.automaticCapture.isEnabled()
        binding.switchAutomaticCapture.setOnCheckedChangeListener { _, enabled ->
            if (enabled != app.automaticCapture.isEnabled()) {
                app.automaticCapture.setEnabled(enabled)
            }
        }
        binding.btnRefreshRoot.setOnClickListener {
            app.automaticCapture.refresh()
            refreshStatusAndEvents()
        }

        binding.tvCaptureDetail.setOnClickListener { showRootDiagnostics() }
        binding.btnRootDiagnostics.setOnClickListener { showRootDiagnostics() }

        binding.switchLoopbackBridge.isChecked = app.configStore.isLoopbackBridgeEnabled()
        binding.switchLoopbackBridge.setOnCheckedChangeListener { _, isChecked ->
            app.configStore.setLoopbackBridgeEnabled(isChecked)
            val svcIntent = Intent(this, LocalBridgeService::class.java)
            if (isChecked) {
                ContextCompat.startForegroundService(this, svcIntent)
            } else {
                stopService(svcIntent)
            }
        }
    }

    private fun showRootDiagnostics() {
        lifecycleScope.launch {
            val detail = safeStatusDetail(RootCaptureRuntime.diagnostics(this@MainActivity), maxChars = 8192)
            val dialog = MaterialAlertDialogBuilder(this@MainActivity)
                .setTitle("Root 启动诊断（脱敏）")
                .setMessage(detail)
                .setNeutralButton("复制诊断") { _, _ ->
                    getSystemService(ClipboardManager::class.java)
                        .setPrimaryClip(ClipData.newPlainText("Root 启动诊断", detail))
                }
                .setPositiveButton("关闭", null)
            if (app.automaticCapture.isEnabled()) {
                dialog.setNegativeButton("重试 Root 启动") { _, _ -> app.automaticCapture.retryRoot() }
            }
            dialog.show()
        }
    }

    private fun setupEventsTab() {
        eventsAdapter = RecentEventsAdapter { event -> showEventDetailDialog(event) }
        binding.rvEvents.layoutManager = LinearLayoutManager(this)
        binding.rvEvents.adapter = eventsAdapter
        binding.btnRefreshEvents.setOnClickListener { refreshStatusAndEvents() }
    }

    private fun setupSettingsTab() {
        binding.btnImportPairingJson.setOnClickListener { showImportPairingDialog() }

        binding.btnSaveSettings.setOnClickListener {
            val retention = binding.etRetentionDays.text?.toString()?.trim()?.toIntOrNull()
                ?: SecureConfigStore.DEFAULT_RETENTION_DAYS
            app.configStore.saveConfig(
                primaryEndpoint = binding.etPrimaryEndpoint.text?.toString().orEmpty(),
                backupEndpoint = binding.etBackupEndpoint.text?.toString().orEmpty(),
                kid = binding.etKid.text?.toString().orEmpty(),
                serverPublicKey = binding.etServerPub.text?.toString().orEmpty(),
                bearerToken = binding.etBearerToken.text?.toString().orEmpty(),
                hmacSecret = binding.etHmacSecret.text?.toString().orEmpty(),
                retentionDays = retention,
                captureScreenshotOnTile = binding.switchCaptureScreenshot.isChecked,
            )
            Toast.makeText(this, "已加密保存配置", Toast.LENGTH_SHORT).show()
            refreshStatusAndEvents()
        }

        binding.btnOpenNotificationListener.setOnClickListener {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }
    }

    private fun loadSettingsIntoViews() {
        val cfg = app.configStore.loadConfig()
        binding.etPrimaryEndpoint.setText(cfg.primaryEndpoint)
        binding.etBackupEndpoint.setText(cfg.backupEndpoint)
        binding.etKid.setText(cfg.kid)
        binding.etServerPub.setText(cfg.serverPublicKey)
        binding.etBearerToken.setText(cfg.bearerToken)
        binding.etHmacSecret.setText(cfg.hmacSecret)
        binding.etRetentionDays.setText(cfg.retentionDays.toString())
        binding.switchCaptureScreenshot.isChecked = cfg.captureScreenshotOnTile
    }

    private fun observeLiveStatus() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    app.automaticCapture.state.collect { state ->
                        binding.switchAutomaticCapture.isChecked = app.automaticCapture.isEnabled()
                        binding.tvRootStatus.text = getString(
                            when (state.rootGranted) {
                                true -> R.string.root_status_granted
                                false -> R.string.root_status_required
                                null -> R.string.root_status_checking
                            },
                        )
                        binding.tvDaemonStatus.setText(
                            if (state.running) R.string.capture_daemon_running else R.string.capture_daemon_stopped,
                        )
                        binding.tvCaptureDetail.text = getString(
                            R.string.capture_detail,
                            safeStatusDetail(state.detail, maxChars = 8192),
                        )
                    }
                }
                while (isActive) {
                    if (binding.panelStatus.visibility == View.VISIBLE || binding.panelEvents.visibility == View.VISIBLE) {
                        refreshStatusAndEvents()
                        app.automaticCapture.refresh()
                    }
                    delay(3_000L)
                }
            }
        }
    }

    private fun refreshStatusAndEvents() {
        if (statusRefreshJob?.isActive == true) return
        val active = runCatching { XposedModule.active() }.getOrDefault(false)
        val cfg = app.configStore.loadConfig()
        binding.tvLsposedStatus.setText(
            if (active) R.string.lsposed_self_active else R.string.lsposed_self_inactive,
        )
        binding.tvDeviceId.text = "设备 ID: ${cfg.deviceId}"

        val lastSuccessMs = app.configStore.getLastSuccessMs()
        binding.tvLastSuccess.text = if (lastSuccessMs > 0L) {
            "最近上报成功: ${dateTimeFmt.format(Date(lastSuccessMs))} · ${safeStatusDetail(app.configStore.getLastSuccessSummary(), cfg)}"
        } else {
            "最近上报成功: 暂无"
        }
        val lastErr = app.configStore.getLastError()
        binding.tvLastError.text = if (lastErr.isNotBlank()) {
            "最近错误摘要: ${safeStatusDetail(lastErr, cfg)}"
        } else {
            "最近错误摘要: 无"
        }

        statusRefreshJob = lifecycleScope.launch {
            val pending = app.repository.countPending()
            binding.tvPendingCount.text = "待传队列数: $pending"
            if (binding.panelEvents.visibility == View.VISIBLE) {
                val recent = app.repository.listRecent(100)
                binding.tvEventsHeader.text = "本地最近原始事件（只读，显示 ${recent.size} 条）"
                eventsAdapter.submitList(recent)
            }
        }
    }

    private fun safeStatusDetail(
        value: String?,
        config: IngestEndpointConfig = app.configStore.loadConfig(),
        maxChars: Int = 600,
    ): String {
        var detail = value.orEmpty()
        for (privateValue in arrayOf(config.bearerToken, config.hmacSecret, config.primaryEndpoint, config.backupEndpoint)) {
            if (privateValue.isNotBlank()) detail = detail.replace(privateValue, "[已隐藏]")
        }
        return detail.take(maxChars).ifBlank { "暂无详情" }
    }

    private fun showImportPairingDialog() {
        val input = EditText(this).apply {
            hint = """粘贴服务端导出的 client_pairing.json"""
            minLines = 6
            maxLines = 12
            setPadding(48, 32, 48, 16)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("一键导入服务端配对 JSON")
            .setView(input)
            .setPositiveButton("导入并保存") { _, _ ->
                val raw = input.text?.toString().orEmpty()
                val res = app.configStore.importPairingJson(raw)
                res.onSuccess {
                    loadSettingsIntoViews()
                    Toast.makeText(this, "配对导入成功", Toast.LENGTH_LONG).show()
                }.onFailure {
                    Toast.makeText(this, "导入失败：请检查 JSON 格式、密钥及必填字段", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showEventDetailDialog(event: PendingRawEventEntity) {
        val detail = buildString {
            appendLine("Status: ${event.status} (retries=${event.retryCount})")
            appendLine("Source: ${event.source}")
            appendLine("App: ${event.appPkg}")
            appendLine("Captured: ${dateTimeFmt.format(Date(event.capturedAtMs))} (${event.capturedAtMs})")
            appendLine("Hash: ${event.eventHash}")
            if (!event.lastError.isNullOrBlank()) appendLine("LastError: ${safeStatusDetail(event.lastError)}")
            if (!event.attachmentB64.isNullOrEmpty()) {
                appendLine("Attachment: ${event.attachmentMime} (${event.attachmentB64.length} b64u chars)")
            }
            appendLine("\n--- Meta ---")
            appendLine(event.metaJson)
            appendLine("\n--- Raw Payload ---")
            appendLine(event.rawPayload.take(8000))
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("原始事件详情（只读）")
            .setMessage(detail)
            .setPositiveButton("关闭", null)
            .show()
    }
}
