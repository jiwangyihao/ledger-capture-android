package top.jwyihao.ledgercapture.data

import android.content.Context
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase

/** v0.2.0 used a different DB and fewer columns. Keep its original file and import once. */
internal class LegacyPaymentQueueImporter(private val context: Context) : RoomDatabase.Callback() {
    override fun onOpen(db: SupportSQLiteDatabase) {
        val legacy = context.getDatabasePath(SOURCE_NAME)
        if (!legacy.isFile) return
        db.query("SELECT 1 FROM imported_queues WHERE source_name = ?", arrayOf(SOURCE_NAME)).use {
            if (it.moveToFirst()) return
        }
        db.execSQL("ATTACH DATABASE ? AS v020_queue", arrayOf(legacy.absolutePath))
        try {
            db.beginTransaction()
            try {
                db.execSQL("""
                    INSERT OR IGNORE INTO pending_raw_events
                    (event_hash, source, app_pkg, captured_at_ms, raw_payload, meta_json,
                     attachment_b64, attachment_mime, status, retry_count, last_error, created_at_ms, sent_at_ms)
                    SELECT event_hash, source, app_pkg, captured_at_ms, raw_payload,
                           '{"migrated_from":"0.2.0","provenance":"authorized_android_notification"}',
                           NULL, NULL, status, retry_count, last_error, captured_at_ms, sent_at_ms
                    FROM v020_queue.pending_raw_events
                """.trimIndent())
                db.execSQL("INSERT INTO imported_queues (source_name) VALUES (?)", arrayOf(SOURCE_NAME))
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        } finally {
            db.execSQL("DETACH DATABASE v020_queue")
        }
    }

    companion object {
        const val SOURCE_NAME = "ledger_capture_payment_queue.db"
    }
}
