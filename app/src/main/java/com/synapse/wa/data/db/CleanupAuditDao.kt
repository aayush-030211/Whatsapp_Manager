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

    /** Batched insert avoiding per-item insert loops when aborting or recording batch outcomes. */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertItems(items: List<CleanupItemEntity>): List<Long>

    @Query("SELECT COUNT(*) FROM cleanup_runs")
    suspend fun getRunsCount(): Int

    @Query("SELECT * FROM cleanup_runs ORDER BY started_at_ms DESC, run_id DESC LIMIT :limit OFFSET :offset")
    suspend fun getRunsPage(
        limit: Int,
        offset: Int,
    ): List<CleanupRunEntity>

    @Transaction
    @Query("SELECT * FROM cleanup_runs ORDER BY started_at_ms DESC, run_id DESC LIMIT :limit OFFSET :offset")
    suspend fun getRunsWithItemsPage(
        limit: Int,
        offset: Int,
    ): List<CleanupRunWithItems>

    @Transaction
    @Query(
        """
        SELECT * FROM cleanup_runs
        WHERE started_at_ms < :beforeStartedAtMs
        ORDER BY started_at_ms DESC, run_id DESC
        LIMIT :limit
        """,
    )
    suspend fun getRunsWithItemsBeforeCursor(
        beforeStartedAtMs: Long,
        limit: Int,
    ): List<CleanupRunWithItems>

    @Transaction
    @Query("SELECT * FROM cleanup_runs ORDER BY started_at_ms DESC")
    fun observeRunsWithItems(): Flow<List<CleanupRunWithItems>>

    @Transaction
    @Query("SELECT * FROM cleanup_runs WHERE run_id = :runId LIMIT 1")
    suspend fun getRunWithItems(runId: String): CleanupRunWithItems?
}
