package top.jwyihao.ledgercapture.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

object EventStatus {
    const val PENDING = "PENDING"
    const val SENT = "SENT"
    const val DUPLICATE = "DUPLICATE"
}

/** Outbox for minimal payment notification records and their delivery status. */
@Entity(
    tableName = "pending_raw_events",
    indices = [
        Index(value = ["event_hash"], unique = true),
        Index(value = ["status", "captured_at_ms"]),
    ],
)
data class PendingRawEventEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,

    @ColumnInfo(name = "event_hash")
    val eventHash: String,

    @ColumnInfo(name = "source")
    val source: String,

    @ColumnInfo(name = "app_pkg")
    val appPkg: String,

    @ColumnInfo(name = "captured_at_ms")
    val capturedAtMs: Long,

    @ColumnInfo(name = "raw_payload")
    val rawPayload: String,

    @ColumnInfo(name = "status")
    val status: String = EventStatus.PENDING,

    @ColumnInfo(name = "retry_count")
    val retryCount: Int = 0,

    @ColumnInfo(name = "last_error")
    val lastError: String? = null,

    @ColumnInfo(name = "sent_at_ms")
    val sentAtMs: Long? = null,
)
