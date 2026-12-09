package top.jwyihao.ledgercapture.data

import com.google.gson.JsonObject
import top.jwyihao.ledgercapture.crypto.RawEventWireItem
import top.jwyihao.ledgercapture.crypto.WireContract
import top.jwyihao.ledgercapture.crypto.WireEnvelopeCrypto
import top.jwyihao.ledgercapture.notification.PaymentNotice

class RawEventRepository(
    private val dao: PendingRawEventDao,
    private val onEventEnqueued: (() -> Unit)? = null,
) {
    internal suspend fun enqueuePayment(
        notice: PaymentNotice,
        notificationKey: String,
        notificationInstanceMs: Long,
        deviceId: String,
    ): String {
        val source = WireContract.SOURCE_PAYMENT_NOTIFICATION
        val noticeIdentity = JsonObject().apply {
            addProperty("direction", notice.direction.wireValue)
            if (notice.transactionId != null) {
                addProperty("transaction_id", notice.transactionId)
            } else {
                addProperty("device_id", deviceId)
                addProperty("notification_key", notificationKey)
                addProperty("amount_minor", notice.amountMinor)
            }
        }.toString()
        val hash = WireEnvelopeCrypto.computeCanonicalEventHash(
            source = source,
            appPkg = notice.packageName,
            capturedAtMs = if (notice.transactionId == null) notificationInstanceMs else 0L,
            rawPayload = noticeIdentity,
        )
        val rowId = dao.insertIgnore(
            PendingRawEventEntity(
                eventHash = hash,
                source = source,
                appPkg = notice.packageName,
                capturedAtMs = notice.occurredAtMs,
                rawPayload = notice.payload(),
            ),
        )
        if (rowId != -1L) onEventEnqueued?.invoke()
        return hash
    }

    suspend fun fetchPendingBatch(): List<PendingRawEventEntity> = dao.fetchPendingBatch(WireContract.DEFAULT_BATCH_SIZE)

    fun observePendingCount() = dao.observePendingCount()

    fun observeRecent() = dao.observeRecent()

    suspend fun markDelivered(hashes: List<String>, status: String, sentAtMs: Long) {
        if (hashes.isNotEmpty()) dao.markDelivered(hashes, status, sentAtMs)
    }

    suspend fun markFailedAttempt(hashes: List<String>, error: String) {
        if (hashes.isNotEmpty()) dao.markFailedAttempt(hashes, error)
    }

    suspend fun pruneDelivered(retentionDays: Int, nowMs: Long = System.currentTimeMillis()): Int {
        val cutoff = nowMs - retentionDays * 86_400_000L
        return dao.pruneDeliveredBefore(cutoff)
    }

    companion object {
        internal fun toWireItem(event: PendingRawEventEntity): RawEventWireItem = RawEventWireItem(
            eventHash = event.eventHash,
            source = event.source,
            appPkg = event.appPkg,
            capturedAtMs = event.capturedAtMs,
            rawPayload = event.rawPayload,
            meta = JsonObject().apply {
                addProperty("schema_version", 1)
                addProperty("provenance", "authorized_android_notification")
            },
        )
    }
}
