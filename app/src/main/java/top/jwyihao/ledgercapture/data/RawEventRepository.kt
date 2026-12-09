package top.jwyihao.ledgercapture.data

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import top.jwyihao.ledgercapture.crypto.RawEventWireItem
import top.jwyihao.ledgercapture.crypto.WireContract
import top.jwyihao.ledgercapture.crypto.WireEnvelopeCrypto

/**
 * Lossless repository backing the local Room queue (`pending_raw_events`).
 * Performs ZERO business classification or rule filtering.
 */
class RawEventRepository(
    private val dao: PendingRawEventDao,
    private val onEventEnqueued: (() -> Unit)? = null,
) {
    suspend fun enqueueRawEvent(
        source: String,
        appPkg: String,
        rawPayload: String,
        capturedAtMs: Long = System.currentTimeMillis(),
        metaJson: String = "{}",
        attachmentBytes: ByteArray? = null,
        attachmentMime: String? = null,
    ): String {
        val normalizedSource = if (source in WireContract.VALID_SOURCES) {
            source
        } else {
            WireContract.SOURCE_AUTO_HOOK
        }
        val safeMeta = normalizeMetaJson(metaJson)
        val attachmentB64 = attachmentBytes?.takeIf { it.isNotEmpty() }?.let {
            WireEnvelopeCrypto.b64uEncode(it)
        }
        val eventHash = WireEnvelopeCrypto.computeCanonicalEventHash(
            source = normalizedSource,
            appPkg = appPkg,
            capturedAtMs = capturedAtMs,
            rawPayload = rawPayload,
            attachmentBytes = attachmentBytes,
        )

        val entity = PendingRawEventEntity(
            eventHash = eventHash,
            source = normalizedSource,
            appPkg = appPkg.take(128),
            capturedAtMs = capturedAtMs,
            rawPayload = rawPayload,
            metaJson = safeMeta,
            attachmentB64 = attachmentB64,
            attachmentMime = if (attachmentB64 != null) attachmentMime else null,
            status = EventStatus.PENDING,
        )
        val rowId = dao.insertIgnore(entity)
        if (rowId != -1L) {
            onEventEnqueued?.invoke()
        }
        return eventHash
    }

    /** Content receipt and outbox row commit atomically, including after process death. */
    suspend fun enqueueOrderTreeIfNew(
        contentHash: String,
        appPkg: String,
        rawPayload: String,
        capturedAtMs: Long,
        metaJson: String,
    ): String? {
        val eventHash = WireEnvelopeCrypto.computeCanonicalEventHash(
            source = WireContract.SOURCE_UI_TREE,
            appPkg = appPkg,
            capturedAtMs = capturedAtMs,
            rawPayload = rawPayload,
        )
        val inserted = dao.insertOrderIfNew(
            PendingRawEventEntity(
                eventHash = eventHash,
                source = WireContract.SOURCE_UI_TREE,
                appPkg = appPkg,
                capturedAtMs = capturedAtMs,
                rawPayload = rawPayload,
                metaJson = normalizeMetaJson(metaJson),
            ),
            CapturedOrderContentEntity(contentHash, eventHash),
        )
        if (inserted) onEventEnqueued?.invoke()
        return eventHash.takeIf { inserted }
    }

    suspend fun fetchPendingBatch(limit: Int = WireContract.DEFAULT_BATCH_SIZE): List<PendingRawEventEntity> {
        return dao.fetchPendingBatch(limit.coerceIn(1, WireContract.MAX_EVENTS_PER_BATCH))
    }

    suspend fun countPending(): Int = dao.countPending()

    suspend fun listRecent(limit: Int = 100): List<PendingRawEventEntity> = dao.listRecent(limit)

    suspend fun markDelivered(hashes: List<String>, status: String, sentAtMs: Long = System.currentTimeMillis()) {
        if (hashes.isNotEmpty()) {
            dao.markDelivered(hashes, status, sentAtMs)
        }
    }

    suspend fun markFailedAttempt(hashes: List<String>, error: String) {
        if (hashes.isNotEmpty()) {
            dao.markFailedAttempt(hashes, error.take(512))
        }
    }

    suspend fun pruneDelivered(retentionDays: Int, nowMs: Long = System.currentTimeMillis()): Int {
        val days = retentionDays.coerceAtLeast(1).toLong()
        val cutoffMs = nowMs - days * 24L * 60L * 60L * 1000L
        return dao.pruneDeliveredBefore(cutoffMs)
    }

    companion object {
        fun toWireItem(entity: PendingRawEventEntity): RawEventWireItem {
            val metaObj = runCatching {
                val parsed = JsonParser.parseString(entity.metaJson)
                if (parsed.isJsonObject) parsed.asJsonObject else JsonObject()
            }.getOrDefault(JsonObject())

            return RawEventWireItem(
                eventHash = entity.eventHash,
                source = entity.source,
                appPkg = entity.appPkg,
                capturedAtMs = entity.capturedAtMs,
                rawPayload = entity.rawPayload,
                meta = metaObj,
                attachmentB64 = entity.attachmentB64,
                attachmentMime = entity.attachmentMime,
            )
        }

        private fun normalizeMetaJson(metaJson: String): String {
            return runCatching {
                val parsed = JsonParser.parseString(metaJson)
                if (parsed.isJsonObject) parsed.asJsonObject.toString() else "{}"
            }.getOrDefault("{}")
        }
    }
}
