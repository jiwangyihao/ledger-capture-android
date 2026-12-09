package top.jwyihao.ledgercapture.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "imported_queues")
data class ImportedQueueEntity(@PrimaryKey @ColumnInfo(name = "source_name") val sourceName: String)
