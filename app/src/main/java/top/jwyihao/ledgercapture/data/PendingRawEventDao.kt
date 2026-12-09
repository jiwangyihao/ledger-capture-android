package top.jwyihao.ledgercapture.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface PendingRawEventDao {

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(entity: PendingRawEventEntity): Long

    @Query(
        "SELECT * FROM pending_raw_events WHERE status = 'PENDING' ORDER BY captured_at_ms ASC, id ASC LIMIT :limit"
    )
    suspend fun fetchPendingBatch(limit: Int): List<PendingRawEventEntity>

    @Query("SELECT COUNT(*) FROM pending_raw_events WHERE status = 'PENDING'")
    fun observePendingCount(): Flow<Int>

    @Query("SELECT * FROM pending_raw_events ORDER BY captured_at_ms DESC, id DESC LIMIT :limit")
    fun observeRecent(limit: Int = 100): Flow<List<PendingRawEventEntity>>

    @Query(
        "UPDATE pending_raw_events SET status = :status, sent_at_ms = :sentAtMs, last_error = NULL WHERE event_hash IN (:hashes)"
    )
    suspend fun markDelivered(hashes: List<String>, status: String, sentAtMs: Long)

    @Query(
        "UPDATE pending_raw_events SET retry_count = retry_count + 1, last_error = :error WHERE event_hash IN (:hashes)"
    )
    suspend fun markFailedAttempt(hashes: List<String>, error: String)

    /** Only acknowledgments are pruned. Pending notices stay queued until confirmed. */
    @Query(
        "DELETE FROM pending_raw_events WHERE status != 'PENDING' AND captured_at_ms < :cutoffMs"
    )
    suspend fun pruneDeliveredBefore(cutoffMs: Long): Int
}
