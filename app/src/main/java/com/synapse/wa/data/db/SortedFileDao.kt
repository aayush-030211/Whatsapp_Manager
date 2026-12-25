package com.synapse.wa.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface SortedFileDao {
    @Query("SELECT * FROM sorted_files WHERE source_uri = :sourceUri LIMIT 1")
    suspend fun findBySourceUri(sourceUri: String): SortedFileEntity?

    /** Batched source-URI lookup avoiding N+1 queries during media reconciliation loops. */
    @Query("SELECT * FROM sorted_files WHERE source_uri IN (:sourceUris)")
    suspend fun findBySourceUris(sourceUris: List<String>): List<SortedFileEntity>

    @Query(
        """
        SELECT * FROM sorted_files
        WHERE sha256 = :sha256 AND verify_status = 'VERIFIED' AND is_duplicate_skipped = 0
        LIMIT 1
        """,
    )
    suspend fun findVerifiedOriginalBySha256(sha256: String): SortedFileEntity?

    /** Batched SHA-256 deduplication lookup avoiding N+1 queries across large media scans. */
    @Query(
        """
        SELECT * FROM sorted_files
        WHERE sha256 IN (:sha256s) AND verify_status = 'VERIFIED' AND is_duplicate_skipped = 0
        """,
    )
    suspend fun findVerifiedOriginalsBySha256s(sha256s: List<String>): List<SortedFileEntity>

    @Query("SELECT COUNT(*) FROM sorted_files")
    suspend fun getCount(): Int

    @Query("SELECT * FROM sorted_files ORDER BY sorted_at_ms DESC, id DESC LIMIT :limit OFFSET :offset")
    suspend fun getPage(
        limit: Int,
        offset: Int,
    ): List<SortedFileEntity>

    @Query("SELECT COUNT(*) FROM sorted_files WHERE sanitized_folder_name = :folderName")
    suspend fun getCountInFolder(folderName: String): Int

    @Query(
        """
        SELECT * FROM sorted_files
        WHERE sanitized_folder_name = :folderName
        ORDER BY sorted_at_ms DESC, id DESC
        LIMIT :limit OFFSET :offset
        """,
    )
    suspend fun getFolderPage(
        folderName: String,
        limit: Int,
        offset: Int,
    ): List<SortedFileEntity>

    @Query(
        """
        SELECT * FROM sorted_files
        WHERE sorted_at_ms < :beforeSortedAtMs
        ORDER BY sorted_at_ms DESC, id DESC
        LIMIT :limit
        """,
    )
    suspend fun getPageBeforeCursor(
        beforeSortedAtMs: Long,
        limit: Int,
    ): List<SortedFileEntity>

    @Query("SELECT * FROM sorted_files WHERE id = :id LIMIT 1")
    suspend fun findById(id: Long): SortedFileEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertOrReplace(file: SortedFileEntity): Long

    @Query(
        """
        SELECT * FROM sorted_files
        WHERE sanitized_folder_name = :folderName
        ORDER BY sorted_at_ms DESC
        """,
    )
    fun observeFilesInFolder(folderName: String): Flow<List<SortedFileEntity>>

    @Query("SELECT * FROM sorted_files ORDER BY sorted_at_ms DESC")
    fun observeAll(): Flow<List<SortedFileEntity>>

    @Query(
        """
        SELECT
            sanitized_folder_name AS sanitizedFolderName,
            MAX(assigned_group_title) AS assignedGroupTitle,
            MAX(group_chat_key) AS groupChatKey,
            COUNT(*) AS fileCount,
            COALESCE(SUM(size_bytes), 0) AS totalBytes,
            SUM(CASE WHEN attribution_status = 'UNSORTED' THEN 1 ELSE 0 END) AS unsortedCount
        FROM sorted_files
        WHERE verify_status = 'VERIFIED'
        GROUP BY sanitized_folder_name
        ORDER BY CASE WHEN sanitized_folder_name = 'Unsorted' THEN 0 ELSE 1 END,
                 MAX(sorted_at_ms) DESC
        """,
    )
    fun observeFolderSummaries(): Flow<List<GroupFolderSummary>>

    @Query(
        """
        SELECT
            COALESCE(SUM(CASE WHEN is_duplicate_skipped = 1 THEN size_bytes ELSE 0 END), 0) AS dedupedBytes,
            COALESCE(
                SUM(CASE WHEN is_moved_source_deleted = 1 AND is_duplicate_skipped = 0 THEN size_bytes ELSE 0 END),
                0
            ) AS freedBytes,
            COUNT(*) AS totalVerifiedFiles
        FROM sorted_files
        WHERE verify_status = 'VERIFIED'
        """,
    )
    fun observeStorageSavedStats(): Flow<StorageSavedStats>

    @Query(
        """
        UPDATE sorted_files
        SET group_chat_key = :groupChatKey,
            assigned_group_title = :groupTitle,
            sanitized_folder_name = :folderName,
            dest_path = :newDestPath,
            attribution_status = :status,
            attribution_confidence = 1.0,
            attribution_reason = 'MANUAL_REASSIGN'
        WHERE id = :fileId
        """,
    )
    suspend fun updateReassignment(
        fileId: Long,
        groupChatKey: String,
        groupTitle: String,
        folderName: String,
        newDestPath: String,
        status: AttributionStatus = AttributionStatus.MANUAL_ASSIGNED,
    )
}
