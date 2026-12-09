package top.jwyihao.ledgercapture.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [PendingRawEventEntity::class],
    version = 1,
    exportSchema = false,
)
abstract class CaptureDatabase : RoomDatabase() {
    abstract fun pendingRawEventDao(): PendingRawEventDao

    companion object {
        // v0.1.x used ledger_capture_raw_queue.db. Open only the new authorized-notice queue.
        internal const val DB_NAME = "ledger_capture_payment_queue.db"

        @Volatile
        private var instance: CaptureDatabase? = null

        fun getInstance(context: Context): CaptureDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    CaptureDatabase::class.java,
                    DB_NAME,
                ).build().also { instance = it }
            }
        }

        fun inMemory(context: Context): CaptureDatabase {
            return Room.inMemoryDatabaseBuilder(
                context.applicationContext,
                CaptureDatabase::class.java,
            ).allowMainThreadQueries().build()
        }
    }
}
