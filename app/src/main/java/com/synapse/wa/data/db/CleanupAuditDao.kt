package com.synapse.wa.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Dao
interface CleanupAuditDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertRun(run: CleanupRunEntity)

    @Query(
        """
        UPDATE cleanup_runs
        SET finished_at_ms = :finishedAtMs,
            deleted_count = :deletedCount,
            failed_count = :failedCount,
            skipped_count = :skippedCount,
            status = :status,
            abort_reason = :abortReason
        WHERE run_id = :runId
        """,
    )
    suspend fun finalizeRun(
        runId: String,
        finishedAtMs: Long,
        deletedCount: Int,
        failedCount: Int,
        skippedCount: Int,
        status: CleanupRunStatus,
        abortReason: String?,
    )

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertItem(item: CleanupItemEntity): Long

    @Transaction
    @Query("SELECT * FROM cleanup_runs ORDER BY started_at_ms DESC")
    fun observeRunsWithItems(): Flow<List<CleanupRunWithItems>>

    @Transaction
    @Query("SELECT * FROM cleanup_runs WHERE run_id = :runId LIMIT 1")
    suspend fun getRunWithItems(runId: String): CleanupRunWithItems?
}
