package top.jwyihao.ledgercapture.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

/** Small durable receipt index, independent of the timestamp-based wire event hash. */
@Entity(tableName = "captured_order_content")
data class CapturedOrderContentEntity(
    @PrimaryKey @ColumnInfo(name = "content_hash") val contentHash: String,
    @ColumnInfo(name = "event_hash") val eventHash: String,
)
