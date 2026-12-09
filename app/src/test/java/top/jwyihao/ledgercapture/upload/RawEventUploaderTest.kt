package top.jwyihao.ledgercapture.upload

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.google.gson.JsonParser
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import top.jwyihao.ledgercapture.config.SecureConfigStore
import top.jwyihao.ledgercapture.crypto.RawEventBatchPayload
import top.jwyihao.ledgercapture.crypto.WireContract
import top.jwyihao.ledgercapture.crypto.WireEnvelope
import top.jwyihao.ledgercapture.crypto.WireEnvelopeCrypto
import top.jwyihao.ledgercapture.data.CaptureDatabase
import top.jwyihao.ledgercapture.data.RawEventRepository
import top.jwyihao.ledgercapture.notification.PaymentNoticeParser
import java.io.File
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RawEventUploaderTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val configStore = SecureConfigStore(context)
    private lateinit var db: CaptureDatabase
    private lateinit var repo: RawEventRepository

    @Before
    fun setUp() {
        db = CaptureDatabase.inMemory(context)
        repo = RawEventRepository(db.pendingRawEventDao())
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun failoverEncryptsMinimalPayloadWithFreshNonceAndDequeuesOnlyOnAcknowledgment() = runTest {
        MockWebServer().use { primary ->
            MockWebServer().use { backup ->
                val (serverPrivate, serverPublic) = WireEnvelopeCrypto.generateX25519KeyPair()
                val hmac = ByteArray(32).apply(SecureRandom()::nextBytes)
                configStore.saveConfig(
                    primary.url("/api/v1/raw-events").toString(), backup.url("/api/v1/raw-events").toString(),
                    "test-kid", WireEnvelopeCrypto.b64uEncode(serverPublic), "isolated-test", WireEnvelopeCrypto.b64uEncode(hmac),
                )
                val hash = enqueue()
                primary.enqueue(MockResponse().setResponseCode(503))
                backup.enqueue(okResponse(0, 0))
                val uploader = RawEventUploader(repo, configStore, { true })
                assertFalse(uploader.flushPendingBatches().success)
                assertEquals(1, repo.observePendingCount().first())
                val firstPrimary = primary.takeRequest(5, TimeUnit.SECONDS)!!
                val firstBackup = backup.takeRequest(5, TimeUnit.SECONDS)!!
                primary.enqueue(okResponse(0, 1))
                val retry = uploader.flushPendingBatches()
                assertTrue(retry.success)
                assertEquals(1, retry.duplicateCount)
                assertEquals(0, repo.observePendingCount().first())
                val recorded = primary.takeRequest(5, TimeUnit.SECONDS)!!
                val requests = listOf(firstPrimary, firstBackup, recorded)
                assertEquals(3, requests.map { it.getHeader(WireContract.HEADER_NONCE) }.toSet().size)
                for (request in requests) {
                    val body = request.body.readByteArray()
                    val ts = request.getHeader(WireContract.HEADER_TIMESTAMP)!!.toLong()
                    val nonce = request.getHeader(WireContract.HEADER_NONCE)!!
                    val sig = request.getHeader(WireContract.HEADER_SIGNATURE)!!
                    assertTrue(WireEnvelopeCrypto.verifyHmacSignatureHex(hmac, ts, nonce, body, sig))
                    val envelope = WireEnvelopeCrypto.gson.fromJson(body.decodeToString(), WireEnvelope::class.java)
                    val decrypted = WireEnvelopeCrypto.decryptEnvelope(envelope, serverPrivate, ts, nonce)
                    val batch = WireEnvelopeCrypto.gson.fromJson(decrypted, RawEventBatchPayload::class.java)
                    val event = batch.events.single()
                    assertEquals(hash, event.eventHash)
                    assertEquals("payment_notification", event.source)
                    assertEquals(PaymentNoticeParser.ALIPAY, event.appPkg)
                    assertNull(event.attachmentB64)
                    assertNull(event.attachmentMime)
                    assertEquals(setOf("schema_version", "provenance"), event.meta.keySet())
                    val raw = JsonParser.parseString(event.rawPayload).asJsonObject
                    assertEquals(setOf("occurred_at_ms", "direction", "amount_minor", "currency", "transaction_id"), raw.keySet())
                    assertEquals(event.capturedAtMs, raw["occurred_at_ms"].asLong)
                }
            }
        }
    }

    @Test
    fun revocationPreventsOutboxTransferUntilUserEnablesItAgain() = runTest {
        MockWebServer().use { server ->
            val (_, publicKey) = WireEnvelopeCrypto.generateX25519KeyPair()
            val hmac = ByteArray(32).apply(SecureRandom()::nextBytes)
            configStore.saveConfig(server.url("/").toString(), "", "test-kid", WireEnvelopeCrypto.b64uEncode(publicKey), "isolated-test", WireEnvelopeCrypto.b64uEncode(hmac))
            enqueue()
            var canTransfer = false
            val uploader = RawEventUploader(repo, configStore, { canTransfer })
            assertFalse(uploader.flushPendingBatches().success)
            assertEquals(0, server.requestCount)
            assertEquals(1, repo.observePendingCount().first())
            canTransfer = true
            server.enqueue(okResponse(1, 0))
            assertTrue(uploader.flushPendingBatches().success)
            assertEquals(0, repo.observePendingCount().first())
        }
    }

    @Test
    fun realPythonIngestInteroperatesWithKotlinUploaderAndRejectsEnvelopeReplay() = runTest {
        val pairingPath = System.getenv("LEDGER_CAPTURE_INTEROP_PAIRING_FILE")
        assumeTrue("Start an isolated personal-ledger ingest server to run this test", !pairingPath.isNullOrBlank())
        val cfg = configStore.importPairingJson(File(pairingPath!!).readText()).getOrThrow()
        assertTrue(cfg.primaryEndpoint.startsWith("http://127.0.0.1:"))
        var sentRequest: Request? = null
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            sentRequest = chain.request()
            chain.proceed(chain.request())
        }.build()
        val postedAtMs = System.currentTimeMillis()
        val firstHash = enqueue(at = postedAtMs)
        val first = RawEventUploader(repo, configStore, { true }, client).flushPendingBatches()
        assertEquals(1, first.acceptedCount)
        assertEquals(0, repo.observePendingCount().first())
        OkHttpClient().newCall(checkNotNull(sentRequest)).execute().use { replay -> assertEquals(409, replay.code) }
        val secondDb = CaptureDatabase.inMemory(context)
        try {
            val secondRepo = RawEventRepository(secondDb.pendingRawEventDao())
            assertEquals(firstHash, enqueue(secondRepo, postedAtMs + 10))
            val retry = RawEventUploader(secondRepo, configStore, { true }, client).flushPendingBatches()
            assertEquals(1, retry.duplicateCount)
            assertEquals(0, secondRepo.observePendingCount().first())
        } finally {
            secondDb.close()
        }
    }

    private suspend fun enqueue(repository: RawEventRepository = repo, at: Long = System.currentTimeMillis()): String {
        val parsed = PaymentNoticeParser.parse(PaymentNoticeParser.ALIPAY, "付款成功", "付款成功￥12.34\n交易号：synthetic-interop-payment", at)!!
        return repository.enqueuePayment(parsed, "isolated-notification", at, configStore.getOrCreateDeviceId())
    }

    private fun okResponse(accepted: Int, duplicates: Int) = MockResponse().setBody(
        """{"ok":true,"accepted":$accepted,"duplicates":$duplicates}""",
    )
}
