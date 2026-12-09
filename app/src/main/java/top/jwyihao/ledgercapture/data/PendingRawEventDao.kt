package top.jwyihao.ledgercapture.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction

@Dao
interface PendingRawEventDao {

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(entity: PendingRawEventEntity): Long

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertContentIgnore(content: CapturedOrderContentEntity): Long

    @Transaction
    suspend fun insertOrderIfNew(entity: PendingRawEventEntity, content: CapturedOrderContentEntity): Boolean {
        if (insertContentIgnore(content) == -1L) return false
        insertIgnore(entity)
        return true
    }

    @Query(
        "SELECT * FROM pending_raw_events WHERE status = 'PENDING' ORDER BY captured_at_ms ASC, id ASC LIMIT :limit"
    )
    suspend fun fetchPendingBatch(limit: Int): List<PendingRawEventEntity>

    @Query("SELECT COUNT(*) FROM pending_raw_events WHERE status = 'PENDING'")
    suspend fun countPending(): Int

    @Query("SELECT COUNT(*) FROM pending_raw_events")
    suspend fun countAll(): Int

    @Query("SELECT * FROM pending_raw_events ORDER BY captured_at_ms DESC, id DESC LIMIT :limit")
    suspend fun listRecent(limit: Int = 100): List<PendingRawEventEntity>

    @Query(
        "UPDATE pending_raw_events SET status = :status, sent_at_ms = :sentAtMs, last_error = NULL WHERE event_hash IN (:hashes)"
    )
    suspend fun markDelivered(hashes: List<String>, status: String, sentAtMs: Long)

    @Query(
        "UPDATE pending_raw_events SET retry_count = retry_count + 1, last_error = :error WHERE event_hash IN (:hashes)"
    )
    suspend fun markFailedAttempt(hashes: List<String>, error: String)

    /**
     * Prunes ONLY already-delivered (SENT/DUPLICATE) rows older than cutoffMs.
     * Pending rows are never pruned automatically to guarantee zero data loss.
     */
    @Query(
        "DELETE FROM pending_raw_events WHERE status != 'PENDING' AND captured_at_ms < :cutoffMs"
    )
    suspend fun pruneDeliveredBefore(cutoffMs: Long): Int
}
