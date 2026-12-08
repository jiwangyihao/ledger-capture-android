package top.jwyihao.ledgercapture.data

import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import top.jwyihao.ledgercapture.crypto.WireContract

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RawEventRepositoryTest {

    private lateinit var db: CaptureDatabase
    private lateinit var repo: RawEventRepository

    @Before
    fun setUp() {
        db = CaptureDatabase.inMemory(ApplicationProvider.getApplicationContext())
        repo = RawEventRepository(db.pendingRawEventDao())
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun enqueueDeduplicatesByCanonicalEventHashAndNeverPrunesPending() = runTest {
        val h1 = repo.enqueueRawEvent(
            source = WireContract.SOURCE_AUTO_HOOK,
            appPkg = "com.tencent.mm",
            rawPayload = """{"money":12.50,"shop":"测试商户"}""",
            capturedAtMs = 1_700_000_000_000L,
        )
        val h1Dup = repo.enqueueRawEvent(
            source = WireContract.SOURCE_AUTO_HOOK,
            appPkg = "com.tencent.mm",
            rawPayload = """{"money":12.50,"shop":"测试商户"}""",
            capturedAtMs = 1_700_000_000_000L,
        )
        assertEquals(h1, h1Dup)
        assertEquals(1, repo.countPending())

        val h2 = repo.enqueueRawEvent(
            source = WireContract.SOURCE_SMS,
            appPkg = "com.android.phone",
            rawPayload = """{"sender":"95555","body":"支出100.00元"}""",
            capturedAtMs = 1_700_000_010_000L,
        )
        assertEquals(2, repo.countPending())

        // Mark h1 as SENT, leave h2 PENDING
        repo.markDelivered(listOf(h1), EventStatus.SENT, sentAtMs = 1_700_000_020_000L)
        assertEquals(1, repo.countPending())

        // Prune delivered events older than 1 day relative to a far-future timestamp
        val pruned = repo.pruneDelivered(retentionDays = 1, nowMs = 1_800_000_000_000L)
        assertEquals(1, pruned)
        // Pending h2 MUST still survive!
        assertEquals(1, repo.countPending())
        val remaining = repo.fetchPendingBatch(10)
        assertEquals(1, remaining.size)
        assertEquals(h2, remaining[0].eventHash)
        assertTrue(remaining[0].status == EventStatus.PENDING)
    }
}
