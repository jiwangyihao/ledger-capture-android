package top.jwyihao.ledgercapture.data

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import top.jwyihao.ledgercapture.notification.PaymentNotice
import top.jwyihao.ledgercapture.notification.PaymentNoticeParser

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RawEventRepositoryTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val time = 1_796_707_660_000L

    @Test
    fun repeatedNotificationOrTransactionCoalescesAndRefundStaysDistinct() = runTest {
        val db = CaptureDatabase.inMemory(context)
        try {
            val repo = RawEventRepository(db.pendingRawEventDao())
            val expense = notice(PaymentNotice.Direction.EXPENSE)
            val hash = repo.enqueuePayment(expense, "notification-1", time, "test-device")
            assertEquals(hash, repo.enqueuePayment(expense.copy(occurredAtMs = time + 250), "notification-2", time + 250, "test-device"))
            assertNotEquals(hash, repo.enqueuePayment(expense.copy(direction = PaymentNotice.Direction.REFUND), "notification-3", time, "test-device"))
            val withoutId = expense.copy(transactionId = null)
            val notificationHash = repo.enqueuePayment(withoutId, "notification-4", time, "test-device")
            assertEquals(notificationHash, repo.enqueuePayment(withoutId.copy(occurredAtMs = time + 10), "notification-4", time, "test-device"))
            assertNotEquals(notificationHash, repo.enqueuePayment(withoutId, "notification-5", time + 10, "test-device"))
            assertEquals(4, repo.observePendingCount().first())
            repo.markDelivered(listOf(hash), EventStatus.SENT, time)
            assertEquals(1, repo.pruneDelivered(retentionDays = 1, nowMs = time + 172_800_000))
            assertEquals(3, repo.observePendingCount().first())
        } finally {
            db.close()
        }
    }

    @Test
    fun upgradeLeavesLegacyDataOutsideTheNewQueue() = runTest {
        val legacyDbName = "ledger_capture_raw_queue.db"
        context.openOrCreateDatabase(legacyDbName, Context.MODE_PRIVATE, null).use { legacy ->
            legacy.execSQL("CREATE TABLE pending_raw_events (source TEXT, status TEXT, raw_payload TEXT)")
            legacy.execSQL("INSERT INTO pending_raw_events VALUES ('notification', 'PENDING', 'synthetic legacy payload')")
        }
        val repo = RawEventRepository(CaptureDatabase.getInstance(context).pendingRawEventDao())
        assertTrue(repo.fetchPendingBatch().isEmpty())
        assertTrue(repo.observeRecent().first().isEmpty())
        repo.enqueuePayment(notice(PaymentNotice.Direction.EXPENSE), "notification-new", time, "test-device")
        assertEquals("payment_notification", repo.fetchPendingBatch().single().source)
        context.openOrCreateDatabase(legacyDbName, Context.MODE_PRIVATE, null).use { legacy ->
            legacy.rawQuery("SELECT status FROM pending_raw_events", null).use { rows ->
                assertTrue(rows.moveToFirst())
                assertEquals("PENDING", rows.getString(0))
            }
        }
    }

    private fun notice(direction: PaymentNotice.Direction) =
        PaymentNotice(PaymentNoticeParser.WECHAT, time, direction, 1234, null, "synthetic-transaction")
}
