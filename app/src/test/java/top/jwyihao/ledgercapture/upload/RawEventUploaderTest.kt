package top.jwyihao.ledgercapture.upload

import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
import top.jwyihao.ledgercapture.data.PendingRawEventEntity
import top.jwyihao.ledgercapture.data.RawEventRepository

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class RawEventUploaderTest {

    private lateinit var db: CaptureDatabase
    private lateinit var repo: RawEventRepository
    private lateinit var configStore: SecureConfigStore
    private lateinit var primaryServer: MockWebServer
    private lateinit var backupServer: MockWebServer

    @Before
    fun setUp() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        db = CaptureDatabase.inMemory(ctx)
        repo = RawEventRepository(db.pendingRawEventDao())
        configStore = SecureConfigStore(ctx)
        primaryServer = MockWebServer().apply { start() }
        backupServer = MockWebServer().apply { start() }
    }

    @After
    fun tearDown() {
        db.close()
        primaryServer.shutdown()
        backupServer.shutdown()
    }

    @Test
    fun flushEncryptsSignsFailsOverToBackupAndDequeuesIdempotently() = runTest {
        val (serverPriv, serverPub) = WireEnvelopeCrypto.generateX25519KeyPair()
        val hmacSecret = WireEnvelopeCrypto.hexToBytes(
            "a0a1a2a3a4a5a6a7a8a9aaabacadaeafb0b1b2b3b4b5b6b7b8b9babbbcbdbebf"
        )
        val kid = "k20261208-failover"
        val bearer = "bearer-secret-token"

        configStore.saveConfig(
            primaryEndpoint = primaryServer.url("/api/v1/raw-events").toString(),
            backupEndpoint = backupServer.url("/api/v1/raw-events").toString(),
            kid = kid,
            serverPublicKey = WireEnvelopeCrypto.b64uEncode(serverPub),
            bearerToken = bearer,
            hmacSecret = WireEnvelopeCrypto.b64uEncode(hmacSecret),
        )

        val eventHash = repo.enqueueRawEvent(
            source = WireContract.SOURCE_AUTO_HOOK,
            appPkg = "com.eg.android.AlipayGphone",
            rawPayload = """{"amount":"42.00","merchant":"盒马鲜生"}""",
            capturedAtMs = 1_796_707_660_000L,
        )

        // Primary returns 503 -> uploader must seamlessly fail over to backup!
        primaryServer.enqueue(MockResponse().setResponseCode(503).setBody("edge unavailable"))
        backupServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"ok":true,"accepted":1,"duplicates":0,"event_ids":[1]}""")
        )

        val uploader = RawEventUploader(repo, configStore)
        val summary = uploader.flushPendingBatches()

        assertTrue(summary.success)
        assertEquals(1, summary.uploadedEvents)
        assertEquals(1, summary.acceptedCount)
        assertEquals(0, repo.countPending())

        // Verify backup server received a cryptographically valid Wire Contract v1 request
        val recorded = backupServer.takeRequest()
        assertEquals("Bearer $bearer", recorded.getHeader(WireContract.HEADER_AUTHORIZATION))
        val ts = recorded.getHeader(WireContract.HEADER_TIMESTAMP)!!.toLong()
        val nonce = recorded.getHeader(WireContract.HEADER_NONCE)!!
        val sig = recorded.getHeader(WireContract.HEADER_SIGNATURE)!!
        val rawBodyBytes = recorded.body.readByteArray()

        assertTrue(WireEnvelopeCrypto.verifyHmacSignatureHex(hmacSecret, ts, nonce, rawBodyBytes, sig))

        val env = WireEnvelopeCrypto.gson.fromJson(String(rawBodyBytes, Charsets.UTF_8), WireEnvelope::class.java)
        assertEquals(1, env.v)
        assertEquals(kid, env.kid)

        val decryptedJson = WireEnvelopeCrypto.decryptEnvelope(env, serverPriv, ts, nonce)
        val batch = WireEnvelopeCrypto.gson.fromJson(decryptedJson, RawEventBatchPayload::class.java)
        assertEquals(1, batch.events.size)
        assertEquals(eventHash, batch.events[0].eventHash)
        assertEquals("com.eg.android.AlipayGphone", batch.events[0].appPkg)
    }

    @Test
    fun selectCdnSafeChunkSplitsLargeAttachmentsUnderLimit() {
        val bigAttachment = "A".repeat(450_000) // ~450KB b64u screenshot
        val items = (1..5).map { idx ->
            PendingRawEventEntity(
                id = idx.toLong(),
                eventHash = "%064d".format(idx),
                source = WireContract.SOURCE_SCREENSHOT,
                appPkg = "com.taobao.taobao",
                capturedAtMs = 1000L + idx,
                rawPayload = "{}",
                attachmentB64 = bigAttachment,
                attachmentMime = "image/webp",
            )
        }
        val chunk = RawEventUploader.selectCdnSafeChunk(items, maxEstimatedBytes = 1_500_000)
        // 450_000 * 1.4 = 630_000 -> at most 2 per batch (< 1.5 MiB)
        assertEquals(2, chunk.size)
    }
}
