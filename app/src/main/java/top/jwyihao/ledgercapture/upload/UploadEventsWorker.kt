package top.jwyihao.ledgercapture.upload

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import top.jwyihao.ledgercapture.LedgerCaptureApp
import java.util.concurrent.TimeUnit

/**
 * WorkManager background worker flushing the Room outbox with exponential backoff.
 */
class UploadEventsWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as? LedgerCaptureApp ?: return Result.failure()
        if (!app.captureAccess.canTransfer()) return Result.success()
        app.captureAccess.requestReconnect()
        val summary = app.uploader.flushPendingBatches()
        return when {
            summary.success -> Result.success()
            runAttemptCount < MAX_RETRIES -> Result.retry()
            else -> Result.failure()
        }
    }

    companion object {
        private const val UNIQUE_IMMEDIATE_WORK = "ledger_capture_immediate_upload"
        private const val UNIQUE_PERIODIC_WORK = "ledger_capture_periodic_upload"
        private const val MAX_RETRIES = 6

        private fun connectedConstraints(): Constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        fun enqueueImmediate(context: Context) {
            val req = OneTimeWorkRequestBuilder<UploadEventsWorker>()
                .setConstraints(connectedConstraints())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniqueWork(UNIQUE_IMMEDIATE_WORK, ExistingWorkPolicy.KEEP, req)
        }

        fun ensurePeriodicScheduled(context: Context) {
            val req = PeriodicWorkRequestBuilder<UploadEventsWorker>(15, TimeUnit.MINUTES)
                .setConstraints(connectedConstraints())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniquePeriodicWork(UNIQUE_PERIODIC_WORK, ExistingPeriodicWorkPolicy.KEEP, req)
        }
    }
}
