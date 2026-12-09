package top.jwyihao.ledgercapture.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [PendingRawEventEntity::class, CapturedOrderContentEntity::class, ImportedQueueEntity::class],
    version = 2,
    exportSchema = false,
)
abstract class CaptureDatabase : RoomDatabase() {
    abstract fun pendingRawEventDao(): PendingRawEventDao

    companion object {
        private const val DB_NAME = "ledger_capture_raw_queue.db"
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS captured_order_content (content_hash TEXT NOT NULL, event_hash TEXT NOT NULL, PRIMARY KEY(content_hash))")
                db.execSQL("CREATE TABLE IF NOT EXISTS imported_queues (source_name TEXT NOT NULL, PRIMARY KEY(source_name))")
            }
        }

        @Volatile
        private var instance: CaptureDatabase? = null

        fun getInstance(context: Context): CaptureDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    CaptureDatabase::class.java,
                    DB_NAME,
                ).addMigrations(MIGRATION_1_2)
                    .addCallback(LegacyPaymentQueueImporter(context.applicationContext))
                    .build().also { instance = it }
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
