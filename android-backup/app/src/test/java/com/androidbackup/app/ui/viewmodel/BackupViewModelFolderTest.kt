package com.androidbackup.app.ui.viewmodel

import android.content.Intent
import androidx.lifecycle.SavedStateHandle
import com.androidbackup.app.data.drive.DriveAuthGateway
import com.androidbackup.app.data.drive.DriveFolderClient
import com.androidbackup.app.data.drive.DriveFolderMetadata
import com.androidbackup.app.data.drive.DriveGatewayAuthResult
import com.androidbackup.app.data.drive.DriveGatewayRevokeResult
import com.androidbackup.app.data.drive.DriveIdentityClient
import com.androidbackup.app.data.drive.DriveRootFolderState
import com.androidbackup.app.data.drive.PlayServicesAvailabilityStatus
import com.androidbackup.app.data.local.entity.LinkedDriveAccountEntity
import com.androidbackup.app.data.model.DriveAuthFlowPurpose
import com.androidbackup.app.data.model.DriveOAuthConstants
import com.androidbackup.app.data.model.DriveStorageQuota
import com.androidbackup.app.data.model.DriveUserIdentity
import com.androidbackup.app.data.model.PersistedDriveCheckOutcome
import com.androidbackup.app.data.repository.DriveAccountRepository
import com.androidbackup.app.data.repository.SettingsRepository
import com.androidbackup.app.testutils.FakeLinkedDriveAccountDao
import com.androidbackup.app.testutils.FakeSettingsDao
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class BackupViewModelFolderTest {

    private class FakeFolderClient : DriveFolderClient {
        var listMatches: List<DriveFolderMetadata> = listOf(
            DriveFolderMetadata("f-vm-1", "OONI-Sync", "application/vnd.google-apps.folder", false, appProperties = mapOf("ooniSyncRole" to "backup-root-v1"))
        )

        override suspend fun listRootFolderMatches(accessToken: String): List<DriveFolderMetadata> = listMatches

        override suspend fun createRootFolder(accessToken: String): DriveFolderMetadata {
            return DriveFolderMetadata("f-created-vm", "OONI-Sync", "application/vnd.google-apps.folder", false, appProperties = mapOf("ooniSyncRole" to "backup-root-v1"))
        }
    }

    private class FakeGateway : DriveAuthGateway {
        var authResult: DriveGatewayAuthResult = DriveGatewayAuthResult.Authorized(
            accessToken = "tok-vm",
            grantedScopes = listOf(DriveOAuthConstants.DRIVE_FILE_SCOPE)
        )

        override fun checkPlayServicesAvailability() = PlayServicesAvailabilityStatus.Available
        override suspend fun authorizeInteractive(targetEmail: String?, promptSelectAccount: Boolean) = authResult
        override suspend fun authorizeSilentNoUi(targetEmail: String?) = authResult
        override fun extractAuthorizationResultFromIntent(data: Intent?) = authResult
        override suspend fun clearToken(accessToken: String) {}
        override suspend fun revokeAccess(emailAddress: String) = DriveGatewayRevokeResult.Succeeded
    }

    private class FakeIdentityClient : DriveIdentityClient {
        override suspend fun fetchUserIdentity(accessToken: String): DriveUserIdentity {
            return DriveUserIdentity("perm-vm", "vm@example.com", "VM User", DriveStorageQuota(100L, 50L, 20L, 5L))
        }
    }

    private fun sampleEntity() = LinkedDriveAccountEntity(
        permissionId = "perm-vm",
        emailAddress = "vm@example.com",
        displayName = "VM User",
        grantedScope = DriveOAuthConstants.DRIVE_FILE_SCOPE,
        linkedAt = 1000L,
        lastVerifiedAt = 1000L,
        lastPersistedOutcome = PersistedDriveCheckOutcome.LAST_CHECK_SUCCEEDED.name,
        lastVerificationAttemptAt = 1000L,
        lastErrorMessage = null
    )

    @Test
    fun checkOrCreateDriveRootFolder_inDemoMode_isIgnored() = runTest {
        val io = UnconfinedTestDispatcher(testScheduler)
        val dao = FakeLinkedDriveAccountDao(sampleEntity())
        val repo = DriveAccountRepository(linkedDriveAccountDao = dao, authGateway = FakeGateway(), identityClient = FakeIdentityClient(), folderClient = FakeFolderClient(), ioDispatcher = io)
        val vm = BackupViewModel(
            settingsRepository = SettingsRepository(FakeSettingsDao(), io),
            driveAccountRepository = repo,
            savedStateHandle = SavedStateHandle()
        )

        assertTrue(vm.uiState.value.isDemoMode)
        assertEquals(DriveRootFolderState.NotChecked, vm.uiState.value.driveRootFolderState)

        vm.checkOrCreateDriveRootFolder()
        advanceUntilIdle()

        assertEquals(DriveRootFolderState.NotChecked, vm.uiState.value.driveRootFolderState)
    }

    @Test
    fun checkOrCreateDriveRootFolder_inRealMode_updatesFolderStateInUi() = runTest {
        val io = UnconfinedTestDispatcher(testScheduler)
        val dao = FakeLinkedDriveAccountDao(sampleEntity())
        val repo = DriveAccountRepository(linkedDriveAccountDao = dao, authGateway = FakeGateway(), identityClient = FakeIdentityClient(), folderClient = FakeFolderClient(), ioDispatcher = io)
        val vm = BackupViewModel(
            settingsRepository = SettingsRepository(FakeSettingsDao(), io),
            driveAccountRepository = repo,
            savedStateHandle = SavedStateHandle()
        )

        vm.toggleDemoMode(false)
        advanceUntilIdle()
        assertFalse(vm.uiState.value.isDemoMode)

        // Session verification step
        vm.verifyDriveConnection()
        advanceUntilIdle()

        vm.checkOrCreateDriveRootFolder()
        advanceUntilIdle()

        val folderState = vm.uiState.value.driveRootFolderState
        assertTrue(folderState is DriveRootFolderState.Ready)
        assertEquals("f-vm-1", (folderState as DriveRootFolderState.Ready).folder.id)
    }
}
