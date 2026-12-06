package com.androidbackup.app.data.repository

import android.content.Intent
import android.content.IntentSender
import com.androidbackup.app.data.drive.DriveAuthGateway
import com.androidbackup.app.data.drive.DriveFolderClient
import com.androidbackup.app.data.drive.DriveFolderException
import com.androidbackup.app.data.drive.DriveFolderMetadata
import com.androidbackup.app.data.drive.DriveGatewayAuthResult
import com.androidbackup.app.data.drive.DriveGatewayRevokeResult
import com.androidbackup.app.data.drive.DriveIdentityClient
import com.androidbackup.app.data.drive.DriveIdentityException
import com.androidbackup.app.data.drive.DriveRootFolderState
import com.androidbackup.app.data.drive.PlayServicesAvailabilityStatus
import com.androidbackup.app.data.local.entity.LinkedDriveAccountEntity
import com.androidbackup.app.data.model.DriveAuthFlowPurpose
import com.androidbackup.app.data.model.DriveOAuthConstants
import com.androidbackup.app.data.model.DriveStorageQuota
import com.androidbackup.app.data.model.DriveUserIdentity
import com.androidbackup.app.data.model.LinkedDriveAccount
import com.androidbackup.app.data.model.PersistedDriveCheckOutcome
import com.androidbackup.app.testutils.FakeLinkedDriveAccountDao
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.SocketTimeoutException

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class DriveAccountRepositoryFolderTest {

    private class FakeFolderClient : DriveFolderClient {
        val listHistory = mutableListOf<String>()
        val createHistory = mutableListOf<String>()

        val listResponses = ArrayDeque<Result<List<DriveFolderMetadata>>>()
        val createResponses = ArrayDeque<Result<DriveFolderMetadata>>()

        override suspend fun listRootFolderMatches(accessToken: String): List<DriveFolderMetadata> {
            listHistory.add(accessToken)
            val res = if (listResponses.isNotEmpty()) listResponses.removeFirst() else Result.success(emptyList())
            return res.getOrThrow()
        }

        override suspend fun createRootFolder(accessToken: String): DriveFolderMetadata {
            createHistory.add(accessToken)
            val res = if (createResponses.isNotEmpty()) {
                createResponses.removeFirst()
            } else {
                Result.success(
                    DriveFolderMetadata(
                        id = "folder-created-1",
                        name = "OONI-Sync",
                        mimeType = "application/vnd.google-apps.folder",
                        trashed = false,
                        appProperties = mapOf("ooniSyncRole" to "backup-root-v1")
                    )
                )
            }
            return res.getOrThrow()
        }
    }

    private class FakeGateway : DriveAuthGateway {
        var authResult: DriveGatewayAuthResult = DriveGatewayAuthResult.Authorized(
            accessToken = "token-initial",
            grantedScopes = listOf(DriveOAuthConstants.DRIVE_FILE_SCOPE)
        )
        val clearedTokens = mutableListOf<String>()

        override fun checkPlayServicesAvailability() = PlayServicesAvailabilityStatus.Available

        override suspend fun authorizeInteractive(targetEmail: String?, promptSelectAccount: Boolean) = authResult

        override suspend fun authorizeSilentNoUi(targetEmail: String?) = authResult

        override fun extractAuthorizationResultFromIntent(data: Intent?) = authResult

        override suspend fun clearToken(accessToken: String) {
            clearedTokens.add(accessToken)
        }

        override suspend fun revokeAccess(emailAddress: String) = DriveGatewayRevokeResult.Succeeded
    }

    private class FakeIdentityClient : DriveIdentityClient {
        val identityResponses = ArrayDeque<Result<DriveUserIdentity>>()
        var identityResult: Result<DriveUserIdentity> = Result.success(
            DriveUserIdentity("perm-1", "user@example.com", "User 1", DriveStorageQuota(100L, 50L, 20L, 5L))
        )

        override suspend fun fetchUserIdentity(accessToken: String): DriveUserIdentity {
            val res = if (identityResponses.isNotEmpty()) identityResponses.removeFirst() else identityResult
            return res.getOrThrow()
        }
    }

    private fun sampleAccount(permissionId: String = "perm-1") = LinkedDriveAccountEntity(
        permissionId = permissionId,
        emailAddress = "user@example.com",
        displayName = "User 1",
        grantedScope = DriveOAuthConstants.DRIVE_FILE_SCOPE,
        linkedAt = 1000L,
        lastVerifiedAt = 1000L,
        lastPersistedOutcome = PersistedDriveCheckOutcome.LAST_CHECK_SUCCEEDED.name,
        lastVerificationAttemptAt = 1000L,
        lastErrorMessage = null
    )

    @Test
    fun ensureRootBackupFolder_accountNotVerifiedInSession_returnsRequiresVerificationWithoutCallingDriveClient() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val dao = FakeLinkedDriveAccountDao(sampleAccount())
        val gateway = FakeGateway()
        val folderClient = FakeFolderClient()
        val repo = DriveAccountRepository(linkedDriveAccountDao = dao, authGateway = gateway, identityClient = FakeIdentityClient(), folderClient = folderClient, ioDispatcher = dispatcher)

        // Repository initialized with UnverifiedInSession
        val result = repo.ensureRootBackupFolder()

        assertTrue(result is DriveRootFolderState.RequiresVerification)
        assertEquals(0, folderClient.listHistory.size)
        assertEquals(0, folderClient.createHistory.size)
    }

    @Test
    fun ensureRootBackupFolder_singleActiveMatch_returnsReadyWithoutCreating() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val dao = FakeLinkedDriveAccountDao(sampleAccount())
        val gateway = FakeGateway()
        val folderClient = FakeFolderClient().apply {
            listResponses.addLast(
                Result.success(
                    listOf(
                        DriveFolderMetadata("f-active", "OONI-Sync", "application/vnd.google-apps.folder", false, appProperties = mapOf("ooniSyncRole" to "backup-root-v1"))
                    )
                )
            )
        }
        val repo = DriveAccountRepository(linkedDriveAccountDao = dao, authGateway = gateway, identityClient = FakeIdentityClient(), folderClient = folderClient, ioDispatcher = dispatcher)

        val step1 = repo.beginInteractiveAuthorization(DriveAuthFlowPurpose.REVERIFY)
        assertTrue(step1 is DriveAuthStepOutcome.Completed)

        val result = repo.ensureRootBackupFolder()

        assertTrue(result is DriveRootFolderState.Ready)
        assertEquals("f-active", (result as DriveRootFolderState.Ready).folder.id)
        assertEquals(1, folderClient.listHistory.size)
        assertEquals(0, folderClient.createHistory.size)
    }

    @Test
    fun ensureRootBackupFolder_singleTrashedMatch_returnsInTrashWithoutCreating() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val dao = FakeLinkedDriveAccountDao(sampleAccount())
        val gateway = FakeGateway()
        val folderClient = FakeFolderClient().apply {
            listResponses.addLast(
                Result.success(
                    listOf(
                        DriveFolderMetadata("f-trashed", "OONI-Sync", "application/vnd.google-apps.folder", true, appProperties = mapOf("ooniSyncRole" to "backup-root-v1"))
                    )
                )
            )
        }
        val repo = DriveAccountRepository(linkedDriveAccountDao = dao, authGateway = gateway, identityClient = FakeIdentityClient(), folderClient = folderClient, ioDispatcher = dispatcher)

        val step1 = repo.beginInteractiveAuthorization(DriveAuthFlowPurpose.REVERIFY)
        assertTrue(step1 is DriveAuthStepOutcome.Completed)

        val result = repo.ensureRootBackupFolder()

        assertTrue(result is DriveRootFolderState.InTrash)
        assertEquals("f-trashed", (result as DriveRootFolderState.InTrash).folder.id)
        assertEquals(0, folderClient.createHistory.size)
    }

    @Test
    fun ensureRootBackupFolder_activePlusTrashedMatch_returnsConflictWithoutCreating() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val dao = FakeLinkedDriveAccountDao(sampleAccount())
        val gateway = FakeGateway()
        val folderClient = FakeFolderClient().apply {
            listResponses.addLast(
                Result.success(
                    listOf(
                        DriveFolderMetadata("f-active", "OONI-Sync", "application/vnd.google-apps.folder", false, appProperties = mapOf("ooniSyncRole" to "backup-root-v1")),
                        DriveFolderMetadata("f-trashed", "OONI-Sync", "application/vnd.google-apps.folder", true, appProperties = mapOf("ooniSyncRole" to "backup-root-v1"))
                    )
                )
            )
        }
        val repo = DriveAccountRepository(linkedDriveAccountDao = dao, authGateway = gateway, identityClient = FakeIdentityClient(), folderClient = folderClient, ioDispatcher = dispatcher)

        val step1 = repo.beginInteractiveAuthorization(DriveAuthFlowPurpose.REVERIFY)
        assertTrue(step1 is DriveAuthStepOutcome.Completed)

        val result = repo.ensureRootBackupFolder()

        assertTrue(result is DriveRootFolderState.Conflict)
        assertEquals(2, (result as DriveRootFolderState.Conflict).folders.size)
        assertEquals(0, folderClient.createHistory.size)
    }

    @Test
    fun ensureRootBackupFolder_zeroMatches_createsFolderAndReturnsCreated() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val dao = FakeLinkedDriveAccountDao(sampleAccount())
        val gateway = FakeGateway()
        val folderClient = FakeFolderClient().apply {
            listResponses.addLast(Result.success(emptyList()))
        }
        val repo = DriveAccountRepository(linkedDriveAccountDao = dao, authGateway = gateway, identityClient = FakeIdentityClient(), folderClient = folderClient, ioDispatcher = dispatcher)

        val step1 = repo.beginInteractiveAuthorization(DriveAuthFlowPurpose.REVERIFY)
        assertTrue(step1 is DriveAuthStepOutcome.Completed)

        val result = repo.ensureRootBackupFolder()

        assertTrue(result is DriveRootFolderState.Created)
        assertEquals("folder-created-1", (result as DriveRootFolderState.Created).folder.id)
        assertEquals(1, folderClient.listHistory.size)
        assertEquals(1, folderClient.createHistory.size)
    }

    @Test
    fun ensureRootBackupFolder_postTimeoutUncertainOutcome_reconcilesSearchAndReturnsCreated() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val dao = FakeLinkedDriveAccountDao(sampleAccount())
        val gateway = FakeGateway()
        val folderClient = FakeFolderClient().apply {
            listResponses.addLast(Result.success(emptyList())) // Search 1 -> 0 matches
            createResponses.addLast(Result.failure(DriveFolderException.Timeout())) // POST -> Timeout
            listResponses.addLast(Result.success(listOf(DriveFolderMetadata("recon-1", "OONI-Sync", "application/vnd.google-apps.folder", false, appProperties = mapOf("ooniSyncRole" to "backup-root-v1"))))) // Reconciliation -> 1 match
        }

        val repo = DriveAccountRepository(linkedDriveAccountDao = dao, authGateway = gateway, identityClient = FakeIdentityClient(), folderClient = folderClient, ioDispatcher = dispatcher)

        val step1 = repo.beginInteractiveAuthorization(DriveAuthFlowPurpose.REVERIFY)
        assertTrue(step1 is DriveAuthStepOutcome.Completed)

        val result = repo.ensureRootBackupFolder()

        assertTrue(result is DriveRootFolderState.Created)
        assertEquals("recon-1", (result as DriveRootFolderState.Created).folder.id)
        assertEquals(1, folderClient.createHistory.size) // Single POST attempt only!
    }

    @Test
    fun ensureRootBackupFolder_accountUnlink_resetsFolderStateToNotChecked() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val dao = FakeLinkedDriveAccountDao(sampleAccount())
        val gateway = FakeGateway()
        val folderClient = FakeFolderClient().apply {
            listResponses.addLast(Result.success(listOf(DriveFolderMetadata("f1", "OONI-Sync", "application/vnd.google-apps.folder", false, appProperties = mapOf("ooniSyncRole" to "backup-root-v1")))))
        }
        val repo = DriveAccountRepository(linkedDriveAccountDao = dao, authGateway = gateway, identityClient = FakeIdentityClient(), folderClient = folderClient, ioDispatcher = dispatcher)

        val step1 = repo.beginInteractiveAuthorization(DriveAuthFlowPurpose.REVERIFY)
        assertTrue(step1 is DriveAuthStepOutcome.Completed)

        val result1 = repo.ensureRootBackupFolder()
        assertTrue(result1 is DriveRootFolderState.Ready)

        repo.confirmLocalOnlyDisconnect()

        assertEquals(DriveRootFolderState.NotChecked, repo.rootFolderStateFlow.value)
    }

    @Test
    fun ensureRootBackupFolder_permissionIdMismatch_returnsErrorWithoutCallingFolderClient() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val dao = FakeLinkedDriveAccountDao(sampleAccount(permissionId = "perm-expected"))
        val gateway = FakeGateway()
        val folderClient = FakeFolderClient()
        val identityClient = FakeIdentityClient().apply {
            identityResult = Result.success(DriveUserIdentity("perm-expected", "user@example.com", "User"))
        }
        val repo = DriveAccountRepository(linkedDriveAccountDao = dao, authGateway = gateway, identityClient = identityClient, folderClient = folderClient, ioDispatcher = dispatcher)

        val step1 = repo.beginInteractiveAuthorization(DriveAuthFlowPurpose.REVERIFY)
        assertTrue(step1 is DriveAuthStepOutcome.Completed)

        // After initial verify, identity client changes response to return a mismatching permissionId
        identityClient.identityResult = Result.success(DriveUserIdentity("perm-MISMATCH", "user@example.com", "User"))

        val result = repo.ensureRootBackupFolder()

        assertTrue(result is DriveRootFolderState.Error)
        assertTrue((result as DriveRootFolderState.Error).message.contains("Mismatch"))
        assertEquals(0, folderClient.listHistory.size)
    }

    @Test
    fun ensureRootBackupFolder_missingDriveFileScope_returnsRequiresVerification() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val dao = FakeLinkedDriveAccountDao(sampleAccount())
        val gateway = FakeGateway()
        val folderClient = FakeFolderClient()
        val repo = DriveAccountRepository(linkedDriveAccountDao = dao, authGateway = gateway, identityClient = FakeIdentityClient(), folderClient = folderClient, ioDispatcher = dispatcher)

        val step1 = repo.beginInteractiveAuthorization(DriveAuthFlowPurpose.REVERIFY)
        assertTrue(step1 is DriveAuthStepOutcome.Completed)

        // Gateway starts returning bad scopes on silent token check
        gateway.authResult = DriveGatewayAuthResult.Authorized("tok-bad-scope", listOf("openid", "email"))

        val result = repo.ensureRootBackupFolder()

        assertTrue(result is DriveRootFolderState.RequiresVerification)
        assertEquals(0, folderClient.listHistory.size)
    }

    @Test
    fun ensureRootBackupFolder_post5xxError_reconcilesSearchWithoutSecondPost() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val dao = FakeLinkedDriveAccountDao(sampleAccount())
        val gateway = FakeGateway()
        val folderClient = FakeFolderClient().apply {
            listResponses.addLast(Result.success(emptyList())) // Search 1 -> 0 matches
            createResponses.addLast(Result.failure(DriveFolderException.HttpError(500, "Internal Server Error"))) // POST -> 500
            listResponses.addLast(Result.success(listOf(DriveFolderMetadata("recon-500", "OONI-Sync", "application/vnd.google-apps.folder", false, appProperties = mapOf("ooniSyncRole" to "backup-root-v1"))))) // Reconciliation -> 1 match
        }
        val repo = DriveAccountRepository(linkedDriveAccountDao = dao, authGateway = gateway, identityClient = FakeIdentityClient(), folderClient = folderClient, ioDispatcher = dispatcher)

        val step1 = repo.beginInteractiveAuthorization(DriveAuthFlowPurpose.REVERIFY)
        assertTrue(step1 is DriveAuthStepOutcome.Completed)

        val result = repo.ensureRootBackupFolder()

        assertTrue(result is DriveRootFolderState.Created)
        assertEquals("recon-500", (result as DriveRootFolderState.Created).folder.id)
        assertEquals(1, folderClient.createHistory.size) // Single POST only!
    }

    @Test
    fun ensureRootBackupFolder_differentAccountSwitch_resetsFolderStateToNotChecked() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val initialEntity = sampleAccount(permissionId = "perm-1")
        val dao = FakeLinkedDriveAccountDao(initialEntity)
        val gateway = FakeGateway()
        val identityClient = FakeIdentityClient()
        val folderClient = FakeFolderClient().apply {
            listResponses.addLast(Result.success(listOf(DriveFolderMetadata("f-acc1", "OONI-Sync", "application/vnd.google-apps.folder", false, appProperties = mapOf("ooniSyncRole" to "backup-root-v1")))))
        }
        val repo = DriveAccountRepository(linkedDriveAccountDao = dao, authGateway = gateway, identityClient = identityClient, folderClient = folderClient, ioDispatcher = dispatcher)

        // Verify account 1 -> Ready
        val step1 = repo.beginInteractiveAuthorization(DriveAuthFlowPurpose.REVERIFY)
        assertTrue(step1 is DriveAuthStepOutcome.Completed)
        val res1 = repo.ensureRootBackupFolder()
        assertTrue(res1 is DriveRootFolderState.Ready)

        // Switch to account 2 -> resets folder state
        identityClient.identityResult = Result.success(DriveUserIdentity("perm-2", "user2@example.com", "User 2"))
        val step2 = repo.beginInteractiveAuthorization(DriveAuthFlowPurpose.SWITCH_ACCOUNT)
        assertTrue(step2 is DriveAuthStepOutcome.Completed)
        assertEquals(DriveRootFolderState.NotChecked, repo.rootFolderStateFlow.value)
    }

    @Test
    fun ensureRootBackupFolder_sameAccountReverify_preservesFolderState() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val dao = FakeLinkedDriveAccountDao(sampleAccount(permissionId = "perm-same"))
        val gateway = FakeGateway()
        val identityClient = FakeIdentityClient().apply {
            identityResult = Result.success(DriveUserIdentity("perm-same", "same@example.com", "Same User"))
        }
        val folderClient = FakeFolderClient().apply {
            listResponses.addLast(Result.success(listOf(DriveFolderMetadata("f-same", "OONI-Sync", "application/vnd.google-apps.folder", false, appProperties = mapOf("ooniSyncRole" to "backup-root-v1")))))
        }
        val repo = DriveAccountRepository(linkedDriveAccountDao = dao, authGateway = gateway, identityClient = identityClient, folderClient = folderClient, ioDispatcher = dispatcher)

        val step1 = repo.beginInteractiveAuthorization(DriveAuthFlowPurpose.REVERIFY)
        assertTrue(step1 is DriveAuthStepOutcome.Completed)

        val result1 = repo.ensureRootBackupFolder()
        assertTrue(result1 is DriveRootFolderState.Ready)

        // Re-verifying the same account preserves the folder state in memory
        val step2 = repo.beginInteractiveAuthorization(DriveAuthFlowPurpose.REVERIFY)
        assertTrue(step2 is DriveAuthStepOutcome.Completed)

        assertTrue(repo.rootFolderStateFlow.value is DriveRootFolderState.Ready)
    }

    @Test
    fun ensureRootBackupFolder_second401OnIdentityCheckAfterInitialIdentity401_returnsRequiresVerification() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val dao = FakeLinkedDriveAccountDao(sampleAccount())
        val gateway = FakeGateway()
        val identityClient = FakeIdentityClient().apply {
            // First call in beginInteractiveAuthorization -> OK; second call in ensureRootBackupFolder -> 401; third call after renewal -> 401
            identityResponses.addLast(Result.success(DriveUserIdentity("perm-1", "user@example.com", "User")))
            identityResponses.addLast(Result.failure(DriveIdentityException.Unauthorized()))
            identityResponses.addLast(Result.failure(DriveIdentityException.Unauthorized()))
        }
        val folderClient = FakeFolderClient()
        val repo = DriveAccountRepository(linkedDriveAccountDao = dao, authGateway = gateway, identityClient = identityClient, folderClient = folderClient, ioDispatcher = dispatcher)

        val step1 = repo.beginInteractiveAuthorization(DriveAuthFlowPurpose.REVERIFY)
        assertTrue(step1 is DriveAuthStepOutcome.Completed)

        val result = repo.ensureRootBackupFolder()

        assertTrue(result is DriveRootFolderState.RequiresVerification)
        assertEquals(1, gateway.clearedTokens.size)
        assertEquals(0, folderClient.listHistory.size)
        assertEquals(0, folderClient.createHistory.size)
        assertEquals(PersistedDriveCheckOutcome.REAUTH_REQUIRED.name, dao.getAccount()?.lastPersistedOutcome)
    }

    @Test
    fun ensureRootBackupFolder_second401OnIdentityCheckAfterSearch401_returnsRequiresVerification() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val dao = FakeLinkedDriveAccountDao(sampleAccount())
        val gateway = FakeGateway()
        val identityClient = FakeIdentityClient().apply {
            identityResponses.addLast(Result.success(DriveUserIdentity("perm-1", "user@example.com", "User"))) // step1
            identityResponses.addLast(Result.success(DriveUserIdentity("perm-1", "user@example.com", "User"))) // ensure 1
            identityResponses.addLast(Result.failure(DriveIdentityException.Unauthorized())) // identity check after search 401 -> 401
        }
        val folderClient = FakeFolderClient().apply {
            listResponses.addLast(Result.failure(DriveFolderException.Unauthorized()))
        }
        val repo = DriveAccountRepository(linkedDriveAccountDao = dao, authGateway = gateway, identityClient = identityClient, folderClient = folderClient, ioDispatcher = dispatcher)

        val step1 = repo.beginInteractiveAuthorization(DriveAuthFlowPurpose.REVERIFY)
        assertTrue(step1 is DriveAuthStepOutcome.Completed)

        val result = repo.ensureRootBackupFolder()

        assertTrue(result is DriveRootFolderState.RequiresVerification)
        assertEquals(1, gateway.clearedTokens.size)
        assertEquals(1, folderClient.listHistory.size)
        assertEquals(0, folderClient.createHistory.size)
        assertEquals(PersistedDriveCheckOutcome.REAUTH_REQUIRED.name, dao.getAccount()?.lastPersistedOutcome)
    }

    @Test
    fun ensureRootBackupFolder_second401OnRepeatedSearchAfterSearch401_returnsRequiresVerification() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val dao = FakeLinkedDriveAccountDao(sampleAccount())
        val gateway = FakeGateway()
        val identityClient = FakeIdentityClient()
        val folderClient = FakeFolderClient().apply {
            listResponses.addLast(Result.failure(DriveFolderException.Unauthorized())) // search 1 -> 401
            listResponses.addLast(Result.failure(DriveFolderException.Unauthorized())) // search 2 -> 401
        }
        val repo = DriveAccountRepository(linkedDriveAccountDao = dao, authGateway = gateway, identityClient = identityClient, folderClient = folderClient, ioDispatcher = dispatcher)

        val step1 = repo.beginInteractiveAuthorization(DriveAuthFlowPurpose.REVERIFY)
        assertTrue(step1 is DriveAuthStepOutcome.Completed)

        val result = repo.ensureRootBackupFolder()

        assertTrue(result is DriveRootFolderState.RequiresVerification)
        assertEquals(1, gateway.clearedTokens.size)
        assertEquals(2, folderClient.listHistory.size)
        assertEquals(0, folderClient.createHistory.size)
        assertEquals(PersistedDriveCheckOutcome.REAUTH_REQUIRED.name, dao.getAccount()?.lastPersistedOutcome)
    }

    @Test
    fun ensureRootBackupFolder_second401OnIdentityCheckAfterPost401_returnsRequiresVerification() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val dao = FakeLinkedDriveAccountDao(sampleAccount())
        val gateway = FakeGateway()
        val identityClient = FakeIdentityClient().apply {
            identityResponses.addLast(Result.success(DriveUserIdentity("perm-1", "user@example.com", "User"))) // step1
            identityResponses.addLast(Result.success(DriveUserIdentity("perm-1", "user@example.com", "User"))) // ensure 1
            identityResponses.addLast(Result.failure(DriveIdentityException.Unauthorized())) // identity check after post 401 -> 401
        }
        val folderClient = FakeFolderClient().apply {
            listResponses.addLast(Result.success(emptyList())) // search 1 -> 0
            createResponses.addLast(Result.failure(DriveFolderException.Unauthorized())) // post 1 -> 401
        }
        val repo = DriveAccountRepository(linkedDriveAccountDao = dao, authGateway = gateway, identityClient = identityClient, folderClient = folderClient, ioDispatcher = dispatcher)

        val step1 = repo.beginInteractiveAuthorization(DriveAuthFlowPurpose.REVERIFY)
        assertTrue(step1 is DriveAuthStepOutcome.Completed)

        val result = repo.ensureRootBackupFolder()

        assertTrue("Expected RequiresVerification but was $result", result is DriveRootFolderState.RequiresVerification)
        assertEquals(1, gateway.clearedTokens.size)
        assertEquals(1, folderClient.listHistory.size)
        assertEquals(1, folderClient.createHistory.size) // No 2nd POST!
        assertEquals(PersistedDriveCheckOutcome.REAUTH_REQUIRED.name, dao.getAccount()?.lastPersistedOutcome)
    }

    @Test
    fun ensureRootBackupFolder_second401OnRepeatedSearchAfterPost401_returnsRequiresVerification() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val dao = FakeLinkedDriveAccountDao(sampleAccount())
        val gateway = FakeGateway()
        val identityClient = FakeIdentityClient()
        val folderClient = FakeFolderClient().apply {
            listResponses.addLast(Result.success(emptyList())) // search 1 -> 0
            createResponses.addLast(Result.failure(DriveFolderException.Unauthorized())) // post 1 -> 401
            listResponses.addLast(Result.failure(DriveFolderException.Unauthorized())) // search 2 -> 401
        }
        val repo = DriveAccountRepository(linkedDriveAccountDao = dao, authGateway = gateway, identityClient = identityClient, folderClient = folderClient, ioDispatcher = dispatcher)

        val step1 = repo.beginInteractiveAuthorization(DriveAuthFlowPurpose.REVERIFY)
        assertTrue(step1 is DriveAuthStepOutcome.Completed)

        val result = repo.ensureRootBackupFolder()

        assertTrue("Expected RequiresVerification but was $result", result is DriveRootFolderState.RequiresVerification)
        assertEquals(1, gateway.clearedTokens.size)
        assertEquals(2, folderClient.listHistory.size)
        assertEquals(1, folderClient.createHistory.size) // No 2nd POST!
        assertEquals(PersistedDriveCheckOutcome.REAUTH_REQUIRED.name, dao.getAccount()?.lastPersistedOutcome)
    }

    @Test
    fun ensureRootBackupFolder_secondPostTimeout_triggersReconciliationWithoutThirdPost() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val dao = FakeLinkedDriveAccountDao(sampleAccount())
        val gateway = FakeGateway()
        val identityClient = FakeIdentityClient()
        val folderClient = FakeFolderClient().apply {
            listResponses.addLast(Result.success(emptyList())) // Search 1 -> 0 matches
            createResponses.addLast(Result.failure(DriveFolderException.Unauthorized())) // 1st POST -> 401
            listResponses.addLast(Result.success(emptyList())) // Search 2 after 401 -> 0 matches
            createResponses.addLast(Result.failure(DriveFolderException.Timeout())) // 2nd POST -> Timeout
            listResponses.addLast(Result.success(listOf(DriveFolderMetadata("f-recon-2nd-post", "OONI-Sync", "application/vnd.google-apps.folder", false, appProperties = mapOf("ooniSyncRole" to "backup-root-v1"))))) // Reconciliation search -> 1 match
        }
        val repo = DriveAccountRepository(linkedDriveAccountDao = dao, authGateway = gateway, identityClient = identityClient, folderClient = folderClient, ioDispatcher = dispatcher)

        val step1 = repo.beginInteractiveAuthorization(DriveAuthFlowPurpose.REVERIFY)
        assertTrue(step1 is DriveAuthStepOutcome.Completed)

        val result = repo.ensureRootBackupFolder()

        assertTrue(result is DriveRootFolderState.Created)
        assertEquals("f-recon-2nd-post", (result as DriveRootFolderState.Created).folder.id)
        assertEquals(3, folderClient.listHistory.size) // Search 1, Search 2, Reconciliation search
        assertEquals(2, folderClient.createHistory.size) // Exactly 2 POSTs (1st POST + 2nd POST). NO 3rd POST!
    }

    @Test
    fun ensureRootBackupFolder_secondPostHttp500_triggersReconciliationWithoutThirdPost() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val dao = FakeLinkedDriveAccountDao(sampleAccount())
        val gateway = FakeGateway()
        val identityClient = FakeIdentityClient()
        val folderClient = FakeFolderClient().apply {
            listResponses.addLast(Result.success(emptyList())) // Search 1 -> 0 matches
            createResponses.addLast(Result.failure(DriveFolderException.Unauthorized())) // 1st POST -> 401
            listResponses.addLast(Result.success(emptyList())) // Search 2 after 401 -> 0 matches
            createResponses.addLast(Result.failure(DriveFolderException.HttpError(500, "Internal Server Error"))) // 2nd POST -> 500
            listResponses.addLast(Result.success(listOf(DriveFolderMetadata("f-recon-500-2nd-post", "OONI-Sync", "application/vnd.google-apps.folder", false, appProperties = mapOf("ooniSyncRole" to "backup-root-v1"))))) // Reconciliation search -> 1 match
        }
        val repo = DriveAccountRepository(linkedDriveAccountDao = dao, authGateway = gateway, identityClient = identityClient, folderClient = folderClient, ioDispatcher = dispatcher)

        val step1 = repo.beginInteractiveAuthorization(DriveAuthFlowPurpose.REVERIFY)
        assertTrue(step1 is DriveAuthStepOutcome.Completed)

        val result = repo.ensureRootBackupFolder()

        assertTrue(result is DriveRootFolderState.Created)
        assertEquals("f-recon-500-2nd-post", (result as DriveRootFolderState.Created).folder.id)
        assertEquals(3, folderClient.listHistory.size) // Search 1, Search 2, Reconciliation search
        assertEquals(2, folderClient.createHistory.size) // Exactly 2 POSTs. NO 3rd POST!
    }

    @Test
    fun ensureRootBackupFolder_secondPostHttp403Forbidden_returnsErrorWithoutReconciliationOrThirdPost() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val dao = FakeLinkedDriveAccountDao(sampleAccount())
        val gateway = FakeGateway()
        val identityClient = FakeIdentityClient()
        val folderClient = FakeFolderClient().apply {
            listResponses.addLast(Result.success(emptyList())) // Search 1 -> 0 matches
            createResponses.addLast(Result.failure(DriveFolderException.Unauthorized())) // 1st POST -> 401
            listResponses.addLast(Result.success(emptyList())) // Search 2 after 401 -> 0 matches
            createResponses.addLast(Result.failure(DriveFolderException.Forbidden())) // 2nd POST -> 403
        }
        val repo = DriveAccountRepository(linkedDriveAccountDao = dao, authGateway = gateway, identityClient = identityClient, folderClient = folderClient, ioDispatcher = dispatcher)

        val step1 = repo.beginInteractiveAuthorization(DriveAuthFlowPurpose.REVERIFY)
        assertTrue(step1 is DriveAuthStepOutcome.Completed)

        val result = repo.ensureRootBackupFolder()

        assertTrue(result is DriveRootFolderState.Error)
        assertEquals(2, folderClient.listHistory.size) // Search 1, Search 2. NO reconciliation search!
        assertEquals(2, folderClient.createHistory.size) // Exactly 2 POSTs. NO 3rd POST!
    }

    @Test
    fun ensureRootBackupFolder_secondPostCancellation_rethrowsCancellationExceptionWithoutThirdPost() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val dao = FakeLinkedDriveAccountDao(sampleAccount())
        val gateway = FakeGateway()
        val identityClient = FakeIdentityClient()
        val folderClient = FakeFolderClient().apply {
            listResponses.addLast(Result.success(emptyList())) // Search 1 -> 0 matches
            createResponses.addLast(Result.failure(DriveFolderException.Unauthorized())) // 1st POST -> 401
            listResponses.addLast(Result.success(emptyList())) // Search 2 after 401 -> 0 matches
            createResponses.addLast(Result.failure(kotlinx.coroutines.CancellationException("2nd POST cancelled"))) // 2nd POST -> Cancelled
        }
        val repo = DriveAccountRepository(linkedDriveAccountDao = dao, authGateway = gateway, identityClient = identityClient, folderClient = folderClient, ioDispatcher = dispatcher)

        val step1 = repo.beginInteractiveAuthorization(DriveAuthFlowPurpose.REVERIFY)
        assertTrue(step1 is DriveAuthStepOutcome.Completed)

        try {
            repo.ensureRootBackupFolder()
            org.junit.Assert.fail("Attesa CancellationException sulla seconda POST")
        } catch (e: kotlinx.coroutines.CancellationException) {
            assertEquals("2nd POST cancelled", e.message)
        }

        assertEquals(2, folderClient.listHistory.size) // Search 1, Search 2. NO reconciliation search!
        assertEquals(2, folderClient.createHistory.size) // Exactly 2 POSTs. NO 3rd POST!
    }

    @Test
    fun ensureRootBackupFolder_coroutineCancellationDuringPost_rethrowsCancellationExceptionWithoutSubsequentCalls() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val dao = FakeLinkedDriveAccountDao(sampleAccount())
        val gateway = FakeGateway()
        val identityClient = FakeIdentityClient()
        val folderClient = FakeFolderClient().apply {
            listResponses.addLast(Result.success(emptyList()))
            createResponses.addLast(Result.failure(kotlinx.coroutines.CancellationException("Corrutina annullata")))
        }
        val repo = DriveAccountRepository(linkedDriveAccountDao = dao, authGateway = gateway, identityClient = identityClient, folderClient = folderClient, ioDispatcher = dispatcher)

        val step1 = repo.beginInteractiveAuthorization(DriveAuthFlowPurpose.REVERIFY)
        assertTrue(step1 is DriveAuthStepOutcome.Completed)

        try {
            repo.ensureRootBackupFolder()
            org.junit.Assert.fail("Attesa CancellationException")
        } catch (e: kotlinx.coroutines.CancellationException) {
            assertEquals("Corrutina annullata", e.message)
        }

        assertEquals(1, folderClient.listHistory.size) // Search 1 only. NO reconciliation search!
        assertEquals(1, folderClient.createHistory.size) // 1st POST only!
    }
}
