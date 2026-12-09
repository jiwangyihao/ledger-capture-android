package top.jwyihao.ledgercapture.data

import android.content.Context
import android.content.ContextWrapper
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class LegacyPaymentQueueImporterTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun mergesBothOldQueuesWithoutIdCollisionAndNeverResurrectsPrunedRows() = runTest {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val context = object : ContextWrapper(base) {
            override fun getDatabasePath(name: String): File = File(folder.root, name)
        }
        val legacy = context.getDatabasePath(LegacyPaymentQueueImporter.SOURCE_NAME)
        SQLiteDatabase.openOrCreateDatabase(legacy, null).use { old ->
            old.execSQL("CREATE TABLE pending_raw_events (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, event_hash TEXT NOT NULL, source TEXT NOT NULL, app_pkg TEXT NOT NULL, captured_at_ms INTEGER NOT NULL, raw_payload TEXT NOT NULL, status TEXT NOT NULL, retry_count INTEGER NOT NULL, last_error TEXT, sent_at_ms INTEGER)")
            old.execSQL("INSERT INTO pending_raw_events VALUES (1, 'old-pending', 'payment_notification', 'com.tencent.mm', 1700000000000, 'original payment payload', 'PENDING', 3, 'offline', NULL)")
            old.execSQL("INSERT INTO pending_raw_events VALUES (2, 'old-sent', 'payment_notification', 'com.eg.android.AlipayGphone', 1700000000001, 'delivered payload', 'SENT', 1, NULL, 1700000000002)")
        }
        val db = CaptureDatabase.inMemory(base)
        try {
            val repository = RawEventRepository(db.pendingRawEventDao())
            repository.enqueueRawEvent("auto_hook", "com.tencent.mm", "v0.1 retained raw payload", 1700000000003)
            val importer = LegacyPaymentQueueImporter(context)
            importer.onOpen(db.openHelper.writableDatabase)
            assertEquals(2, repository.countPending())
            val rows = repository.listRecent()
            assertEquals(3, rows.size)
            val pending = rows.single { it.eventHash == "old-pending" }
            assertEquals("original payment payload", pending.rawPayload)
            assertEquals("payment_notification", pending.source)
            assertEquals(3, pending.retryCount)
            assertEquals("offline", pending.lastError)
            assertNull(pending.attachmentB64)
            assertTrue(pending.metaJson.contains("0.2.0"))
            assertEquals(1, repository.pruneDelivered(1, 1800000000000))
            importer.onOpen(db.openHelper.writableDatabase)
            assertEquals(2, repository.listRecent().size)
            assertTrue(legacy.isFile)
        } finally {
            db.close()
        }
    }
}
