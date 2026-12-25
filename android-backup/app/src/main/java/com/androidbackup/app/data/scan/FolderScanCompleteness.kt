package com.androidbackup.app.data.scan

/**
 * Motivo deterministico dello stato di completezza dell'inventario locale di una singola cartella
 * all'interno di una sessione di scansione (Fase 2A.1).
 *
 * Ordine di precedenza vincolante:
 * 1. [SESSION_NOT_FOUND]
 * 2. [SESSION_NOT_FINALIZED]
 * 3. [FOLDER_NOT_SCANNED_IN_SESSION]
 * 4. [PERMISSION_REVOKED_DURING_SESSION]
 * 5. [PENDING_DIRECTORIES_REMAINING]
 * 6. [DISCOVERY_ERRORS_PRESENT]
 * 7. [COMPLETE]
 */
enum class FolderScanCompletenessReason {
    SESSION_NOT_FOUND,
    SESSION_NOT_FINALIZED,
    FOLDER_NOT_SCANNED_IN_SESSION,
    PERMISSION_REVOKED_DURING_SESSION,
    PENDING_DIRECTORIES_REMAINING,
    DISCOVERY_ERRORS_PRESENT,
    COMPLETE
}

/**
 * Valutazione deterministica dell'affidabilità dell'inventario locale per una coppia (sessione, cartella).
 *
 * Tutti i contatori diagnostici sono calcolati quando la sessione esiste, indipendentemente dal
 * motivo restituito secondo l'ordine di precedenza di [FolderScanCompletenessReason].
 */
data class FolderScanCompleteness(
    val sessionId: String,
    val folderId: String,
    val wasScannedInSession: Boolean,
    val pendingDirectoryCount: Int,
    val discoveryErrorCount: Int,
    val permissionRevokedErrorCount: Int,
    val fingerprintingFailedCount: Int,
    val unsupportedFileCount: Int,
    val reason: FolderScanCompletenessReason
) {
    /**
     * Vero esclusivamente se la sessione rispetta tutte le condizioni di inventario affidabile per la cartella.
     */
    val isReliableInventory: Boolean
        get() = reason == FolderScanCompletenessReason.COMPLETE

    /**
     * Vero esclusivamente se questa sessione può essere usata come base attendibile
     * per classificare eventuali file remoti della cartella come MISSING_LOCALLY.
     */
    val canClassifyMissingLocally: Boolean
        get() = isReliableInventory

    /**
     * Indica la presenza di errori di fingerprinting o file non supportati a livello di singolo file.
     * Tali errori non invalidano automaticamente l'inventario Discovery dell'intera cartella,
     * ma i singoli file coinvolti non sono verificati.
     */
    val hasPerFileFingerprintIssues: Boolean
        get() = fingerprintingFailedCount > 0 || unsupportedFileCount > 0
}
