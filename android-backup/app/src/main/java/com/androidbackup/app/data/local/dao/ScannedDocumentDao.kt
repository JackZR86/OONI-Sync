package com.androidbackup.app.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.androidbackup.app.data.local.entity.ScannedDocumentEntity
import kotlinx.coroutines.flow.Flow

/**
 * Origine autorevole delle statistiche di inventario restituite da `ScanRepository.getFolderStats()` (Fase 2A.1).
 */
enum class FolderInventoryStatsSource {
    /** Nessun inventario affidabile disponibile (cartella mai scansionata o solo sessioni parziali/fallite). */
    NO_RELIABLE_INVENTORY,

    /** Progresso in corso di una scansione attiva (`RUNNING`) a cui la cartella sta partecipando. */
    ACTIVE_SCAN_IN_PROGRESS,

    /** Statistiche provenienti dall'ultimo inventario affidabile completato della cartella (anche se vuota). */
    RELIABLE_INVENTORY
}

/**
 * Riepilogo statistiche inventario per cartella principale.
 */
data class FolderInventoryStats(
    val folderId: String,
    val fileCount: Int,
    val directoryCount: Int,
    val totalKnownBytes: Long,
    val unknownSizeCount: Int,
    val excludedCount: Int,
    val source: FolderInventoryStatsSource = FolderInventoryStatsSource.NO_RELIABLE_INVENTORY,
    val sourceSessionId: String? = null,
    val hasReliableInventory: Boolean = (source == FolderInventoryStatsSource.RELIABLE_INVENTORY),
    val fingerprintingFailedCount: Int = 0,
    val unsupportedFileCount: Int = 0
)

@Dao
interface ScannedDocumentDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertDocuments(documents: List<ScannedDocumentEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertDocument(document: ScannedDocumentEntity)

    @Query("SELECT * FROM scanned_documents WHERE scan_session_id = :sessionId ORDER BY relative_path ASC")
    suspend fun getDocumentsForSession(sessionId: String): List<ScannedDocumentEntity>

    @Query("SELECT COUNT(*) > 0 FROM scanned_documents WHERE scan_session_id = :sessionId AND backup_folder_id = :folderId AND document_id = :documentId")
    suspend fun isDocumentRecorded(sessionId: String, folderId: String, documentId: String): Boolean

    @Query("SELECT * FROM scanned_documents WHERE scan_session_id = :sessionId AND is_directory = 0 AND is_excluded = 0 ORDER BY relative_path ASC")
    suspend fun getIncludedFilesForSession(sessionId: String): List<ScannedDocumentEntity>

    @Query(
        """
        UPDATE scanned_documents
        SET mime_type = :mimeType,
            size_bytes = :sizeBytes,
            last_modified_timestamp = :lastModifiedTimestamp,
            sha256_hex = :sha256Hex,
            fingerprint_status = :fingerprintStatus,
            fingerprint_error = :fingerprintError,
            fingerprint_timestamp = :fingerprintTimestamp,
            hashed_bytes_read = :hashedBytesRead
        WHERE id = :rowId
        """
    )
    suspend fun updateFingerprintOutcome(
        rowId: String,
        mimeType: String?,
        sizeBytes: Long?,
        lastModifiedTimestamp: Long?,
        sha256Hex: String?,
        fingerprintStatus: String,
        fingerprintError: String?,
        fingerprintTimestamp: Long?,
        hashedBytesRead: Long?
    ): Int

    @Query("SELECT * FROM scanned_documents WHERE scan_session_id = :sessionId ORDER BY relative_path ASC")
    fun observeDocumentsForSession(sessionId: String): Flow<List<ScannedDocumentEntity>>

    @Query("SELECT COUNT(*) FROM scanned_documents WHERE scan_session_id = :sessionId AND is_directory = 0 AND is_excluded = 0")
    suspend fun countFilesForSession(sessionId: String): Int

    @Query("SELECT COUNT(*) FROM scanned_documents WHERE scan_session_id = :sessionId AND is_directory = 1 AND is_excluded = 0 AND relative_path != ''")
    suspend fun countDirectoriesForSession(sessionId: String): Int

    @Query("SELECT COALESCE(SUM(size_bytes), 0) FROM scanned_documents WHERE scan_session_id = :sessionId AND is_directory = 0 AND is_excluded = 0 AND size_bytes IS NOT NULL")
    suspend fun sumKnownBytesForSession(sessionId: String): Long

    @Query("SELECT COUNT(*) FROM scanned_documents WHERE scan_session_id = :sessionId AND is_directory = 0 AND is_excluded = 0 AND size_bytes IS NULL")
    suspend fun countUnknownSizeFilesForSession(sessionId: String): Int

    @Query("SELECT COUNT(*) FROM scanned_documents WHERE scan_session_id = :sessionId AND is_excluded = 1")
    suspend fun countExcludedForSession(sessionId: String): Int

    // Conteggi per singola cartella di backup
    @Query("SELECT COUNT(*) FROM scanned_documents WHERE scan_session_id = :sessionId AND backup_folder_id = :folderId AND is_directory = 0 AND is_excluded = 0")
    suspend fun countFilesForFolder(sessionId: String, folderId: String): Int

    @Query("SELECT COUNT(*) FROM scanned_documents WHERE scan_session_id = :sessionId AND backup_folder_id = :folderId AND is_directory = 1 AND is_excluded = 0 AND relative_path != ''")
    suspend fun countDirectoriesForFolder(sessionId: String, folderId: String): Int

    @Query("SELECT COALESCE(SUM(size_bytes), 0) FROM scanned_documents WHERE scan_session_id = :sessionId AND backup_folder_id = :folderId AND is_directory = 0 AND is_excluded = 0 AND size_bytes IS NOT NULL")
    suspend fun sumKnownBytesForFolder(sessionId: String, folderId: String): Long

    @Query("SELECT COUNT(*) FROM scanned_documents WHERE scan_session_id = :sessionId AND backup_folder_id = :folderId AND is_directory = 0 AND is_excluded = 0 AND size_bytes IS NULL")
    suspend fun countUnknownSizeFilesForFolder(sessionId: String, folderId: String): Int

    @Query("SELECT COUNT(*) FROM scanned_documents WHERE scan_session_id = :sessionId AND backup_folder_id = :folderId AND is_excluded = 1")
    suspend fun countExcludedForFolder(sessionId: String, folderId: String): Int

    @Query(
        """
        SELECT * FROM scanned_documents
        WHERE scan_session_id = :sessionId
          AND fingerprint_status = 'PENDING'
          AND is_directory = 0
          AND is_excluded = 0
        ORDER BY relative_path ASC
        LIMIT :limit
        """
    )
    suspend fun getNextPendingFingerprintBatch(sessionId: String, limit: Int): List<ScannedDocumentEntity>

    @Query(
        """
        SELECT COUNT(*) FROM scanned_documents
        WHERE scan_session_id = :sessionId
          AND is_directory = 0
          AND is_excluded = 0
          AND fingerprint_status = :status
        """
    )
    suspend fun countFingerprintsByStatus(sessionId: String, status: String): Int

    @Query(
        """
        SELECT COALESCE(SUM(hashed_bytes_read), 0) FROM scanned_documents
        WHERE scan_session_id = :sessionId
          AND is_directory = 0
          AND is_excluded = 0
          AND fingerprint_status = 'COMPUTED'
          AND hashed_bytes_read IS NOT NULL
        """
    )
    suspend fun sumHashedBytesComputedForSession(sessionId: String): Long

    @Query("SELECT DISTINCT backup_folder_id FROM scanned_documents WHERE scan_session_id = :sessionId")
    suspend fun getDistinctFolderIdsForSession(sessionId: String): List<String>

    @Query(
        """
        SELECT COUNT(*) > 0 FROM scanned_documents
        WHERE scan_session_id = :sessionId
          AND backup_folder_id = :folderId
          AND is_directory = 1
          AND relative_path = ''
        """
    )
    suspend fun wasFolderScannedInSession(sessionId: String, folderId: String): Boolean

    @Query(
        """
        SELECT COUNT(*) FROM scanned_documents
        WHERE scan_session_id = :sessionId
          AND backup_folder_id = :folderId
          AND is_directory = 0
          AND is_excluded = 0
          AND fingerprint_status = :status
        """
    )
    suspend fun countFingerprintsByStatusForFolder(sessionId: String, folderId: String, status: String): Int

    @Query(
        """
        SELECT * FROM scanned_documents
        WHERE scan_session_id = :sessionId
          AND backup_folder_id = :folderId
          AND is_directory = 0
          AND is_excluded = 0
        ORDER BY relative_path ASC
        """
    )
    suspend fun getIncludedFilesForFolderInSession(sessionId: String, folderId: String): List<ScannedDocumentEntity>

    @Query("DELETE FROM scanned_documents WHERE scan_session_id = :sessionId")
    suspend fun deleteDocumentsBySession(sessionId: String): Int

    @Query("DELETE FROM scanned_documents WHERE scan_session_id NOT IN (:keepSessionIds)")
    suspend fun deleteDocumentsNotInSessions(keepSessionIds: List<String>): Int

    @Query("DELETE FROM scanned_documents")
    suspend fun clearAllDocuments(): Int
}
