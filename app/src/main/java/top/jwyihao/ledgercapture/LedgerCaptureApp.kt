package top.jwyihao.ledgercapture

import android.app.Application
import androidx.work.Configuration
import top.jwyihao.ledgercapture.config.SecureConfigStore
import top.jwyihao.ledgercapture.data.CaptureDatabase
import top.jwyihao.ledgercapture.data.RawEventRepository
import top.jwyihao.ledgercapture.notification.PaymentCaptureAccess
import top.jwyihao.ledgercapture.upload.RawEventUploader
import top.jwyihao.ledgercapture.upload.UploadEventsWorker

class LedgerCaptureApp : Application(), Configuration.Provider {
    override val workManagerConfiguration = Configuration.Builder().build()

    lateinit var database: CaptureDatabase
        private set
    lateinit var configStore: SecureConfigStore
        private set
    lateinit var repository: RawEventRepository
        private set
    lateinit var uploader: RawEventUploader
        private set
    lateinit var captureAccess: PaymentCaptureAccess
        private set

    override fun onCreate() {
        super.onCreate()
        captureAccess = PaymentCaptureAccess(this)

        database = CaptureDatabase.getInstance(this)
        configStore = SecureConfigStore(this)
        repository = RawEventRepository(
            dao = database.pendingRawEventDao(),
            onEventEnqueued = {
                runCatching { UploadEventsWorker.enqueueImmediate(this) }
            },
        )
        uploader = RawEventUploader(repository, configStore, captureAccess::canTransfer)
        UploadEventsWorker.ensurePeriodicScheduled(this)
    }

}
