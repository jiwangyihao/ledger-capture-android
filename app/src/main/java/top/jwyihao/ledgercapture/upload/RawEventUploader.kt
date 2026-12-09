package top.jwyihao.ledgercapture.upload

import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import top.jwyihao.ledgercapture.BuildConfig
import top.jwyihao.ledgercapture.config.IngestEndpointConfig
import top.jwyihao.ledgercapture.config.SecureConfigStore
import top.jwyihao.ledgercapture.crypto.IngestResponse
import top.jwyihao.ledgercapture.crypto.RawEventBatchPayload
import top.jwyihao.ledgercapture.crypto.WireEnvelopeCrypto
import top.jwyihao.ledgercapture.data.EventStatus
import top.jwyihao.ledgercapture.data.RawEventRepository
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Sends the payment outbox through the existing Wire Contract v1. */
class RawEventUploader(
    private val repository: RawEventRepository,
    private val configStore: SecureConfigStore,
    private val canTransfer: () -> Boolean,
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

    private val uploadMutex = Mutex()
    private val callLock = Any()
    private var activeCall: Call? = null

    fun cancelRequests() {
        synchronized(callLock) { activeCall?.cancel() }
    }

    suspend fun flushPendingBatches(): UploadSummary = withContext(Dispatchers.IO) {
        uploadMutex.withLock {
            var totalAccepted = 0
            var totalDuplicates = 0
            var endpoint: String? = null
            fun summary(error: String? = null) = UploadSummary(
                error == null, totalAccepted + totalDuplicates, totalAccepted, totalDuplicates, endpoint, error,
            )

            if (!canTransfer()) return@withLock summary(PAUSED)
            var batch = repository.fetchPendingBatch()
            if (batch.isEmpty()) return@withLock summary()
            val cfg = configStore.loadConfig()
            if (!cfg.isConfigured()) {
                val error = "请先完成服务端配对"
                configStore.recordUploadError(error)
                return@withLock summary(error)
            }
            val publicKey = runCatching {
                WireEnvelopeCrypto.decodeKeyMaterial(cfg.serverPublicKey, expectedLen = 32)
            }.getOrElse {
                val error = "服务端公钥格式无效"
                configStore.recordUploadError(error)
                return@withLock summary(error)
            }
            val hmacSecret = runCatching {
                WireEnvelopeCrypto.decodeHmacSecret(cfg.hmacSecret)
            }.getOrElse {
                val error = "配对签名参数格式无效"
                configStore.recordUploadError(error)
                return@withLock summary(error)
            }

            while (batch.isNotEmpty()) {
                ensureActive()
                if (!canTransfer()) return@withLock summary(PAUSED)
                val hashes = batch.map { it.eventHash }
                val payload = RawEventBatchPayload(cfg.deviceId, System.currentTimeMillis(), batch.map(RawEventRepository::toWireItem))
                val result = postWithFailover(cfg, payload, publicKey, hmacSecret)
                val response = result.response
                if (response == null) {
                    val error = result.error ?: "上报失败"
                    if (error != PAUSED) {
                        repository.markFailedAttempt(hashes, error)
                        configStore.recordUploadError(error)
                    }
                    return@withLock summary(error)
                }
                if (response.acceptedHashes.isNotEmpty() || response.duplicateHashes.isNotEmpty()) {
                    repository.markDelivered(response.acceptedHashes.toList(), EventStatus.SENT, System.currentTimeMillis())
                    repository.markDelivered(response.duplicateHashes.toList(), EventStatus.DUPLICATE, System.currentTimeMillis())
                } else {
                    // A count-only acknowledgment confirms the whole batch but does not identify individual duplicates.
                    val status = if (response.acceptedCount == 0) EventStatus.DUPLICATE else EventStatus.SENT
                    repository.markDelivered(hashes, status, System.currentTimeMillis())
                }
                totalAccepted += response.acceptedCount
                totalDuplicates += response.duplicateCount
                endpoint = result.endpoint
                configStore.recordUploadSuccess(response.acceptedCount, response.duplicateCount)
                batch = repository.fetchPendingBatch()
            }
            repository.pruneDelivered(cfg.retentionDays)
            summary()
        }
    }

    private data class PostResult(val endpoint: String? = null, val response: IngestResponse? = null, val error: String? = null)

    private fun postWithFailover(
        config: IngestEndpointConfig,
        payload: RawEventBatchPayload,
        publicKey: ByteArray,
        secret: ByteArray,
    ): PostResult {
        var lastError = "请配置有效的 HTTPS 上报地址"
        for (address in config.endpointCandidates()) {
            val url = address.toHttpUrlOrNull() ?: continue
            val localDebug = BuildConfig.DEBUG && url.host in setOf("localhost", "127.0.0.1", "::1")
            if ((!url.isHttps && !localDebug) || url.username.isNotEmpty() || url.password.isNotEmpty()) continue
            val signed = WireEnvelopeCrypto.buildSignedEncryptedRequest(payload, config.kid, publicKey, config.bearerToken, secret)
            val request = Request.Builder().url(url).post(signed.bodyBytes.toRequestBody(JSON_MEDIA_TYPE))
            signed.headersMap().forEach { (name, value) -> request.header(name, value) }
            val call = synchronized(callLock) {
                if (!canTransfer()) return PostResult(error = PAUSED)
                httpClient.newCall(request.build()).also { activeCall = it }
            }
            try {
                call.execute().use { http ->
                    if (http.isSuccessful) {
                        val response = runCatching { IngestResponse.parse(JsonParser.parseString(http.body?.string())) }.getOrNull()
                        if (response?.acknowledges(payload) == true) return PostResult(address, response)
                        lastError = "服务端未确认整批记录"
                    } else {
                        lastError = "上报服务返回 HTTP ${http.code}"
                    }
                }
            } catch (_: IOException) {
                if (!canTransfer()) return PostResult(error = PAUSED)
                lastError = "上报网络连接失败"
            } finally {
                synchronized(callLock) { activeCall = null }
            }
        }
        return PostResult(error = lastError)
    }

    private fun IngestResponse.acknowledges(payload: RawEventBatchPayload): Boolean {
        if (!ok || acceptedCount < 0 || duplicateCount < 0 || acceptedCount.toLong() + duplicateCount != payload.events.size.toLong()) return false
        if (acceptedHashes.isEmpty() && duplicateHashes.isEmpty()) return true
        return (acceptedHashes union duplicateHashes) == payload.events.mapTo(mutableSetOf()) { it.eventHash }
    }

    companion object {
        private const val PAUSED = "支付通知采集已暂停或系统授权已撤销"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        private fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .build()
    }
}
