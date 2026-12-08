package top.jwyihao.ledgercapture

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import androidx.core.content.ContextCompat
import top.jwyihao.ledgercapture.bridge.LocalBridgeService
import top.jwyihao.ledgercapture.capture.OrderPageGrabber
import top.jwyihao.ledgercapture.config.SecureConfigStore
import top.jwyihao.ledgercapture.data.CaptureDatabase
import top.jwyihao.ledgercapture.data.RawEventRepository
import top.jwyihao.ledgercapture.upload.RawEventUploader
import top.jwyihao.ledgercapture.upload.UploadEventsWorker

class LedgerCaptureApp : Application() {

    lateinit var database: CaptureDatabase
        private set
    lateinit var configStore: SecureConfigStore
        private set
    lateinit var repository: RawEventRepository
        private set
    lateinit var uploader: RawEventUploader
        private set
    lateinit var orderPageGrabber: OrderPageGrabber
        private set

    override fun onCreate() {
        super.onCreate()
        createNotificationChannels()

        database = CaptureDatabase.getInstance(this)
        configStore = SecureConfigStore(this)
        repository = RawEventRepository(
            dao = database.pendingRawEventDao(),
            onEventEnqueued = {
                runCatching { UploadEventsWorker.enqueueImmediate(this) }
            },
        )
        uploader = RawEventUploader(repository = repository, configStore = configStore)
        orderPageGrabber = OrderPageGrabber(repository = repository, configStore = configStore)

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
