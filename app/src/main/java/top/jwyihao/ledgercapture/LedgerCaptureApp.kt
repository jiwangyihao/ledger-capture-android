package top.jwyihao.ledgercapture

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import androidx.core.content.ContextCompat
import top.jwyihao.ledgercapture.bridge.LocalBridgeService
import top.jwyihao.ledgercapture.capture.AutomaticCaptureController
import top.jwyihao.ledgercapture.capture.OrderPageGrabber
import top.jwyihao.ledgercapture.config.SecureConfigStore
import top.jwyihao.ledgercapture.data.CaptureDatabase
import top.jwyihao.ledgercapture.data.RawEventRepository
import top.jwyihao.ledgercapture.upload.RawEventUploader
import top.jwyihao.ledgercapture.upload.UploadEventsWorker

class LedgerCaptureApp : Application() {

    // ContentProviders are installed before Application.onCreate. Their first Root/Hook
    // call must be able to open the original config and outbox without an init-order race.
    val database: CaptureDatabase by lazy { CaptureDatabase.getInstance(this) }
    val configStore: SecureConfigStore by lazy { SecureConfigStore(this) }
    val repository: RawEventRepository by lazy {
        RawEventRepository(
            dao = database.pendingRawEventDao(),
            onEventEnqueued = { runCatching { UploadEventsWorker.enqueueImmediate(this) } },
        )
    }
    val uploader: RawEventUploader by lazy { RawEventUploader(repository, configStore) }
    val orderPageGrabber: OrderPageGrabber by lazy { OrderPageGrabber(repository, configStore, this) }
    val automaticCapture: AutomaticCaptureController by lazy { AutomaticCaptureController(this, configStore) }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannels()
        automaticCapture.start()

        runCatching { UploadEventsWorker.ensurePeriodicScheduled(this) }
        if (configStore.isLoopbackBridgeEnabled()) {
            runCatching {
                ContextCompat.startForegroundService(this, Intent(this, LocalBridgeService::class.java))
            }
        }
    }

    private fun createNotificationChannels() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_BRIDGE,
            getString(R.string.bridge_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        )
        nm.createNotificationChannel(channel)
    }

    companion object {
        const val CHANNEL_BRIDGE = "ledger_capture_bridge"
    }
}
