package com.androidbackup.app.data.repository

import com.androidbackup.app.data.drive.DriveAuthGateway
import com.androidbackup.app.data.drive.DriveFolderClient
import com.androidbackup.app.data.drive.DriveFolderException
import com.androidbackup.app.data.drive.DriveFolderMetadata
import com.androidbackup.app.data.drive.DriveGatewayAuthResult
import com.androidbackup.app.data.drive.DriveGatewayRevokeResult
import com.androidbackup.app.data.drive.DriveIdentityClient
import com.androidbackup.app.data.drive.DriveIdentityException
import com.androidbackup.app.data.drive.DriveRootFolderState
import com.androidbackup.app.data.drive.HttpDriveFolderClient
import com.androidbackup.app.data.local.dao.LinkedDriveAccountDao
import com.androidbackup.app.data.local.entity.LinkedDriveAccountEntity
import com.androidbackup.app.data.model.DebugSilentTokenCheckOutcome
import com.androidbackup.app.data.model.DriveAuthFlowPurpose
import com.androidbackup.app.data.model.DriveDisconnectOutcome
import com.androidbackup.app.data.model.DriveOAuthConstants
import com.androidbackup.app.data.model.DriveSessionAuthState
import com.androidbackup.app.data.model.DriveStorageQuota
import com.androidbackup.app.data.model.DriveUserIdentity
import com.androidbackup.app.data.model.LinkedDriveAccount
import com.androidbackup.app.data.model.PendingDriveAuthRequest
import com.androidbackup.app.data.model.PersistedDriveCheckOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Esito di uno step interattivo di collegamento, ri-verifica o cambio account Google Drive.
 */
sealed interface DriveAuthStepOutcome {
    data class Completed(
        val account: LinkedDriveAccount,
        val replacedExisting: Boolean
    ) : DriveAuthStepOutcome

    data class NeedsResolution(
        val intentSender: android.content.IntentSender,
        val pendingRequest: PendingDriveAuthRequest
    ) : DriveAuthStepOutcome

    data class Cancelled(val message: String) : DriveAuthStepOutcome

    data class Failed(
        val reason: String,
        val requiresReauth: Boolean
    ) : DriveAuthStepOutcome

    data object BusyRejected : DriveAuthStepOutcome
}

/**
 * Repository responsabile dell'associazione locale dell'account Google Drive,
 * della verifica dell'identità (`drive/v3/about`), del cambio account atomico, della revoca e della cartella radice OONI-Sync.
 */
class DriveAccountRepository(
    private val linkedDriveAccountDao: LinkedDriveAccountDao,
    private val authGateway: DriveAuthGateway,
    private val identityClient: DriveIdentityClient,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val folderClient: DriveFolderClient = HttpDriveFolderClient(),
    private val nowProvider: () -> Long = { System.currentTimeMillis() }
) {
    private sealed interface RuntimeAuthOverlay {
        data object UnverifiedInSession : RuntimeAuthOverlay
        data class InProgress(val purpose: DriveAuthFlowPurpose) : RuntimeAuthOverlay
        data object Disconnecting : RuntimeAuthOverlay
        data class VerifiedInSession(val permissionId: String, val verifiedAt: Long) : RuntimeAuthOverlay
        data class ReauthRequired(val permissionId: String?, val reason: String) : RuntimeAuthOverlay
        data class LastVerificationFailed(val permissionId: String?, val reason: String) : RuntimeAuthOverlay
    }

    private val operationMutex = Mutex()
    private val _runtimeOverlay = MutableStateFlow<RuntimeAuthOverlay>(RuntimeAuthOverlay.UnverifiedInSession)
    private var previousOverlayBeforeBusy: RuntimeAuthOverlay = RuntimeAuthOverlay.UnverifiedInSession

    private val _storageQuota = MutableStateFlow<DriveStorageQuota?>(null)
    val storageQuotaFlow: StateFlow<DriveStorageQuota?> = _storageQuota.asStateFlow()

    private val _rootFolderState = MutableStateFlow<DriveRootFolderState>(DriveRootFolderState.NotChecked)
    val rootFolderStateFlow: StateFlow<DriveRootFolderState> = _rootFolderState.asStateFlow()

    val linkedAccountFlow: Flow<LinkedDriveAccount?> = linkedDriveAccountDao
        .observeAccount()
        .flowOn(ioDispatcher)
        .let { flow ->
            kotlinx.coroutines.flow.flow {
                flow.collect { entity -> emit(entity?.toDomainModel()) }
            }
        }

    /**
     * Osserva in modo reattivo la combinazione tra record persistito Room e stato runtime nella sessione corrente.
     * Dopo ogni riavvio, finché non viene eseguita una verifica positiva nella sessione, emette sempre
     * [DriveSessionAuthState.LinkedUnverifiedInSession] se esiste un account in Room.
     */
    fun observeSessionAuthState(): Flow<DriveSessionAuthState> {
        return combine(
            linkedDriveAccountDao.observeAccount(),
            _runtimeOverlay
        ) { entity, overlay ->
            val account = entity?.toDomainModel()
            mapToSessionState(account, overlay)
        }.flowOn(ioDispatcher)
    }

    private fun mapToSessionState(
        account: LinkedDriveAccount?,
        overlay: RuntimeAuthOverlay
    ): DriveSessionAuthState {
        return when (overlay) {
            RuntimeAuthOverlay.UnverifiedInSession -> {
                if (account == null) DriveSessionAuthState.NotLinked
                else DriveSessionAuthState.LinkedUnverifiedInSession(account)
            }

            is RuntimeAuthOverlay.InProgress -> {
                DriveSessionAuthState.InProgress(overlay.purpose, account)
            }

            RuntimeAuthOverlay.Disconnecting -> {
                if (account == null) DriveSessionAuthState.NotLinked
                else DriveSessionAuthState.Disconnecting(account)
            }

            is RuntimeAuthOverlay.VerifiedInSession -> {
                when {
                    account == null -> DriveSessionAuthState.NotLinked
                    account.permissionId == overlay.permissionId ->
                        DriveSessionAuthState.VerifiedInSession(account, overlay.verifiedAt)
                    else -> DriveSessionAuthState.LinkedUnverifiedInSession(account)
                }
            }

            is RuntimeAuthOverlay.ReauthRequired -> {
                when {
                    account == null -> DriveSessionAuthState.NotLinked
                    overlay.permissionId == null || account.permissionId == overlay.permissionId ->
                        DriveSessionAuthState.ReauthRequired(account, overlay.reason)
                    else -> DriveSessionAuthState.LinkedUnverifiedInSession(account)
                }
            }

            is RuntimeAuthOverlay.LastVerificationFailed -> {
                when {
                    account == null -> DriveSessionAuthState.NotLinked
                    overlay.permissionId == null || account.permissionId == overlay.permissionId ->
                        DriveSessionAuthState.LastVerificationFailed(account, overlay.reason)
                    else -> DriveSessionAuthState.LinkedUnverifiedInSession(account)
                }
            }
        }
    }

    private fun isBusyOverlay(overlay: RuntimeAuthOverlay): Boolean {
        return overlay is RuntimeAuthOverlay.InProgress || overlay is RuntimeAuthOverlay.Disconnecting
    }

    private fun enterInProgress(purpose: DriveAuthFlowPurpose) {
        val current = _runtimeOverlay.value
        if (!isBusyOverlay(current)) {
            previousOverlayBeforeBusy = current
        }
        _runtimeOverlay.value = RuntimeAuthOverlay.InProgress(purpose)
    }

    private fun enterDisconnecting() {
        val current = _runtimeOverlay.value
        if (!isBusyOverlay(current)) {
            previousOverlayBeforeBusy = current
        }
        _runtimeOverlay.value = RuntimeAuthOverlay.Disconnecting
    }

    private suspend fun safeGetAccountForRestoreLocked(fallback: LinkedDriveAccount?): LinkedDriveAccount? {
        return try {
            linkedDriveAccountDao.getAccount()?.toDomainModel()
        } catch (_: Exception) {
            fallback
        }
    }

    private fun restoreNonBusyOverlay(fallbackAccount: LinkedDriveAccount?) {
        val prev = previousOverlayBeforeBusy
        _runtimeOverlay.value = when {
            isBusyOverlay(prev) -> RuntimeAuthOverlay.UnverifiedInSession
            fallbackAccount == null -> RuntimeAuthOverlay.UnverifiedInSession
            else -> prev
        }
    }

    fun extractAuthorizationResult(data: android.content.Intent?): DriveGatewayAuthResult {
        return authGateway.extractAuthorizationResultFromIntent(data)
    }

    /**
     * Avvia un flusso interattivo di collegamento, ri-verifica o cambio account.
     * Restituisce [DriveAuthStepOutcome.BusyRejected] se un altro flusso è già attivo
     * (incluso mentre è aperta la PendingIntent).
     */
    suspend fun beginInteractiveAuthorization(
        purpose: DriveAuthFlowPurpose
    ): DriveAuthStepOutcome = withContext(ioDispatcher) {
        operationMutex.withLock {
            if (isBusyOverlay(_runtimeOverlay.value)) {
                return@withContext DriveAuthStepOutcome.BusyRejected
            }

            val existing = linkedDriveAccountDao.getAccount()?.toDomainModel()
            when (purpose) {
                DriveAuthFlowPurpose.INITIAL_LINK -> {
                    if (existing != null) {
                        return@withContext DriveAuthStepOutcome.Failed(
                            reason = "Esiste già un account Google Drive collegato. Usa 'Cambia account' o 'Disconnetti'.",
                            requiresReauth = false
                        )
                    }
                }

                DriveAuthFlowPurpose.REVERIFY, DriveAuthFlowPurpose.SWITCH_ACCOUNT -> {
                    if (existing == null) {
                        return@withContext DriveAuthStepOutcome.Failed(
                            reason = "Nessun account Google Drive associato da verificare o sostituire.",
                            requiresReauth = false
                        )
                    }
                }
            }

            val pendingRequest = PendingDriveAuthRequest(
                purpose = purpose,
                expectedPermissionId = existing?.permissionId,
                targetEmail = if (purpose == DriveAuthFlowPurpose.REVERIFY) existing?.emailAddress else null,
                retryUsed = false
            )

            enterInProgress(purpose)

            var restoreOnCancellation = true
            try {
                val promptSelect = shouldPromptSelectAccount(purpose, pendingRequest.targetEmail)
                val gatewayResult = authGateway.authorizeInteractive(
                    targetEmail = pendingRequest.targetEmail,
                    promptSelectAccount = promptSelect
                )

                val outcome = completeWithGatewayResultLocked(
                    gatewayResult = gatewayResult,
                    request = pendingRequest,
                    existingAccount = existing
                )
                if (outcome is DriveAuthStepOutcome.NeedsResolution) {
                    restoreOnCancellation = false
                }
                outcome
            } catch (c: CancellationException) {
                if (restoreOnCancellation) {
                    withContext(NonCancellable) {
                        val currentAccount = safeGetAccountForRestoreLocked(existing)
                        restoreNonBusyOverlay(currentAccount)
                    }
                }
                throw c
            }
        }
    }

    /**
     * Completa il flusso al ritorno dell'ActivityResult dell'overlay Google.
     * Se `pendingRequest == null`, tratta il risultato come orfano senza scrivere in Room.
     */
    suspend fun completeAuthorizationFromIntent(
        resultCodeOk: Boolean,
        hasData: Boolean,
        pendingRequest: PendingDriveAuthRequest?,
        extractResult: () -> DriveGatewayAuthResult
    ): DriveAuthStepOutcome = withContext(ioDispatcher) {
        operationMutex.withLock {
            if (pendingRequest == null) {
                if (!isBusyOverlay(_runtimeOverlay.value)) {
                    // Nessun flusso pendente: risultato orfano ignorato senza scritture in Room
                    return@withContext DriveAuthStepOutcome.Cancelled(
                        "Risultato autorizzazione orfano ignorato."
                    )
                }
                val existing = linkedDriveAccountDao.getAccount()?.toDomainModel()
                restoreNonBusyOverlay(existing)
                return@withContext DriveAuthStepOutcome.Cancelled(
                    "Risultato autorizzazione privo di contesto operativo (orfano)."
                )
            }

            val existing = linkedDriveAccountDao.getAccount()?.toDomainModel()
            if (!hasData) {
                restoreNonBusyOverlay(existing)
                return@withContext if (!resultCodeOk) {
                    DriveAuthStepOutcome.Cancelled(
                        "Operazione Google Drive annullata dall'utente."
                    )
                } else {
                    DriveAuthStepOutcome.Failed(
                        reason = "Risultato autorizzazione anomalo: RESULT_OK senza Intent restituito da Google Play Services.",
                        requiresReauth = false
                    )
                }
            }

            // Assicura stato InProgress durante la verifica network about.get
            enterInProgress(pendingRequest.purpose)

            var restoreOnCancellation = true
            try {
                val extracted = extractResult()
                val outcome = completeWithGatewayResultLocked(
                    gatewayResult = extracted,
                    request = pendingRequest,
                    existingAccount = existing
                )
                if (outcome is DriveAuthStepOutcome.NeedsResolution) {
                    restoreOnCancellation = false
                }
                outcome
            } catch (c: CancellationException) {
                if (restoreOnCancellation) {
                    withContext(NonCancellable) {
                        val currentAccount = safeGetAccountForRestoreLocked(existing)
                        restoreNonBusyOverlay(currentAccount)
                    }
                }
                throw c
            }
        }
    }

    /**
     * Ripristina lo stato non bloccato in caso di fallimento di lancio della PendingIntent lato UI.
     */
    suspend fun cancelPendingFlowAfterLaunchFailure(reason: String) = withContext(ioDispatcher) {
        operationMutex.withLock {
            val existing = linkedDriveAccountDao.getAccount()?.toDomainModel()
            restoreNonBusyOverlay(existing)
            if (existing != null) {
                linkedDriveAccountDao.updateVerificationOutcome(
                    outcome = PersistedDriveCheckOutcome.LAST_CHECK_FAILED.name,
                    attemptAt = nowProvider(),
                    errorMessage = reason
                )
            }
        }
    }

    private suspend fun completeWithGatewayResultLocked(
        gatewayResult: DriveGatewayAuthResult,
        request: PendingDriveAuthRequest,
        existingAccount: LinkedDriveAccount?
    ): DriveAuthStepOutcome {
        when (gatewayResult) {
            is DriveGatewayAuthResult.NeedsUserInteraction -> {
                // Mantiene InProgress mentre la PendingIntent è aperta
                return DriveAuthStepOutcome.NeedsResolution(
                    intentSender = gatewayResult.intentSender,
                    pendingRequest = request
                )
            }

            DriveGatewayAuthResult.Cancelled -> {
                restoreNonBusyOverlay(existingAccount)
                return DriveAuthStepOutcome.Cancelled("Autorizzazione Google Drive annullata dall'utente.")
            }

            is DriveGatewayAuthResult.Failed -> {
                return handleAuthFailureLocked(
                    request = request,
                    existingAccount = existingAccount,
                    reason = gatewayResult.message,
                    requiresReauth = gatewayResult.requiresUserInteraction
                )
            }

            is DriveGatewayAuthResult.Authorized -> {
                if (!gatewayResult.grantedScopes.contains(DriveOAuthConstants.DRIVE_FILE_SCOPE)) {
                    return handleAuthFailureLocked(
                        request = request,
                        existingAccount = existingAccount,
                        reason = "Permesso Google Drive (drive.file) non concesso.",
                        requiresReauth = true
                    )
                }

                return verifyIdentityAndHandle401Locked(
                    accessToken = gatewayResult.accessToken,
                    request = request,
                    existingAccount = existingAccount
                )
            }
        }
    }

    private suspend fun verifyIdentityAndHandle401Locked(
        accessToken: String,
        request: PendingDriveAuthRequest,
        existingAccount: LinkedDriveAccount?
    ): DriveAuthStepOutcome {
        return try {
            val identity = identityClient.fetchUserIdentity(accessToken)
            applyVerifiedIdentityLocked(identity, request, existingAccount)
        } catch (e: CancellationException) {
            throw e
        } catch (e: DriveIdentityException.Unauthorized) {
            if (request.retryUsed) {
                return handleAuthFailureLocked(
                    request = request,
                    existingAccount = existingAccount,
                    reason = "Token rifiutato da Google Drive (HTTP 401) anche dopo il rinnovo.",
                    requiresReauth = true
                )
            }

            // Singolo retry dopo clearToken() conservando esattamente lo scopo e l'identità attesa originali
            authGateway.clearToken(accessToken)
            val retryRequest = request.copy(retryUsed = true)
            val promptSelect = shouldPromptSelectAccount(retryRequest.purpose, retryRequest.targetEmail)
            val retryGatewayResult = authGateway.authorizeInteractive(
                targetEmail = retryRequest.targetEmail,
                promptSelectAccount = promptSelect
            )

            when (retryGatewayResult) {
                is DriveGatewayAuthResult.NeedsUserInteraction -> {
                    DriveAuthStepOutcome.NeedsResolution(
                        intentSender = retryGatewayResult.intentSender,
                        pendingRequest = retryRequest
                    )
                }

                DriveGatewayAuthResult.Cancelled -> {
                    restoreNonBusyOverlay(existingAccount)
                    DriveAuthStepOutcome.Cancelled("Autorizzazione annullata durante il rinnovo.")
                }

                is DriveGatewayAuthResult.Failed -> {
                    handleAuthFailureLocked(
                        request = retryRequest,
                        existingAccount = existingAccount,
                        reason = retryGatewayResult.message,
                        requiresReauth = true
                    )
                }

                is DriveGatewayAuthResult.Authorized -> {
                    if (!retryGatewayResult.grantedScopes.contains(DriveOAuthConstants.DRIVE_FILE_SCOPE)) {
                        return handleAuthFailureLocked(
                            request = retryRequest,
                            existingAccount = existingAccount,
                            reason = "Permesso Google Drive (drive.file) non concesso dopo il rinnovo.",
                            requiresReauth = true
                        )
                    }
                    try {
                        val retriedIdentity = identityClient.fetchUserIdentity(retryGatewayResult.accessToken)
                        applyVerifiedIdentityLocked(retriedIdentity, retryRequest, existingAccount)
                    } catch (c: CancellationException) {
                        throw c
                    } catch (err: DriveIdentityException.Unauthorized) {
                        handleAuthFailureLocked(
                            request = retryRequest,
                            existingAccount = existingAccount,
                            reason = "Token rifiutato da Google Drive (HTTP 401) anche dopo il rinnovo.",
                            requiresReauth = true
                        )
                    } catch (err: DriveIdentityException) {
                        handleAuthFailureLocked(
                            request = retryRequest,
                            existingAccount = existingAccount,
                            reason = err.message ?: "Errore nella verifica identità Google Drive.",
                            requiresReauth = false
                        )
                    }
                }
            }
        } catch (e: DriveIdentityException) {
            handleAuthFailureLocked(
                request = request,
                existingAccount = existingAccount,
                reason = e.message ?: "Errore durante la verifica dell'account Google Drive.",
                requiresReauth = false
            )
        }
    }

    private suspend fun applyVerifiedIdentityLocked(
        identity: DriveUserIdentity,
        request: PendingDriveAuthRequest,
        existingAccount: LinkedDriveAccount?
    ): DriveAuthStepOutcome {
        val now = nowProvider()

        return when (request.purpose) {
            DriveAuthFlowPurpose.INITIAL_LINK -> {
                val newAccount = LinkedDriveAccount(
                    permissionId = identity.permissionId,
                    emailAddress = identity.emailAddress,
                    displayName = identity.displayName,
                    grantedScope = DriveOAuthConstants.DRIVE_FILE_SCOPE,
                    linkedAt = now,
                    lastVerifiedAt = now,
                    lastPersistedOutcome = PersistedDriveCheckOutcome.LAST_CHECK_SUCCEEDED,
                    lastVerificationAttemptAt = now,
                    lastErrorMessage = null
                )
                linkedDriveAccountDao.replaceAccount(LinkedDriveAccountEntity.fromDomainModel(newAccount))
                _runtimeOverlay.value = RuntimeAuthOverlay.VerifiedInSession(identity.permissionId, now)
                DriveAuthStepOutcome.Completed(account = newAccount, replacedExisting = false)
            }

            DriveAuthFlowPurpose.REVERIFY -> {
                val expectedId = request.expectedPermissionId ?: existingAccount?.permissionId
                if (expectedId != null && expectedId != identity.permissionId) {
                    val mismatchReason =
                        "L'account autorizzato non corrisponde all'account Google Drive collegato. Usa 'Cambia account' per sostituirlo."
                    return handleAuthFailureLocked(
                        request = request,
                        existingAccount = existingAccount,
                        reason = mismatchReason,
                        requiresReauth = false
                    )
                }

                val updatedAccount = LinkedDriveAccount(
                    permissionId = identity.permissionId,
                    emailAddress = identity.emailAddress ?: existingAccount?.emailAddress,
                    displayName = identity.displayName ?: existingAccount?.displayName,
                    grantedScope = DriveOAuthConstants.DRIVE_FILE_SCOPE,
                    linkedAt = existingAccount?.linkedAt ?: now,
                    lastVerifiedAt = now,
                    lastPersistedOutcome = PersistedDriveCheckOutcome.LAST_CHECK_SUCCEEDED,
                    lastVerificationAttemptAt = now,
                    lastErrorMessage = null
                )
                linkedDriveAccountDao.upsertAccount(LinkedDriveAccountEntity.fromDomainModel(updatedAccount))
                _runtimeOverlay.value = RuntimeAuthOverlay.VerifiedInSession(identity.permissionId, now)
                DriveAuthStepOutcome.Completed(account = updatedAccount, replacedExisting = false)
            }

            DriveAuthFlowPurpose.SWITCH_ACCOUNT -> {
                val sameAccount = existingAccount != null && existingAccount.permissionId == identity.permissionId
                val savedAccount = LinkedDriveAccount(
                    permissionId = identity.permissionId,
                    emailAddress = identity.emailAddress,
                    displayName = identity.displayName,
                    grantedScope = DriveOAuthConstants.DRIVE_FILE_SCOPE,
                    linkedAt = if (sameAccount) existingAccount!!.linkedAt else now,
                    lastVerifiedAt = now,
                    lastPersistedOutcome = PersistedDriveCheckOutcome.LAST_CHECK_SUCCEEDED,
                    lastVerificationAttemptAt = now,
                    lastErrorMessage = null
                )
                if (sameAccount) {
                    linkedDriveAccountDao.upsertAccount(LinkedDriveAccountEntity.fromDomainModel(savedAccount))
                } else {
                    linkedDriveAccountDao.replaceAccount(LinkedDriveAccountEntity.fromDomainModel(savedAccount))
                    _rootFolderState.value = DriveRootFolderState.NotChecked
                }
                _runtimeOverlay.value = RuntimeAuthOverlay.VerifiedInSession(identity.permissionId, now)
                _storageQuota.value = identity.storageQuota
                DriveAuthStepOutcome.Completed(account = savedAccount, replacedExisting = !sameAccount)
            }
        }.also { outcome ->
            if (outcome is DriveAuthStepOutcome.Completed) {
                _storageQuota.value = identity.storageQuota
            }
        }
    }

    private suspend fun handleAuthFailureLocked(
        request: PendingDriveAuthRequest,
        existingAccount: LinkedDriveAccount?,
        reason: String,
        requiresReauth: Boolean
    ): DriveAuthStepOutcome {
        val now = nowProvider()

        when (request.purpose) {
            DriveAuthFlowPurpose.INITIAL_LINK -> {
                _runtimeOverlay.value = RuntimeAuthOverlay.UnverifiedInSession
                _storageQuota.value = null
                _rootFolderState.value = DriveRootFolderState.NotChecked
            }

            DriveAuthFlowPurpose.SWITCH_ACCOUNT -> {
                // In caso di fallimento durante il cambio account, l'associazione e la quota precedenti restano intatte
                restoreNonBusyOverlay(existingAccount)
                if (existingAccount == null) {
                    _storageQuota.value = null
                }
            }

            DriveAuthFlowPurpose.REVERIFY -> {
                if (existingAccount != null) {
                    val outcome = if (requiresReauth) {
                        PersistedDriveCheckOutcome.REAUTH_REQUIRED
                    } else {
                        PersistedDriveCheckOutcome.LAST_CHECK_FAILED
                    }
                    linkedDriveAccountDao.updateVerificationOutcome(
                        outcome = outcome.name,
                        attemptAt = now,
                        errorMessage = reason
                    )
                    _runtimeOverlay.value = if (requiresReauth) {
                        RuntimeAuthOverlay.ReauthRequired(existingAccount.permissionId, reason)
                    } else {
                        RuntimeAuthOverlay.LastVerificationFailed(existingAccount.permissionId, reason)
                    }
                } else {
                    _runtimeOverlay.value = RuntimeAuthOverlay.UnverifiedInSession
                    _storageQuota.value = null
                }
            }
        }

        return DriveAuthStepOutcome.Failed(reason = reason, requiresReauth = requiresReauth)
    }

    /**
     * Recupero token e verifica silenziosa tramite Application Context (nessuna Activity, nessuna UI).
     * Utilizzabile nelle build debug per verificare la predisposizione ai futuri Worker in background.
     */
    suspend fun runSilentTokenCheckNoUi(): DebugSilentTokenCheckOutcome = withContext(ioDispatcher) {
        operationMutex.withLock {
            if (isBusyOverlay(_runtimeOverlay.value)) {
                return@withContext DebugSilentTokenCheckOutcome.Failed(
                    "Un'operazione di autorizzazione è già in corso."
                )
            }

            val account = linkedDriveAccountDao.getAccount()?.toDomainModel()
                ?: return@withContext DebugSilentTokenCheckOutcome.Failed(
                    "Nessun account Google Drive associato."
                )

            val now = nowProvider()
            val firstResult = authGateway.authorizeSilentNoUi(account.emailAddress)

            when (firstResult) {
                is DriveGatewayAuthResult.NeedsUserInteraction, DriveGatewayAuthResult.Cancelled -> {
                    val msg = "Intervento utente richiesto: impossibile ottenere il token senza UI."
                    markSilentReauthRequiredLocked(account, now, msg)
                    DebugSilentTokenCheckOutcome.InteractionRequired(msg)
                }

                is DriveGatewayAuthResult.Failed -> {
                    if (firstResult.requiresUserInteraction) {
                        markSilentReauthRequiredLocked(account, now, firstResult.message)
                        DebugSilentTokenCheckOutcome.InteractionRequired(
                            "${firstResult.message} (Un futuro Worker rinvierebbe l'esecuzione automatica.)"
                        )
                    } else {
                        linkedDriveAccountDao.updateVerificationOutcome(
                            outcome = PersistedDriveCheckOutcome.LAST_CHECK_FAILED.name,
                            attemptAt = now,
                            errorMessage = firstResult.message
                        )
                        _runtimeOverlay.value =
                            RuntimeAuthOverlay.LastVerificationFailed(account.permissionId, firstResult.message)
                        DebugSilentTokenCheckOutcome.Failed(firstResult.message)
                    }
                }

                is DriveGatewayAuthResult.Authorized -> {
                    if (!firstResult.grantedScopes.contains(DriveOAuthConstants.DRIVE_FILE_SCOPE)) {
                        val msg = "Scope drive.file non presente nel token silenzioso: richiesto intervento utente."
                        markSilentReauthRequiredLocked(account, now, msg)
                        return@withContext DebugSilentTokenCheckOutcome.InteractionRequired(msg)
                    }

                    verifySilentIdentityWithSingle401RetryLocked(
                        account = account,
                        token = firstResult.accessToken,
                        retryUsed = false
                    )
                }
            }
        }
    }

    private suspend fun verifySilentIdentityWithSingle401RetryLocked(
        account: LinkedDriveAccount,
        token: String,
        retryUsed: Boolean
    ): DebugSilentTokenCheckOutcome {
        val now = nowProvider()
        return try {
            val identity = identityClient.fetchUserIdentity(token)
            if (identity.permissionId != account.permissionId) {
                val msg = "Mismatch identità nel test silenzioso: l'account rilevato non coincide con quello collegato."
                linkedDriveAccountDao.updateVerificationOutcome(
                    outcome = PersistedDriveCheckOutcome.LAST_CHECK_FAILED.name,
                    attemptAt = now,
                    errorMessage = msg
                )
                _runtimeOverlay.value = RuntimeAuthOverlay.LastVerificationFailed(account.permissionId, msg)
                return DebugSilentTokenCheckOutcome.Failed(msg)
            }

            val updated = account.copy(
                emailAddress = identity.emailAddress ?: account.emailAddress,
                displayName = identity.displayName ?: account.displayName,
                lastVerifiedAt = now,
                lastPersistedOutcome = PersistedDriveCheckOutcome.LAST_CHECK_SUCCEEDED,
                lastVerificationAttemptAt = now,
                lastErrorMessage = null
            )
            linkedDriveAccountDao.upsertAccount(LinkedDriveAccountEntity.fromDomainModel(updated))
            _runtimeOverlay.value = RuntimeAuthOverlay.VerifiedInSession(updated.permissionId, now)
            _storageQuota.value = identity.storageQuota
            DebugSilentTokenCheckOutcome.Success(
                "Token silenzioso ottenuto tramite Application Context (senza UI) e identità Drive verificata."
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: DriveIdentityException.Unauthorized) {
            if (retryUsed) {
                val msg = "Token silenzioso rifiutato (HTTP 401) anche dopo clearToken: rinnovo interattivo necessario."
                markSilentReauthRequiredLocked(account, now, msg)
                return DebugSilentTokenCheckOutcome.InteractionRequired(msg)
            }

            authGateway.clearToken(token)
            when (val retryResult = authGateway.authorizeSilentNoUi(account.emailAddress)) {
                is DriveGatewayAuthResult.Authorized -> {
                    if (!retryResult.grantedScopes.contains(DriveOAuthConstants.DRIVE_FILE_SCOPE)) {
                        val msg = "Scope drive.file non concesso dopo clearToken."
                        markSilentReauthRequiredLocked(account, now, msg)
                        DebugSilentTokenCheckOutcome.InteractionRequired(msg)
                    } else {
                        verifySilentIdentityWithSingle401RetryLocked(
                            account = account,
                            token = retryResult.accessToken,
                            retryUsed = true
                        )
                    }
                }

                is DriveGatewayAuthResult.Failed -> {
                    if (retryResult.requiresUserInteraction) {
                        markSilentReauthRequiredLocked(account, now, retryResult.message)
                        DebugSilentTokenCheckOutcome.InteractionRequired(retryResult.message)
                    } else {
                        linkedDriveAccountDao.updateVerificationOutcome(
                            outcome = PersistedDriveCheckOutcome.LAST_CHECK_FAILED.name,
                            attemptAt = now,
                            errorMessage = retryResult.message
                        )
                        _runtimeOverlay.value =
                            RuntimeAuthOverlay.LastVerificationFailed(account.permissionId, retryResult.message)
                        DebugSilentTokenCheckOutcome.Failed(retryResult.message)
                    }
                }

                is DriveGatewayAuthResult.NeedsUserInteraction, DriveGatewayAuthResult.Cancelled -> {
                    val msg = "Rinnovo interattivo necessario dopo 401: un Worker rinvierebbe l'operazione."
                    markSilentReauthRequiredLocked(account, now, msg)
                    DebugSilentTokenCheckOutcome.InteractionRequired(msg)
                }
            }
        } catch (e: DriveIdentityException) {
            val msg = e.message ?: "Errore HTTP/rete durante la verifica silenziosa."
            linkedDriveAccountDao.updateVerificationOutcome(
                outcome = PersistedDriveCheckOutcome.LAST_CHECK_FAILED.name,
                attemptAt = now,
                errorMessage = msg
            )
            _runtimeOverlay.value = RuntimeAuthOverlay.LastVerificationFailed(account.permissionId, msg)
            DebugSilentTokenCheckOutcome.Failed(msg)
        }
    }

    private suspend fun markSilentReauthRequiredLocked(
        account: LinkedDriveAccount,
        now: Long,
        reason: String
    ) {
        linkedDriveAccountDao.updateVerificationOutcome(
            outcome = PersistedDriveCheckOutcome.REAUTH_REQUIRED.name,
            attemptAt = now,
            errorMessage = reason
        )
        _runtimeOverlay.value = RuntimeAuthOverlay.ReauthRequired(account.permissionId, reason)
    }

    /**
     * Esegue la revoca remota esplicita tramite AuthorizationClient SOLO quando `emailAddress != null`.
     * Non cancella mai automaticamente la riga Room su errori diversi da [DriveGatewayRevokeResult.Succeeded].
     */
    suspend fun disconnectWithRemoteRevoke(): DriveDisconnectOutcome = withContext(ioDispatcher) {
        operationMutex.withLock {
            if (isBusyOverlay(_runtimeOverlay.value)) {
                return@withContext DriveDisconnectOutcome.RemoteRevokeFailed(
                    "Impossibile disconnettere mentre un'altra operazione è in corso."
                )
            }

            val existing = linkedDriveAccountDao.getAccount()?.toDomainModel()
                ?: return@withContext DriveDisconnectOutcome.RemoteRevokeSucceeded

            val email = existing.emailAddress?.takeIf { it.isNotBlank() }
                ?: return@withContext DriveDisconnectOutcome.RemoteRevokeFailed(
                    "Indirizzo email non disponibile: è consentito esclusivamente lo scollegamento locale esplicito."
                )

            enterDisconnecting()
            var remoteRevokeSucceeded = false
            try {
                when (val result = authGateway.revokeAccess(email)) {
                    DriveGatewayRevokeResult.Succeeded -> {
                        remoteRevokeSucceeded = true
                        _storageQuota.value = null
                        _rootFolderState.value = DriveRootFolderState.NotChecked
                        val localCleanupError = withContext(NonCancellable) {
                            try {
                                linkedDriveAccountDao.deleteAll()
                                _runtimeOverlay.value = RuntimeAuthOverlay.UnverifiedInSession
                                null
                            } catch (c: CancellationException) {
                                throw c
                            } catch (e: Exception) {
                                val detail = e.message?.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: ""
                                val cleanupMessage =
                                    "Revoca remota su Google riuscita, ma la rimozione locale dell'associazione è fallita$detail. Completa lo scollegamento locale."
                                val remaining = safeGetAccountForRestoreLocked(existing)
                                if (remaining != null) {
                                    try {
                                        linkedDriveAccountDao.updateVerificationOutcome(
                                            outcome = PersistedDriveCheckOutcome.REAUTH_REQUIRED.name,
                                            attemptAt = nowProvider(),
                                            errorMessage = cleanupMessage
                                        )
                                    } catch (c: CancellationException) {
                                        throw c
                                    } catch (_: Exception) {
                                        // Best-effort: l'errore di aggiornamento persistente non deve impedire il ripristino dello stato
                                    }
                                    _runtimeOverlay.value = RuntimeAuthOverlay.ReauthRequired(
                                        remaining.permissionId,
                                        cleanupMessage
                                    )
                                } else {
                                    _runtimeOverlay.value = RuntimeAuthOverlay.UnverifiedInSession
                                }
                                cleanupMessage
                            }
                        }
                        currentCoroutineContext().ensureActive()
                        if (localCleanupError == null) {
                            DriveDisconnectOutcome.RemoteRevokeSucceeded
                        } else {
                            DriveDisconnectOutcome.RemoteRevokeSucceededLocalCleanupFailed(localCleanupError)
                        }
                    }

                    is DriveGatewayRevokeResult.Failed -> {
                        // NON cancellare automaticamente la riga Room né la quota dell'account ancora collegato
                        restoreNonBusyOverlay(existing)
                        DriveDisconnectOutcome.RemoteRevokeFailed(result.message)
                    }
                }
            } catch (c: CancellationException) {
                withContext(NonCancellable) {
                    if (remoteRevokeSucceeded) {
                        _storageQuota.value = null
                        runCatching { linkedDriveAccountDao.deleteAll() }
                        val remaining = safeGetAccountForRestoreLocked(null)
                        if (remaining != null) {
                            val recoveryMessage = "Revoca completata su Google; scollega localmente l'account."
                            runCatching {
                                linkedDriveAccountDao.updateVerificationOutcome(
                                    outcome = PersistedDriveCheckOutcome.REAUTH_REQUIRED.name,
                                    attemptAt = nowProvider(),
                                    errorMessage = recoveryMessage
                                )
                            }
                            _runtimeOverlay.value = RuntimeAuthOverlay.ReauthRequired(
                                remaining.permissionId,
                                recoveryMessage
                            )
                        } else {
                            _runtimeOverlay.value = RuntimeAuthOverlay.UnverifiedInSession
                        }
                    } else {
                        val currentAccount = safeGetAccountForRestoreLocked(existing)
                        restoreNonBusyOverlay(currentAccount)
                    }
                }
                throw c
            }
        }
    }

    /**
     * Rimuove esclusivamente l'associazione locale in Room dopo conferma esplicita dell'utente.
     */
    suspend fun confirmLocalOnlyDisconnect(): DriveDisconnectOutcome = withContext(ioDispatcher) {
        operationMutex.withLock {
            if (isBusyOverlay(_runtimeOverlay.value)) {
                return@withContext DriveDisconnectOutcome.RemoteRevokeFailed(
                    "Impossibile scollegare mentre un'altra operazione è in corso."
                )
            }

            linkedDriveAccountDao.deleteAll()
            _runtimeOverlay.value = RuntimeAuthOverlay.UnverifiedInSession
            _storageQuota.value = null
            _rootFolderState.value = DriveRootFolderState.NotChecked
            DriveDisconnectOutcome.LocalUnlinkOnly
        }
    }

    /**
     * Esegue la ricerca o la creazione condizionale della cartella radice OONI-Sync su Google Drive.
     * Sincronizzato sotto [operationMutex] con budget unico per HTTP 401 e flag per esito POST incerto.
     */
    suspend fun ensureRootBackupFolder(): DriveRootFolderState = withContext(ioDispatcher) {
        operationMutex.withLock {
            val account = linkedDriveAccountDao.getAccount()?.toDomainModel()
            val overlay = _runtimeOverlay.value

            if (isBusyOverlay(overlay)) {
                val err = DriveRootFolderState.Error("Un'altra operazione di autenticazione o disconnessione è in corso.")
                _rootFolderState.value = err
                return@withContext err
            }

            if (account == null || overlay !is RuntimeAuthOverlay.VerifiedInSession || overlay.permissionId != account.permissionId) {
                val req = DriveRootFolderState.RequiresVerification("L'account Google Drive non è verificato nella sessione corrente.")
                _rootFolderState.value = req
                return@withContext req
            }

            var silentRenewsUsed = 0

            _rootFolderState.value = DriveRootFolderState.Checking

            try {
                // 1. Token silenzioso iniziale
                var tokenResult = authGateway.authorizeSilentNoUi(account.emailAddress)
                if (tokenResult is DriveGatewayAuthResult.NeedsUserInteraction ||
                    (tokenResult is DriveGatewayAuthResult.Failed && tokenResult.requiresUserInteraction)
                ) {
                    val msg = "Intervento utente richiesto per rinnovare l'autorizzazione Google Drive."
                    markSilentReauthRequiredLocked(account, nowProvider(), msg)
                    val req = DriveRootFolderState.RequiresVerification(msg)
                    _rootFolderState.value = req
                    return@withContext req
                }

                if (tokenResult !is DriveGatewayAuthResult.Authorized) {
                    val msg = (tokenResult as? DriveGatewayAuthResult.Failed)?.message ?: "Impossibile ottenere il token di accesso Google Drive."
                    val err = DriveRootFolderState.Error(msg)
                    _rootFolderState.value = err
                    return@withContext err
                }

                var activeToken = (tokenResult as DriveGatewayAuthResult.Authorized).accessToken
                if (!tokenResult.grantedScopes.contains(DriveOAuthConstants.DRIVE_FILE_SCOPE)) {
                    val msg = "Permesso Google Drive (drive.file) non concesso."
                    markSilentReauthRequiredLocked(account, nowProvider(), msg)
                    val req = DriveRootFolderState.RequiresVerification(msg)
                    _rootFolderState.value = req
                    return@withContext req
                }

                // 2. Verifica d'identità iniziale
                try {
                    val identity = identityClient.fetchUserIdentity(activeToken)
                    if (identity.permissionId != account.permissionId) {
                        val err = DriveRootFolderState.Error("Mismatch identità: l'account verificato non coincide con quello in Room.")
                        _rootFolderState.value = err
                        return@withContext err
                    }
                } catch (c: CancellationException) {
                    throw c
                } catch (_: DriveIdentityException.Unauthorized) {
                    if (silentRenewsUsed >= 1) {
                        val msg = "Token rifiutato (HTTP 401) dopo il rinnovo."
                        markSilentReauthRequiredLocked(account, nowProvider(), msg)
                        val req = DriveRootFolderState.RequiresVerification(msg)
                        _rootFolderState.value = req
                        return@withContext req
                    }
                    silentRenewsUsed++
                    authGateway.clearToken(activeToken)
                    val retryAuth = authGateway.authorizeSilentNoUi(account.emailAddress)
                    if (retryAuth !is DriveGatewayAuthResult.Authorized || !retryAuth.grantedScopes.contains(DriveOAuthConstants.DRIVE_FILE_SCOPE)) {
                        val msg = "Rinnovo silenzioso token non riuscito."
                        markSilentReauthRequiredLocked(account, nowProvider(), msg)
                        val req = DriveRootFolderState.RequiresVerification(msg)
                        _rootFolderState.value = req
                        return@withContext req
                    }
                    activeToken = retryAuth.accessToken
                    try {
                        val retryIdentity = identityClient.fetchUserIdentity(activeToken)
                        if (retryIdentity.permissionId != account.permissionId) {
                            val err = DriveRootFolderState.Error("Mismatch identità dopo rinnovo token.")
                            _rootFolderState.value = err
                            return@withContext err
                        }
                    } catch (c: CancellationException) {
                        throw c
                    } catch (_: DriveIdentityException.Unauthorized) {
                        val msg = "Token rifiutato (HTTP 401) durante la verifica d'identità dopo il rinnovo dell'autorizzazione."
                        markSilentReauthRequiredLocked(account, nowProvider(), msg)
                        val req = DriveRootFolderState.RequiresVerification(msg)
                        _rootFolderState.value = req
                        return@withContext req
                    }
                }

                // 3. Ricerca iniziale
                var matches: List<DriveFolderMetadata>? = null
                try {
                    matches = folderClient.listRootFolderMatches(activeToken)
                } catch (c: CancellationException) {
                    throw c
                } catch (_: DriveFolderException.Unauthorized) {
                    if (silentRenewsUsed >= 1) {
                        val msg = "Token rifiutato (HTTP 401) durante la ricerca della cartella."
                        markSilentReauthRequiredLocked(account, nowProvider(), msg)
                        val req = DriveRootFolderState.RequiresVerification(msg)
                        _rootFolderState.value = req
                        return@withContext req
                    }
                    silentRenewsUsed++
                    authGateway.clearToken(activeToken)
                    val retryAuth = authGateway.authorizeSilentNoUi(account.emailAddress)
                    if (retryAuth !is DriveGatewayAuthResult.Authorized || !retryAuth.grantedScopes.contains(DriveOAuthConstants.DRIVE_FILE_SCOPE)) {
                        val msg = "Rinnovo silenzioso token non riuscito."
                        markSilentReauthRequiredLocked(account, nowProvider(), msg)
                        val req = DriveRootFolderState.RequiresVerification(msg)
                        _rootFolderState.value = req
                        return@withContext req
                    }
                    activeToken = retryAuth.accessToken
                    try {
                        val retryIdentity = identityClient.fetchUserIdentity(activeToken)
                        if (retryIdentity.permissionId != account.permissionId) {
                            val err = DriveRootFolderState.Error("Mismatch identità dopo rinnovo token.")
                            _rootFolderState.value = err
                            return@withContext err
                        }
                        matches = folderClient.listRootFolderMatches(activeToken)
                    } catch (c: CancellationException) {
                        throw c
                    } catch (_: DriveIdentityException.Unauthorized) {
                        val msg = "Token rifiutato (HTTP 401) durante la verifica d'identità dopo il rinnovo della ricerca."
                        markSilentReauthRequiredLocked(account, nowProvider(), msg)
                        val req = DriveRootFolderState.RequiresVerification(msg)
                        _rootFolderState.value = req
                        return@withContext req
                    } catch (_: DriveFolderException.Unauthorized) {
                        val msg = "Token rifiutato (HTTP 401) durante la ricerca ripetuta della cartella."
                        markSilentReauthRequiredLocked(account, nowProvider(), msg)
                        val req = DriveRootFolderState.RequiresVerification(msg)
                        _rootFolderState.value = req
                        return@withContext req
                    }
                }

                // 4. Valutazione corrispondenze ed eventuale creazione
                val finalOutcome = processFolderMatchesOrCreateLocked(
                    initialMatches = matches!!,
                    accessToken = activeToken,
                    account = account,
                    silentRenewsUsed = silentRenewsUsed
                )

                _rootFolderState.value = finalOutcome
                finalOutcome
            } catch (c: CancellationException) {
                throw c
            } catch (e: DriveFolderException) {
                val errState = DriveRootFolderState.Error(e.message ?: "Errore durante l'operazione sulla cartella Drive.")
                _rootFolderState.value = errState
                errState
            } catch (e: DriveIdentityException) {
                val errState = DriveRootFolderState.Error(e.message ?: "Errore durante la verifica dell'account Google Drive.")
                _rootFolderState.value = errState
                errState
            }
        }
    }

    private suspend fun processFolderMatchesOrCreateLocked(
        initialMatches: List<DriveFolderMetadata>,
        accessToken: String,
        account: LinkedDriveAccount,
        silentRenewsUsed: Int
    ): DriveRootFolderState {
        var currentToken = accessToken
        var currentRenews = silentRenewsUsed

        val totalCount = initialMatches.size
        val activeFolders = initialMatches.filter { !it.trashed }
        val trashedFolders = initialMatches.filter { it.trashed }

        if (totalCount == 1 && activeFolders.size == 1) {
            return DriveRootFolderState.Ready(activeFolders.first())
        }
        if (totalCount == 1 && trashedFolders.size == 1) {
            return DriveRootFolderState.InTrash(trashedFolders.first())
        }
        if (totalCount > 1) {
            return DriveRootFolderState.Conflict(initialMatches)
        }

        // totalCount == 0: Procede alla POST di creazione
        _rootFolderState.value = DriveRootFolderState.Creating

        try {
            val createdFolder = folderClient.createRootFolder(currentToken)
            return DriveRootFolderState.Created(createdFolder)
        } catch (c: CancellationException) {
            throw c
        } catch (_: DriveFolderException.Unauthorized) {
            // Caso A: HTTP 401 esplicito sulla POST
            if (currentRenews >= 1) {
                val msg = "Token rifiutato (HTTP 401) durante la creazione della cartella."
                markSilentReauthRequiredLocked(account, nowProvider(), msg)
                return DriveRootFolderState.RequiresVerification(msg)
            }
            currentRenews++
            authGateway.clearToken(currentToken)
            val retryAuth = authGateway.authorizeSilentNoUi(account.emailAddress)
            if (retryAuth !is DriveGatewayAuthResult.Authorized || !retryAuth.grantedScopes.contains(DriveOAuthConstants.DRIVE_FILE_SCOPE)) {
                val msg = "Rinnovo silenzioso token non riuscito."
                markSilentReauthRequiredLocked(account, nowProvider(), msg)
                return DriveRootFolderState.RequiresVerification(msg)
            }
            currentToken = retryAuth.accessToken
            try {
                val retryIdentity = identityClient.fetchUserIdentity(currentToken)
                if (retryIdentity.permissionId != account.permissionId) {
                    return DriveRootFolderState.Error("Mismatch identità dopo rinnovo token.")
                }
            } catch (c: CancellationException) {
                throw c
            } catch (_: DriveIdentityException.Unauthorized) {
                val msg = "Token rifiutato (HTTP 401) durante la verifica d'identità dopo il rinnovo della POST."
                markSilentReauthRequiredLocked(account, nowProvider(), msg)
                return DriveRootFolderState.RequiresVerification(msg)
            }

            // Ripete la sequenza partendo dalla ricerca completa
            val retryMatches = try {
                folderClient.listRootFolderMatches(currentToken)
            } catch (c: CancellationException) {
                throw c
            } catch (_: DriveFolderException.Unauthorized) {
                val msg = "Token rifiutato (HTTP 401) durante la ricerca della cartella dopo il rinnovo della POST."
                markSilentReauthRequiredLocked(account, nowProvider(), msg)
                return DriveRootFolderState.RequiresVerification(msg)
            }
            val retryTotal = retryMatches.size
            val retryActive = retryMatches.filter { !it.trashed }
            val retryTrashed = retryMatches.filter { it.trashed }

            if (retryTotal == 1 && retryActive.size == 1) {
                return DriveRootFolderState.Ready(retryActive.first())
            }
            if (retryTotal == 1 && retryTrashed.size == 1) {
                return DriveRootFolderState.InTrash(retryTrashed.first())
            }
            if (retryTotal > 1) {
                return DriveRootFolderState.Conflict(retryMatches)
            }

            // Se la ricerca restituisce 0 cartelle, esegue la POST di ripetizione
            try {
                val createdFolderRepeated = folderClient.createRootFolder(currentToken)
                return DriveRootFolderState.Created(createdFolderRepeated)
            } catch (c: CancellationException) {
                throw c
            } catch (e: DriveFolderException.Unauthorized) {
                val msg = "Token rifiutato (HTTP 401) sulla seconda POST (budget di rinnovo esaurito)."
                markSilentReauthRequiredLocked(account, nowProvider(), msg)
                return DriveRootFolderState.RequiresVerification(msg)
            } catch (e: DriveFolderException.Forbidden) {
                return DriveRootFolderState.Error(e.message ?: "Accesso alla cartella Google Drive negato (HTTP 403).")
            } catch (e: DriveFolderException.HttpError) {
                if (e.statusCode in 400..499) {
                    return DriveRootFolderState.Error(e.message ?: "Errore client HTTP ${e.statusCode}.")
                }
                return reconcileUncertainPostLocked(currentToken, account, currentRenews, e.message ?: "Errore HTTP ${e.statusCode}.")
            } catch (e: Exception) {
                return reconcileUncertainPostLocked(currentToken, account, currentRenews, e.message ?: "Esito incerto sulla seconda POST.")
            }
        } catch (c: CancellationException) {
            throw c
        } catch (e: DriveFolderException.Forbidden) {
            return DriveRootFolderState.Error(e.message ?: "Accesso alla cartella Google Drive negato (HTTP 403).")
        } catch (e: DriveFolderException.HttpError) {
            if (e.statusCode in 400..499) {
                return DriveRootFolderState.Error(e.message ?: "Errore client HTTP ${e.statusCode}.")
            }
            return reconcileUncertainPostLocked(currentToken, account, currentRenews, e.message ?: "Errore HTTP ${e.statusCode}.")
        } catch (e: Exception) {
            // Caso B: Esito incerto della POST (Timeout, IOException, HTTP 5xx, risposte 2xx malformate)
            val reasonMsg = e.message ?: "Esito creazione incerto a causa di un errore di rete o di risposta."
            return reconcileUncertainPostLocked(
                accessToken = currentToken,
                account = account,
                silentRenewsUsed = currentRenews,
                fallbackReason = reasonMsg
            )
        }
    }

    private suspend fun reconcileUncertainPostLocked(
        accessToken: String,
        account: LinkedDriveAccount,
        silentRenewsUsed: Int,
        fallbackReason: String
    ): DriveRootFolderState {
        var currentToken = accessToken
        var currentRenews = silentRenewsUsed

        return try {
            val recMatches = folderClient.listRootFolderMatches(currentToken)
            evaluateReconciliationMatches(recMatches, fallbackReason)
        } catch (c: CancellationException) {
            throw c
        } catch (_: DriveFolderException.Unauthorized) {
            if (currentRenews >= 1) {
                return DriveRootFolderState.UncertainCreation(fallbackReason)
            }
            currentRenews++
            authGateway.clearToken(currentToken)
            val retryAuth = authGateway.authorizeSilentNoUi(account.emailAddress)
            if (retryAuth !is DriveGatewayAuthResult.Authorized || !retryAuth.grantedScopes.contains(DriveOAuthConstants.DRIVE_FILE_SCOPE)) {
                return DriveRootFolderState.UncertainCreation(fallbackReason)
            }
            currentToken = retryAuth.accessToken
            try {
                val retryIdentity = identityClient.fetchUserIdentity(currentToken)
                if (retryIdentity.permissionId != account.permissionId) {
                    return DriveRootFolderState.UncertainCreation(fallbackReason)
                }
                val retryRecMatches = folderClient.listRootFolderMatches(currentToken)
                evaluateReconciliationMatches(retryRecMatches, fallbackReason)
            } catch (c: CancellationException) {
                throw c
            } catch (_: Exception) {
                DriveRootFolderState.UncertainCreation(fallbackReason)
            }
        } catch (c: CancellationException) {
            throw c
        } catch (_: Exception) {
            DriveRootFolderState.UncertainCreation(fallbackReason)
        }
    }

    private fun evaluateReconciliationMatches(
        matches: List<DriveFolderMetadata>,
        fallbackReason: String
    ): DriveRootFolderState {
        val total = matches.size
        val active = matches.filter { !it.trashed }
        val trashed = matches.filter { it.trashed }

        return when {
            total == 1 && active.size == 1 -> DriveRootFolderState.Created(active.first())
            total == 1 && trashed.size == 1 -> DriveRootFolderState.InTrash(trashed.first())
            total > 1 -> DriveRootFolderState.Conflict(matches)
            else -> DriveRootFolderState.UncertainCreation(fallbackReason)
        }
    }

    private fun shouldPromptSelectAccount(
        purpose: DriveAuthFlowPurpose,
        targetEmail: String?
    ): Boolean {
        return when (purpose) {
            DriveAuthFlowPurpose.INITIAL_LINK -> true
            DriveAuthFlowPurpose.SWITCH_ACCOUNT -> true
            DriveAuthFlowPurpose.REVERIFY -> targetEmail.isNullOrBlank()
        }
    }
}
