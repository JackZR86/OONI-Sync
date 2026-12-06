package com.androidbackup.app.data.drive

/**
 * Metadati essenziali di una cartella restituiti da Google Drive API v3.
 */
data class DriveFolderMetadata(
    val id: String,
    val name: String,
    val mimeType: String,
    val trashed: Boolean,
    val createdTime: String? = null,
    val modifiedTime: String? = null,
    val webViewLink: String? = null,
    val appProperties: Map<String, String> = emptyMap()
)

/**
 * Eccezioni tipizzate del client di gestione cartelle Google Drive.
 * Nessun access token, URL grezzo o header sensibile è incluso nei messaggi.
 */
sealed class DriveFolderException(
    message: String,
    cause: Throwable? = null
) : Exception(message, cause) {

    class Unauthorized(
        message: String = "Token Google Drive non valido o revocato (HTTP 401)."
    ) : DriveFolderException(message)

    class Forbidden(
        message: String = "Accesso alla cartella Google Drive negato (HTTP 403)."
    ) : DriveFolderException(message)

    class HttpError(
        val statusCode: Int,
        message: String
    ) : DriveFolderException(message)

    class IncompleteSearchError(
        message: String = "La ricerca cartella su Google Drive è risultata incompleta o interrotta."
    ) : DriveFolderException(message)

    class MalformedResponse(
        message: String = "Risposta JSON non valida o metadati cartella insufficienti da Google Drive.",
        cause: Throwable? = null
    ) : DriveFolderException(message, cause)

    class Timeout(
        message: String = "Timeout di connessione durante l'operazione sulla cartella Google Drive.",
        cause: Throwable? = null
    ) : DriveFolderException(message, cause)

    class NetworkError(
        message: String = "Errore di rete durante l'operazione sulla cartella Google Drive.",
        cause: Throwable? = null
    ) : DriveFolderException(message, cause)
}

/**
 * Stato della cartella radice OONI-Sync esposto in memoria (StateFlow).
 */
sealed interface DriveRootFolderState {
    /** Stato iniziale prima della verifica o dopo riavvio del processo. */
    data object NotChecked : DriveRootFolderState

    /** Ricerca cartella in corso su Google Drive. */
    data object Checking : DriveRootFolderState

    /** Creazione cartella in corso su Google Drive. */
    data object Creating : DriveRootFolderState

    /** Cartella radice trovata e attiva. */
    data class Ready(val folder: DriveFolderMetadata) : DriveRootFolderState

    /** Cartella radice creata ex-novo e confermata. */
    data class Created(val folder: DriveFolderMetadata) : DriveRootFolderState

    /** Cartella radice presente nel Cestino di Google Drive. */
    data class InTrash(val folder: DriveFolderMetadata) : DriveRootFolderState

    /** Rilevate più cartelle col marcatore ooniSyncRole=backup-root-v1. */
    data class Conflict(val folders: List<DriveFolderMetadata>) : DriveRootFolderState

    /** Esito creazione incerto e riconciliazione non confermata. */
    data class UncertainCreation(val reason: String) : DriveRootFolderState

    /** Autenticazione scaduta o intervento utente necessario. */
    data class RequiresVerification(val reason: String) : DriveRootFolderState

    /** Errore di rete o HTTP durante l'operazione. */
    data class Error(val message: String) : DriveRootFolderState
}
