package top.jwyihao.ledgercapture.ui

import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch
import top.jwyihao.ledgercapture.LedgerCaptureApp
import top.jwyihao.ledgercapture.R
import top.jwyihao.ledgercapture.config.SecureConfigStore
import top.jwyihao.ledgercapture.data.PendingRawEventEntity
import top.jwyihao.ledgercapture.databinding.ActivityMainBinding
import top.jwyihao.ledgercapture.notification.PaymentCaptureAccess
import top.jwyihao.ledgercapture.notification.PaymentNotificationListenerService
import top.jwyihao.ledgercapture.upload.UploadEventsWorker
import java.text.DateFormat
import java.util.Date

class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding
    private lateinit var app: LedgerCaptureApp
    private val dateTimeFormat = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
    private val uploadStatusListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> showUploadStatus() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        app = application as LedgerCaptureApp
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.updatePadding(left = bars.left, top = bars.top, right = bars.right, bottom = bars.bottom)
            insets
        }

        binding.bottomNav.setOnItemSelectedListener { item ->
            binding.panelStatus.visibility = if (item.itemId == R.id.nav_status) View.VISIBLE else View.GONE
            binding.panelEvents.visibility = if (item.itemId == R.id.nav_events) View.VISIBLE else View.GONE
            binding.panelSettings.visibility = if (item.itemId == R.id.nav_settings) View.VISIBLE else View.GONE
            true
        }
        val events = RecentEventsAdapter(::showEventDetail)
        binding.rvEvents.layoutManager = LinearLayoutManager(this)
        binding.rvEvents.adapter = events
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { app.captureAccess.status.collect(::showListenerStatus) }
                launch {
                    app.repository.observePendingCount().collect { count ->
                        binding.tvPendingCount.text = "待上报 $count 条"
                    }
                }
                launch {
                    app.repository.observeRecent().collect { recent ->
                        binding.tvEventsHeader.text = "最近的支付通知记录（${recent.size} 条）"
                        events.submitList(recent)
                    }
                }
            }
        }
        setupStatusButtons()
        setupPairing()
        loadSettingsIntoViews()
    }

    override fun onStart() {
        super.onStart()
        app.configStore.addStatusListener(uploadStatusListener)
        showUploadStatus()
    }

    override fun onResume() {
        super.onResume()
        val state = app.captureAccess.refresh()
        showListenerStatus(state)
        if (!state.granted) app.uploader.cancelRequests()
        app.captureAccess.requestReconnect()
        if (state.enabled && state.granted && app.configStore.loadConfig().isConfigured()) {
            UploadEventsWorker.enqueueImmediate(this)
        }
        val restricted = app.captureAccess.isBackgroundRestricted()
        val optimized = !app.captureAccess.ignoresBatteryOptimization()
        binding.tvPowerStatus.text = "本应用后台：${if (restricted) "受限制" else "系统未报告限制"} · 电池优化：${if (optimized) "开启" else "已豁免"}"
    }

    override fun onStop() {
        app.configStore.removeStatusListener(uploadStatusListener)
        super.onStop()
    }

    private fun setupStatusButtons() {
        binding.switchPaymentCapture.isChecked = app.captureAccess.refresh().enabled
        binding.switchPaymentCapture.setOnCheckedChangeListener { _, enabled ->
            app.captureAccess.setEnabled(enabled)
            if (!enabled) {
                app.uploader.cancelRequests()
            } else if (!app.captureAccess.refresh().granted) {
                openNotificationSettings()
            } else {
                UploadEventsWorker.enqueueImmediate(this)
            }
        }
        binding.btnOpenNotificationListener.setOnClickListener { openNotificationSettings() }
        binding.btnOpenPowerSettings.setOnClickListener {
            openSettings(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
        }
        binding.btnReconnect.setOnClickListener { app.captureAccess.requestReconnect(force = true) }
        binding.btnFlushNow.setOnClickListener {
            binding.btnFlushNow.isEnabled = false
            lifecycleScope.launch {
                val summary = app.uploader.flushPendingBatches()
                showListenerStatus(app.captureAccess.refresh())
                val message = if (summary.success) {
                    "本次上报 ${summary.uploadedEvents} 条，重复 ${summary.duplicateCount} 条"
                } else {
                    summary.error ?: "上报失败"
                }
                Toast.makeText(this@MainActivity, message, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun openNotificationSettings() {
        if (Build.VERSION.SDK_INT >= 30) {
            val component = ComponentName(this, PaymentNotificationListenerService::class.java)
            val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, component.flattenToString())
            if (openSettings(intent)) return
        }
        if (!openSettings(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))) {
            Toast.makeText(this, "请在系统设置中为 LedgerCapture 管理通知使用权", Toast.LENGTH_LONG).show()
        }
    }

    private fun openSettings(intent: Intent): Boolean = try {
        startActivity(intent)
        true
    } catch (_: ActivityNotFoundException) {
        false
    }

    private fun showListenerStatus(state: PaymentCaptureAccess.Status) {
        val grant = if (state.granted) "已授权" else "未授权"
        val connection = when {
            !state.enabled -> "已暂停"
            !state.granted -> "等待授权"
            state.connected -> "已连接"
            else -> "已断开"
        }
        binding.tvListenerStatus.text = "系统通知使用权：$grant · 监听：$connection"
        binding.btnReconnect.isEnabled = state.enabled && state.granted && !state.connected
        binding.btnFlushNow.isEnabled = state.enabled && state.granted
    }

    private fun showUploadStatus() {
        val config = app.configStore
        val lastSuccess = config.getLastSuccessMs()
        val error = config.getLastError()
        binding.tvLastSuccess.text = if (lastSuccess > 0) {
            "最近上报成功：${dateTimeFormat.format(Date(lastSuccess))} · ${config.getLastSuccessSummary()}"
        } else {
            "最近上报成功：暂无"
        }
        binding.tvLastError.text = if (error.isNotBlank()) {
            "最近异常：${dateTimeFormat.format(Date(config.getLastErrorMs()))} · $error"
        } else {
            "最近异常：无"
        }
    }

    private fun setupPairing() {
        binding.btnImportPairingJson.setOnClickListener { showImportPairingDialog() }
        binding.btnSaveSettings.setOnClickListener {
            app.configStore.saveConfig(
                primaryEndpoint = binding.etPrimaryEndpoint.text?.toString().orEmpty(),
                backupEndpoint = binding.etBackupEndpoint.text?.toString().orEmpty(),
                kid = binding.etKid.text?.toString().orEmpty(),
                serverPublicKey = binding.etServerPub.text?.toString().orEmpty(),
                bearerToken = binding.etBearerToken.text?.toString().orEmpty(),
                hmacSecret = binding.etHmacSecret.text?.toString().orEmpty(),
                retentionDays = binding.etRetentionDays.text?.toString()?.trim()?.toIntOrNull()
                    ?: SecureConfigStore.DEFAULT_RETENTION_DAYS,
            )
            Toast.makeText(this, "已保存配对", Toast.LENGTH_SHORT).show()
            if (app.captureAccess.canTransfer()) UploadEventsWorker.enqueueImmediate(this)
        }
    }

    private fun loadSettingsIntoViews() {
        val config = app.configStore.loadConfig()
        binding.etPrimaryEndpoint.setText(config.primaryEndpoint)
        binding.etBackupEndpoint.setText(config.backupEndpoint)
        binding.etKid.setText(config.kid)
        binding.etServerPub.setText(config.serverPublicKey)
        binding.etBearerToken.setText(config.bearerToken)
        binding.etHmacSecret.setText(config.hmacSecret)
        binding.etRetentionDays.setText(config.retentionDays.toString())
    }

    private fun showImportPairingDialog() {
        val input = EditText(this).apply {
            hint = "粘贴服务端导出的 client_pairing.json"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            minLines = 4
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("导入服务端配对")
            .setView(input)
            .setPositiveButton("导入并保存") { _, _ ->
                val result = app.configStore.importPairingJson(input.text?.toString().orEmpty())
                if (result.isSuccess) {
                    loadSettingsIntoViews()
                    Toast.makeText(this, "配对导入成功", Toast.LENGTH_SHORT).show()
                    if (app.captureAccess.canTransfer()) UploadEventsWorker.enqueueImmediate(this)
                } else {
                    Toast.makeText(this, "配对格式无效或缺少必需字段", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showEventDetail(event: PendingRawEventEntity) {
        MaterialAlertDialogBuilder(this)
            .setTitle("支付通知结构字段")
            .setMessage(event.rawPayload)
            .setPositiveButton("关闭", null)
            .show()
    }
}
