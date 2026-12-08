package top.jwyihao.ledgercapture.upload

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import top.jwyihao.ledgercapture.config.IngestEndpointConfig
import top.jwyihao.ledgercapture.config.SecureConfigStore
import top.jwyihao.ledgercapture.crypto.IngestResponse
import top.jwyihao.ledgercapture.crypto.RawEventBatchPayload
import top.jwyihao.ledgercapture.crypto.RawEventWireItem
import top.jwyihao.ledgercapture.crypto.WireContract
import top.jwyihao.ledgercapture.crypto.WireEnvelopeCrypto
import top.jwyihao.ledgercapture.data.EventStatus
import top.jwyihao.ledgercapture.data.PendingRawEventEntity
import top.jwyihao.ledgercapture.data.RawEventRepository
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Reliable CDN-friendly HTTPS uploader (zero Tailscale dependency).
 *
 * - Packs up to 30 events per batch (<= 50 server limit) while dynamically keeping each
 *   encrypted HTTP request body <= 1.5 MiB for ESA / EdgeOne CDN WAF compatibility.
 * - Encrypts and signs every request using Wire Contract v1 (X25519 + HKDF-SHA256 +
 *   GZIP + AES-256-GCM + Bearer + HMAC-SHA256).
 * - Automatically fails over from Primary Endpoint URL to Backup Endpoint URL.
 * - Performs idempotent dequeue based on server accepted/duplicates confirmation.
 */
class RawEventUploader(
    private val repository: RawEventRepository,
    private val configStore: SecureConfigStore,
    private val httpClient: OkHttpClient = defaultHttpClient(),
) {
    data class UploadSummary(
        val success: Boolean,
        val uploadedEvents: Int,
        val acceptedCount: Int,
        val duplicateCount: Int,
        val usedEndpoint: String?,
        val error: String? = null,
    )

    data class ProbeResult(
        val ok: Boolean,
        val endpoint: String?,
        val httpCode: Int?,
        val detail: String,
    )

    suspend fun flushPendingBatches(maxBatches: Int = 20): UploadSummary = withContext(Dispatchers.IO) {
        val cfg = configStore.loadConfig()
        if (!cfg.isConfigured()) {
            return@withContext UploadSummary(
                success = false,
                uploadedEvents = 0,
                acceptedCount = 0,
                duplicateCount = 0,
                usedEndpoint = null,
                error = "未完成服务端参数配置",
            )
        }

        val serverPubRaw = runCatching {
            WireEnvelopeCrypto.decodeKeyMaterial(cfg.serverPublicKey, expectedLen = 32)
        }.getOrElse {
            val msg = "Server X25519 公钥格式无效: ${it.message}"
            configStore.recordUploadError(msg)
            return@withContext UploadSummary(false, 0, 0, 0, null, msg)
        }
        val hmacSecretBytes = runCatching {
            WireEnvelopeCrypto.decodeHmacSecret(cfg.hmacSecret)
        }.getOrElse {
            val msg = "HMAC Secret 格式无效: ${it.message}"
            configStore.recordUploadError(msg)
            return@withContext UploadSummary(false, 0, 0, 0, null, msg)
        }

        var totalUploaded = 0
        var totalAccepted = 0
        var totalDuplicates = 0
        var lastEndpoint: String? = null

        for (batchIndex in 0 until maxBatches) {
            val candidates = repository.fetchPendingBatch(WireContract.DEFAULT_BATCH_SIZE)
            if (candidates.isEmpty()) break

            val chunk = selectCdnSafeChunk(candidates)
            val wireItems = chunk.map { RawEventRepository.toWireItem(it) }
            val batchPayload = RawEventBatchPayload(
                deviceId = cfg.deviceId,
                sentAtMs = System.currentTimeMillis(),
                events = wireItems,
            )

            val result = postEncryptedWithFailover(
                cfg = cfg,
                batchPayload = batchPayload,
                serverPubRaw = serverPubRaw,
                hmacSecretBytes = hmacSecretBytes,
            )

            if (result.ok && result.response != null) {
                val nowMs = System.currentTimeMillis()
                val resp = result.response
                val sentHashes = chunk.map { it.eventHash }

                if (resp.acceptedHashes.isNotEmpty() || resp.duplicateHashes.isNotEmpty()) {
                    val acc = sentHashes.filter { it in resp.acceptedHashes }
                    val dup = sentHashes.filter { it in resp.duplicateHashes }
                    repository.markDelivered(acc, EventStatus.SENT, nowMs)
                    repository.markDelivered(dup, EventStatus.DUPLICATE, nowMs)
                    val unconfirmed = sentHashes.filter { it !in resp.acceptedHashes && it !in resp.duplicateHashes }
                    if (unconfirmed.isNotEmpty()) {
                        repository.markFailedAttempt(unconfirmed, "not_confirmed_by_server")
                    }
                } else {
                    // Track A integer-count response: {"ok": true, "accepted": N, "duplicates": M}
                    val status = if (resp.acceptedCount == 0 && resp.duplicateCount > 0) {
                        EventStatus.DUPLICATE
                    } else {
                        EventStatus.SENT
                    }
                    repository.markDelivered(sentHashes, status, nowMs)
                }

                totalUploaded += chunk.size
                totalAccepted += resp.acceptedCount
                totalDuplicates += resp.duplicateCount
                lastEndpoint = result.endpoint
                configStore.recordUploadSuccess(
                    endpoint = result.endpoint.orEmpty(),
                    accepted = resp.acceptedCount,
                    duplicates = resp.duplicateCount,
                    nowMs = nowMs,
                )
            } else {
                val err = result.error ?: "upload_failed"
                repository.markFailedAttempt(chunk.map { it.eventHash }, err)
                configStore.recordUploadError(err)
                return@withContext UploadSummary(
                    success = false,
                    uploadedEvents = totalUploaded,
                    acceptedCount = totalAccepted,
                    duplicateCount = totalDuplicates,
                    usedEndpoint = lastEndpoint,
                    error = err,
                )
            }
        }

        // Prune already-delivered rows older than retention window
        runCatching { repository.pruneDelivered(cfg.retentionDays) }

        UploadSummary(
            success = true,
            uploadedEvents = totalUploaded,
            acceptedCount = totalAccepted,
            duplicateCount = totalDuplicates,
            usedEndpoint = lastEndpoint,
        )
    }

    /**
     * Tests the complete end-to-end encrypted pipeline (CDN -> TLS -> Bearer -> HMAC ->
     * X25519 -> HKDF -> AES-256-GCM -> GZIP -> SQLite) using a single diagnostic event.
     */
    suspend fun sendConnectivityProbe(): ProbeResult = withContext(Dispatchers.IO) {
        val cfg = configStore.loadConfig()
        if (!cfg.isConfigured()) {
            return@withContext ProbeResult(false, null, null, "请先填写或导入服务端配对配置")
        }
        val serverPubRaw = runCatching {
            WireEnvelopeCrypto.decodeKeyMaterial(cfg.serverPublicKey, expectedLen = 32)
        }.getOrElse {
            return@withContext ProbeResult(false, null, null, "Server 公钥无效: ${it.message}")
        }
        val hmacSecretBytes = runCatching {
            WireEnvelopeCrypto.decodeHmacSecret(cfg.hmacSecret)
        }.getOrElse {
            return@withContext ProbeResult(false, null, null, "HMAC Secret 无效: ${it.message}")
        }

        val nowMs = System.currentTimeMillis()
        val rawPayload = JsonObject().apply {
            addProperty("type", "connectivity_probe")
            addProperty("device_id", cfg.deviceId)
            addProperty("ts_ms", nowMs)
        }.toString()
        val eventHash = WireEnvelopeCrypto.computeCanonicalEventHash(
            source = WireContract.SOURCE_AUTO_HOOK,
            appPkg = "top.jwyihao.ledgercapture",
            capturedAtMs = nowMs,
            rawPayload = rawPayload,
        )
        val probeBatch = RawEventBatchPayload(
            deviceId = cfg.deviceId,
            sentAtMs = nowMs,
            events = listOf(
                RawEventWireItem(
                    eventHash = eventHash,
                    source = WireContract.SOURCE_AUTO_HOOK,
                    appPkg = "top.jwyihao.ledgercapture",
                    capturedAtMs = nowMs,
                    rawPayload = rawPayload,
                    meta = JsonObject().apply { addProperty("diagnostic_probe", true) },
                )
            ),
        )

        val result = postEncryptedWithFailover(cfg, probeBatch, serverPubRaw, hmacSecretBytes)
        if (result.ok && result.response != null) {
            configStore.recordUploadSuccess(
                endpoint = result.endpoint.orEmpty(),
                accepted = result.response.acceptedCount,
                duplicates = result.response.duplicateCount,
                nowMs = nowMs,
            )
            ProbeResult(
                ok = true,
                endpoint = result.endpoint,
                httpCode = result.httpCode,
                detail = "连通成功 (${result.endpoint}) accepted=${result.response.acceptedCount}, dup=${result.response.duplicateCount}",
            )
        } else {
            val detail = result.error ?: "未知错误"
            configStore.recordUploadError(detail)
            ProbeResult(false, result.endpoint, result.httpCode, detail)
        }
    }

    private data class PostAttemptResult(
        val ok: Boolean,
        val endpoint: String?,
        val httpCode: Int?,
        val response: IngestResponse?,
        val error: String?,
    )

    private fun postEncryptedWithFailover(
        cfg: IngestEndpointConfig,
        batchPayload: RawEventBatchPayload,
        serverPubRaw: ByteArray,
        hmacSecretBytes: ByteArray,
    ): PostAttemptResult {
        val endpoints = cfg.endpointCandidates()
        var lastFailure = PostAttemptResult(false, null, null, null, "未配置 Endpoint URL")

        for (endpoint in endpoints) {
            // Fresh timestamp, nonce, ephemeral key, and HMAC signature per endpoint attempt
            val signed = WireEnvelopeCrypto.buildSignedEncryptedRequest(
                batchPayload = batchPayload,
                kid = cfg.kid,
                serverPubRaw = serverPubRaw,
                bearerToken = cfg.bearerToken,
                hmacSecretBytes = hmacSecretBytes,
            )

            val requestBuilder = Request.Builder()
                .url(endpoint)
                .post(signed.bodyBytes.toRequestBody(JSON_MEDIA_TYPE))
            signed.headersMap().forEach { (k, v) -> requestBuilder.header(k, v) }

            val attempt = try {
                httpClient.newCall(requestBuilder.build()).execute().use { resp ->
                    val code = resp.code
                    val respBody = resp.body?.string().orEmpty()
                    if (code in 200..299) {
                        val parsed = runCatching {
                            IngestResponse.parse(JsonParser.parseString(respBody))
                        }.getOrElse {
                            IngestResponse(false, 0, 0, emptySet(), emptySet(), "parse_error:${it.message}")
                        }
                        if (parsed.ok) {
                            PostAttemptResult(true, endpoint, code, parsed, null)
                        } else {
                            PostAttemptResult(false, endpoint, code, parsed, "server_rejected:${parsed.error ?: respBody.take(120)}")
                        }
                    } else {
                        PostAttemptResult(false, endpoint, code, null, "HTTP $code from $endpoint: ${respBody.take(160)}")
                    }
                }
            } catch (e: IOException) {
                PostAttemptResult(false, endpoint, null, null, "网络异常 ($endpoint): ${e.message}")
            } catch (e: Exception) {
                PostAttemptResult(false, endpoint, null, null, "请求异常 ($endpoint): ${e.message}")
            }

            if (attempt.ok) return attempt
            lastFailure = attempt
        }

        return lastFailure
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        /**
         * Selects a prefix of pending events whose estimated encoded JSON size stays comfortably
         * under 1.5 MiB (accounting for base64url envelope overhead) while always including at
         * least 1 event so oversized individual items don't stall the queue.
         */
        internal fun selectCdnSafeChunk(
            candidates: List<PendingRawEventEntity>,
            maxEstimatedBytes: Int = WireContract.SAFE_MAX_BODY_BYTES,
        ): List<PendingRawEventEntity> {
            if (candidates.isEmpty()) return emptyList()
            val selected = ArrayList<PendingRawEventEntity>(candidates.size)
            var estimatedBytes = 512 // envelope + batch metadata overhead

            for (item in candidates) {
                val payloadBytes = item.rawPayload.toByteArray(Charsets.UTF_8).size
                val metaBytes = item.metaJson.toByteArray(Charsets.UTF_8).size
                val attachmentBytes = item.attachmentB64?.length ?: 0
                // Conservative estimate: attachments are incompressible (WebP) and get base64url-expanded ~1.34x in outer envelope
                val itemEstimate = ((payloadBytes + metaBytes) / 2) + ((attachmentBytes * 14) / 10) + 256

                if (selected.isNotEmpty() && estimatedBytes + itemEstimate > maxEstimatedBytes) {
                    break
                }
                selected.add(item)
                estimatedBytes += itemEstimate
                if (selected.size >= WireContract.MAX_EVENTS_PER_BATCH) break
            }
            return selected
        }

        fun defaultHttpClient(): OkHttpClient {
            return OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build()
        }
    }
}
