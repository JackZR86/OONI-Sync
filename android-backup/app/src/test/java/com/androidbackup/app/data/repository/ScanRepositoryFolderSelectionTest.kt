package com.androidbackup.app.data.repository

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.androidbackup.app.data.local.dao.FolderInventoryStatsSource
import com.androidbackup.app.data.local.database.BackupDatabase
import com.androidbackup.app.data.local.entity.BackupFolderEntity
import com.androidbackup.app.data.local.entity.FingerprintStatus
import com.androidbackup.app.data.local.entity.PendingDirectoryEntity
import com.androidbackup.app.data.local.entity.ScanErrorEntity
import com.androidbackup.app.data.local.entity.ScanErrorPhase
import com.androidbackup.app.data.local.entity.ScanErrorSeverity
import com.androidbackup.app.data.local.entity.ScanPhase
import com.androidbackup.app.data.local.entity.ScanSessionEntity
import com.androidbackup.app.data.local.entity.ScanSessionStatus
import com.androidbackup.app.data.model.Priority
import com.androidbackup.app.data.saf.SafDocumentMetadata
import com.androidbackup.app.data.scan.FolderScanCompletenessReason
import com.androidbackup.app.data.scan.LocalFileFingerprinter
import com.androidbackup.app.data.scan.LocalFolderScanner
import com.androidbackup.app.data.scan.Sha256StreamHasher
import com.androidbackup.app.testutils.FakeSafContentReader
import com.androidbackup.app.testutils.FakeSafPermissionManager
import com.androidbackup.app.testutils.FakeSafTreeReader
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Suite di test unitari/integrazione Fase 2A.1:
 * - Selezione cartelle abilitate e accessibili in [ScanRepository.startNewScan].
 * - Distinzione tra ultima sessione della cartella e ultimo inventario affidabile.
 * - Retention per-cartella e protezione dell'inventario storico.
 * - Statistiche [ScanRepository.getFolderStats] e sorgenti [FolderInventoryStatsSource].
 * - Precedenza deterministica e contatori diagnostici in [ScanRepository.evaluateFolderScanCompleteness].
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class ScanRepositoryFolderSelectionTest {

    private lateinit var database: BackupDatabase
    private lateinit var treeReader: FakeSafTreeReader
    private lateinit var contentReader: FakeSafContentReader
    private lateinit var permissionManager: FakeSafPermissionManager
    private lateinit var settingsRepository: SettingsRepository
    private lateinit var lifecycleCoordinator: FolderLifecycleCoordinator
    private lateinit var folderRepository: FolderRepository
    private lateinit var scanner: LocalFolderScanner
    private lateinit var fingerprinter: LocalFileFingerprinter
    private lateinit var scanRepository: ScanRepository

    private val currentTimeMs = AtomicLong(1_700_000_000_000L)

    private val treeUriA = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3AFolderA")
    private val rootDocA = "primary:FolderA"
    private val folderIdA = "folder-a"

    private val treeUriB = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3AFolderB")
    private val rootDocB = "primary:FolderB"
    private val folderIdB = "folder-b"

    private val treeUriC = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3AFolderC")
    private val rootDocC = "primary:FolderC"
    private val folderIdC = "folder-c"

    @Before
    fun setUp() {
        runBlocking {
            val context = ApplicationProvider.getApplicationContext<Context>()
            database = Room.inMemoryDatabaseBuilder(context, BackupDatabase::class.java)
                .allowMainThreadQueries()
                .build()

            treeReader = FakeSafTreeReader()
            contentReader = FakeSafContentReader()
            permissionManager = FakeSafPermissionManager()
            settingsRepository = SettingsRepository(database.settingsDao())
            settingsRepository.initializeDefaultsIfEmpty()
            lifecycleCoordinator = FolderLifecycleCoordinator()

            folderRepository = FolderRepository(
                folderDao = database.folderDao(),
                safPermissionManager = permissionManager,
                scanSessionDao = database.scanSessionDao(),
                fileFingerprintDao = database.fileFingerprintDao(),
                lifecycleCoordinator = lifecycleCoordinator,
                runInTransaction = { block -> database.withTransaction { block() } }
            )

            scanner = LocalFolderScanner(
                scanSessionDao = database.scanSessionDao(),
                scannedDocumentDao = database.scannedDocumentDao(),
                pendingDirectoryDao = database.pendingDirectoryDao(),
                scanErrorDao = database.scanErrorDao(),
                safTreeReader = treeReader,
                safPermissionManager = permissionManager
            )

            fingerprinter = LocalFileFingerprinter(
                fileFingerprintDao = database.fileFingerprintDao(),
                scannedDocumentDao = database.scannedDocumentDao(),
                scanErrorDao = database.scanErrorDao(),
                safContentReader = contentReader,
                safPermissionManager = permissionManager,
                streamHasher = Sha256StreamHasher(),
                runInTransaction = { block -> database.withTransaction { block() } },
                nowProvider = { currentTimeMs.get() }
            )

            scanRepository = ScanRepository(
                scanSessionDao = database.scanSessionDao(),
                scannedDocumentDao = database.scannedDocumentDao(),
                pendingDirectoryDao = database.pendingDirectoryDao(),
                scanErrorDao = database.scanErrorDao(),
                fileFingerprintDao = database.fileFingerprintDao(),
                folderDao = database.folderDao(),
                scanner = scanner,
                fingerprinter = fingerprinter,
                safPermissionManager = permissionManager,
                settingsRepository = settingsRepository,
                lifecycleCoordinator = lifecycleCoordinator,
                runInTransaction = { block -> database.withTransaction { block() } }
            )
        }
    }

    @After
    fun tearDown() {
        runBlocking {
            scanRepository.awaitActiveJobCompletion()
        }
        database.close()
    }

    private suspend fun insertFolder(
        id: String,
        treeUri: Uri,
        name: String,
        enabled: Boolean = true,
        accessible: Boolean = true,
        priority: Priority = Priority.NORMALE,
        protectFromEviction: Boolean = false,
        addedTimestamp: Long = 1000L
    ) {
        if (accessible) {
            permissionManager.takePersistableReadPermission(treeUri)
        } else {
            permissionManager.simulateExternalRevocation(treeUri)
        }
        database.folderDao().insertFolder(
            BackupFolderEntity(
                id = id,
                treeUri = treeUri.toString(),
                displayName = name,
                authority = "com.android.externalstorage.documents",
                addedTimestamp = addedTimestamp,
                priority = priority.name,
                protectFromEviction = protectFromEviction,
                enabled = enabled
            )
        )
    }

    private fun docUri(treeUri: Uri, docId: String): Uri {
        return try {
            DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
        } catch (t: Throwable) {
            treeUri.buildUpon().appendPath("document").appendPath(docId).build()
        }
    }

    private fun addFile(
        treeUri: Uri,
        parentDocId: String,
        docId: String,
        name: String,
        payload: ByteArray,
        mimeType: String = "application/octet-stream",
        lastModified: Long = 1_700_000_000_000L,
        flags: Int = 0
    ) {
        treeReader.addFile(
            treeUri = treeUri,
            parentDocumentId = parentDocId,
            documentId = docId,
            displayName = name,
            sizeBytes = payload.size.toLong(),
            mimeType = mimeType,
            lastModified = lastModified
        )
        val uri = docUri(treeUri, docId)
        val meta = SafDocumentMetadata(
            documentId = docId,
            displayName = name,
            mimeType = mimeType,
            sizeBytes = payload.size.toLong(),
            lastModifiedTimestamp = lastModified,
            flags = flags,
            isDirectory = false
        )
        contentReader.putContent(uri, payload, meta)
    }

    private suspend fun runAndAwaitSession(
        vararg targets: ScanSessionStatus = arrayOf(ScanSessionStatus.COMPLETED, ScanSessionStatus.COMPLETED_WITH_ERRORS)
    ): ScanSessionEntity {
        val started = scanRepository.startNewScan().getOrThrow()
        val targetNames = targets.map { it.name }.toSet()
        val done = withTimeout(10_000L) {
            database.scanSessionDao().observeLatestSession()
                .filterNotNull()
                .filter { it.id == started.id && it.status in targetNames }
                .first()
        }
        scanRepository.awaitActiveJobCompletion()
        return done
    }

    @Test
    fun test1_EnabledAndAccessibleFolderIsScannedAndReliable() = runBlocking {
        insertFolder(folderIdA, treeUriA, "FolderA", enabled = true, accessible = true)
        addFile(treeUriA, rootDocA, "doc:a1", "a1.txt", "hello-a1".toByteArray())

        val s1 = runAndAwaitSession(ScanSessionStatus.COMPLETED)

        assertTrue(database.scannedDocumentDao().wasFolderScannedInSession(s1.id, folderIdA))
        assertEquals(1, database.fileFingerprintDao().countByFolder(folderIdA))

        val completeness = scanRepository.evaluateFolderScanCompleteness(s1.id, folderIdA)
        assertEquals(FolderScanCompletenessReason.COMPLETE, completeness.reason)
        assertTrue(completeness.isReliableInventory)
        assertTrue(completeness.canClassifyMissingLocally)
        assertFalse(completeness.hasPerFileFingerprintIssues)

        assertEquals(s1.id, scanRepository.getLatestSessionForFolder(folderIdA)?.id)
        assertEquals(s1.id, scanRepository.getLatestReliableInventorySessionForFolder(folderIdA)?.id)

        val stats = scanRepository.getFolderStats(folderIdA)
        assertEquals(FolderInventoryStatsSource.RELIABLE_INVENTORY, stats.source)
        assertEquals(s1.id, stats.sourceSessionId)
        assertTrue(stats.hasReliableInventory)
        assertEquals(1, stats.fileCount)
        assertEquals(8L, stats.totalKnownBytes)
    }

    @Test
    fun test2_DisabledButAccessibleFolderIsSkippedDuringScan() = runBlocking {
        insertFolder(folderIdA, treeUriA, "FolderA", enabled = true, accessible = true, addedTimestamp = 1000L)
        insertFolder(folderIdB, treeUriB, "FolderB", enabled = false, accessible = true, addedTimestamp = 2000L)

        addFile(treeUriA, rootDocA, "doc:a1", "a1.txt", "alpha".toByteArray())
        addFile(treeUriB, rootDocB, "doc:b1", "b1.txt", "beta".toByteArray())

        val s1 = runAndAwaitSession(ScanSessionStatus.COMPLETED)

        assertTrue(database.scannedDocumentDao().wasFolderScannedInSession(s1.id, folderIdA))
        assertFalse(
            "La cartella disabilitata non deve essere scansionata anche se accessibile",
            database.scannedDocumentDao().wasFolderScannedInSession(s1.id, folderIdB)
        )
        assertEquals(1, database.fileFingerprintDao().countByFolder(folderIdA))
        assertEquals(0, database.fileFingerprintDao().countByFolder(folderIdB))

        val compB = scanRepository.evaluateFolderScanCompleteness(s1.id, folderIdB)
        assertEquals(FolderScanCompletenessReason.FOLDER_NOT_SCANNED_IN_SESSION, compB.reason)
        assertFalse(compB.canClassifyMissingLocally)
    }

    @Test
    fun test3_EnabledButInaccessibleFolderIsSkippedWhileAccessibleScanned() = runBlocking {
        insertFolder(folderIdA, treeUriA, "FolderA", enabled = true, accessible = true, addedTimestamp = 1000L)
        insertFolder(folderIdB, treeUriB, "FolderB", enabled = true, accessible = false, addedTimestamp = 2000L)

        addFile(treeUriA, rootDocA, "doc:a1", "a1.txt", "alpha".toByteArray())
        addFile(treeUriB, rootDocB, "doc:b1", "b1.txt", "beta".toByteArray())

        val s1 = runAndAwaitSession(ScanSessionStatus.COMPLETED)

        assertTrue(database.scannedDocumentDao().wasFolderScannedInSession(s1.id, folderIdA))
        assertFalse(database.scannedDocumentDao().wasFolderScannedInSession(s1.id, folderIdB))

        val compB = scanRepository.evaluateFolderScanCompleteness(s1.id, folderIdB)
        assertEquals(FolderScanCompletenessReason.FOLDER_NOT_SCANNED_IN_SESSION, compB.reason)
        assertFalse(compB.canClassifyMissingLocally)

        // Una cartella abilitata ma inaccessibile NON deve risultare vuota affidabile
        val statsB = scanRepository.getFolderStats(folderIdB)
        assertEquals(FolderInventoryStatsSource.NO_RELIABLE_INVENTORY, statsB.source)
        assertFalse(statsB.hasReliableInventory)
        assertNull(statsB.sourceSessionId)
    }

    @Test
    fun test4_AllFoldersDisabledRejectsScanWithoutCreatingSession() = runBlocking {
        insertFolder(folderIdA, treeUriA, "FolderA", enabled = false, accessible = true)
        insertFolder(folderIdB, treeUriB, "FolderB", enabled = false, accessible = true)

        val result = scanRepository.startNewScan()
        assertTrue(result.isFailure)
        val message = result.exceptionOrNull()?.message.orEmpty()
        assertTrue("Messaggio atteso sulle cartelle disabilitate, ricevuto: $message", message.contains("disabilitat", ignoreCase = true))
        assertNull("Nessuna sessione deve essere creata", database.scanSessionDao().getLatestSession())
    }

    @Test
    fun test5_NoFoldersConfiguredAndAllEnabledInaccessibleReturnDistinctErrors() = runBlocking {
        // Caso 1: nessuna cartella configurata
        val emptyResult = scanRepository.startNewScan()
        assertTrue(emptyResult.isFailure)
        val emptyMsg = emptyResult.exceptionOrNull()?.message.orEmpty()
        assertTrue("Messaggio atteso per nessuna cartella configurata, ricevuto: $emptyMsg", emptyMsg.contains("configurat", ignoreCase = true))
        assertNull(database.scanSessionDao().getLatestSession())

        // Caso 2: cartella abilitata inaccessibile + cartella disabilitata accessibile
        insertFolder(folderIdA, treeUriA, "FolderA", enabled = true, accessible = false)
        insertFolder(folderIdB, treeUriB, "FolderB", enabled = false, accessible = true)

        val inaccessibleResult = scanRepository.startNewScan()
        assertTrue(inaccessibleResult.isFailure)
        val inaccessibleMsg = inaccessibleResult.exceptionOrNull()?.message.orEmpty()
        assertTrue(
            "Messaggio atteso su cartelle abilitate inaccessibili, ricevuto: $inaccessibleMsg",
            inaccessibleMsg.contains("accessibil", ignoreCase = true)
        )
        assertNull(database.scanSessionDao().getLatestSession())
    }

    @Test
    fun test6_PriorityAndEvictionProtectionDoNotFilterOrAlterScanSelection() = runBlocking {
        insertFolder(folderIdA, treeUriA, "FolderA", priority = Priority.ALTA, protectFromEviction = true, addedTimestamp = 1000L)
        insertFolder(folderIdB, treeUriB, "FolderB", priority = Priority.NORMALE, protectFromEviction = false, addedTimestamp = 2000L)
        insertFolder(folderIdC, treeUriC, "FolderC", priority = Priority.BASSA, protectFromEviction = true, addedTimestamp = 3000L)

        addFile(treeUriA, rootDocA, "doc:a1", "a1.txt", "aaa".toByteArray())
        addFile(treeUriB, rootDocB, "doc:b1", "b1.txt", "bbb".toByteArray())
        addFile(treeUriC, rootDocC, "doc:c1", "c1.txt", "ccc".toByteArray())

        val s1 = runAndAwaitSession(ScanSessionStatus.COMPLETED)

        for (fid in listOf(folderIdA, folderIdB, folderIdC)) {
            assertTrue("Cartella $fid deve essere scansionata", database.scannedDocumentDao().wasFolderScannedInSession(s1.id, fid))
            assertEquals(1, database.fileFingerprintDao().countByFolder(fid))
            val comp = scanRepository.evaluateFolderScanCompleteness(s1.id, fid)
            assertEquals(FolderScanCompletenessReason.COMPLETE, comp.reason)
            assertTrue(comp.isReliableInventory)
        }
    }

    @Test
    fun test7_PermissionRevokedDuringDiscoveryMarksFolderIncompleteAndPreservesFingerprints() = runBlocking {
        insertFolder(folderIdA, treeUriA, "FolderA", addedTimestamp = 1000L)
        insertFolder(folderIdB, treeUriB, "FolderB", addedTimestamp = 2000L)

        addFile(treeUriA, rootDocA, "doc:a1", "a1.txt", "a1".toByteArray())
        addFile(treeUriB, rootDocB, "doc:b1", "b1.txt", "b1".toByteArray())
        treeReader.addDirectory(treeUriB, rootDocB, "doc:b_sub", "sub")
        addFile(treeUriB, "doc:b_sub", "doc:b2", "b2.txt", "b2".toByteArray())

        // S1 sana: popola cache e inventario affidabile di A e B
        val s1 = runAndAwaitSession(ScanSessionStatus.COMPLETED)
        assertEquals(2, database.fileFingerprintDao().countByFolder(folderIdB))

        // S2: durante Discovery di B, il permesso SAF di B viene revocato prima di leggere la sottocartella
        treeReader.onDirectoryQueried = { parentId ->
            if (parentId == rootDocB) {
                permissionManager.simulateExternalRevocation(treeUriB)
            }
        }

        val s2 = runAndAwaitSession(ScanSessionStatus.COMPLETED_WITH_ERRORS)

        val compB = scanRepository.evaluateFolderScanCompleteness(s2.id, folderIdB)
        assertEquals(FolderScanCompletenessReason.PERMISSION_REVOKED_DURING_SESSION, compB.reason)
        assertFalse(compB.isReliableInventory)
        assertFalse(compB.canClassifyMissingLocally)
        assertTrue(compB.permissionRevokedErrorCount >= 1)
        assertTrue(compB.discoveryErrorCount >= 1)

        // La cache impronte di B e l'inventario affidabile S1 devono restare intatti
        assertEquals(2, database.fileFingerprintDao().countByFolder(folderIdB))
        assertEquals(s2.id, scanRepository.getLatestSessionForFolder(folderIdB)?.id)
        assertEquals(s1.id, scanRepository.getLatestReliableInventorySessionForFolder(folderIdB)?.id)

        // Cartella A rimane sana e affidabile anche in S2
        val compA = scanRepository.evaluateFolderScanCompleteness(s2.id, folderIdA)
        assertEquals(FolderScanCompletenessReason.COMPLETE, compA.reason)
        assertTrue(compA.isReliableInventory)
    }

    @Test
    fun test8_PermissionRevokedDuringFingerprintingInvalidatesReliability() = runBlocking {
        insertFolder(folderIdA, treeUriA, "FolderA", addedTimestamp = 1000L)
        insertFolder(folderIdB, treeUriB, "FolderB", addedTimestamp = 2000L)

        addFile(treeUriA, rootDocA, "doc:a1", "a1.txt", "a1".toByteArray())
        addFile(treeUriB, rootDocB, "doc:b1", "b1.txt", "b1-v1".toByteArray(), lastModified = 1000L)

        // S1 sana
        val s1 = runAndAwaitSession(ScanSessionStatus.COMPLETED)

        // S2: file B modificato (cache miss -> apre stream), permesso revocato appena prima del fingerprinting di B
        treeReader.clear()
        addFile(treeUriA, rootDocA, "doc:a1", "a1.txt", "a1".toByteArray())
        addFile(treeUriB, rootDocB, "doc:b1", "b1.txt", "b1-v2-changed".toByteArray(), lastModified = 2000L)
        val uriB1 = docUri(treeUriB, "doc:b1")
        contentReader.onOpenInputStream = { uri ->
            if (uri == uriB1) {
                permissionManager.simulateExternalRevocation(treeUriB)
                throw SecurityException("Permesso revocato durante apertura stream")
            }
        }

        val s2 = runAndAwaitSession(ScanSessionStatus.COMPLETED_WITH_ERRORS)

        val compB = scanRepository.evaluateFolderScanCompleteness(s2.id, folderIdB)
        assertEquals(FolderScanCompletenessReason.PERMISSION_REVOKED_DURING_SESSION, compB.reason)
        assertFalse(compB.isReliableInventory)
        assertFalse(compB.canClassifyMissingLocally)
        assertEquals(0, compB.discoveryErrorCount)
        assertEquals(1, compB.permissionRevokedErrorCount)
        assertEquals(1, compB.fingerprintingFailedCount)

        // L'ultimo inventario affidabile di B resta S1, non S2; fingerprint e statistiche affidabili preservati
        assertEquals(s2.id, scanRepository.getLatestSessionForFolder(folderIdB)?.id)
        assertEquals(s1.id, scanRepository.getLatestReliableInventorySessionForFolder(folderIdB)?.id)
        assertEquals(1, database.fileFingerprintDao().countByFolder(folderIdB))

        val statsB = scanRepository.getFolderStats(folderIdB)
        assertEquals(FolderInventoryStatsSource.RELIABLE_INVENTORY, statsB.source)
        assertEquals(s1.id, statsB.sourceSessionId)
        assertTrue(statsB.hasReliableInventory)
        assertEquals(1, statsB.fileCount)
    }

    @Test
    fun test9_CompleteDiscoveryFollowedByIncompleteDiscoveryPreservesReliableInventoryAndSeparatesLatestAttempt() = runBlocking {
        insertFolder(folderIdA, treeUriA, "FolderA", addedTimestamp = 1000L)
        insertFolder(folderIdB, treeUriB, "FolderB", addedTimestamp = 2000L)

        addFile(treeUriA, rootDocA, "doc:a1", "a1.txt", "a1".toByteArray())
        addFile(treeUriB, rootDocB, "doc:b1", "b1.txt", "b1".toByteArray())
        addFile(treeUriB, rootDocB, "doc:b2", "b2.txt", "b2".toByteArray())

        // S1: Discovery completa e affidabile di B (2 file)
        val s1 = runAndAwaitSession(ScanSessionStatus.COMPLETED)
        assertEquals(s1.id, scanRepository.getLatestReliableInventorySessionForFolder(folderIdB)?.id)

        // S2: Discovery incompleta di B (1 file + sottocartella illeggibile)
        treeReader.clear()
        addFile(treeUriA, rootDocA, "doc:a1", "a1.txt", "a1".toByteArray())
        addFile(treeUriB, rootDocB, "doc:b1", "b1.txt", "b1".toByteArray())
        treeReader.addDirectory(treeUriB, rootDocB, "doc:b_broken", "broken")
        treeReader.setDirectoryInaccessible(treeUriB, "doc:b_broken", IOException("Subdir illeggibile"))

        val s2 = runAndAwaitSession(ScanSessionStatus.COMPLETED_WITH_ERRORS)

        assertEquals(s2.id, scanRepository.getLatestSessionForFolder(folderIdB)?.id)
        assertEquals(s1.id, scanRepository.getLatestReliableInventorySessionForFolder(folderIdB)?.id)

        val compBInS2 = scanRepository.evaluateFolderScanCompleteness(s2.id, folderIdB)
        assertEquals(FolderScanCompletenessReason.DISCOVERY_ERRORS_PRESENT, compBInS2.reason)
        assertFalse(compBInS2.isReliableInventory)
        assertFalse(compBInS2.canClassifyMissingLocally)
        assertEquals(1, compBInS2.discoveryErrorCount)
    }

    @Test
    fun test10_ThreeSubsequentScansOfOnlyFolderAPreserveReliableInventoryOfFolderB() = runBlocking {
        insertFolder(folderIdA, treeUriA, "FolderA", addedTimestamp = 1000L)
        insertFolder(folderIdB, treeUriB, "FolderB", addedTimestamp = 2000L)

        addFile(treeUriA, rootDocA, "doc:a1", "a1.txt", "a1".toByteArray())
        addFile(treeUriB, rootDocB, "doc:b1", "b1.txt", "b1".toByteArray())
        addFile(treeUriB, rootDocB, "doc:b2", "b2.txt", "b2".toByteArray())

        // S1: inventario affidabile completo di B
        val s1 = runAndAwaitSession(ScanSessionStatus.COMPLETED)

        // S2: tentativo incompleto di B (Discovery con errore)
        treeReader.clear()
        addFile(treeUriA, rootDocA, "doc:a1", "a1.txt", "a1".toByteArray())
        addFile(treeUriB, rootDocB, "doc:b1", "b1.txt", "b1".toByteArray())
        treeReader.addDirectory(treeUriB, rootDocB, "doc:b_err", "broken")
        treeReader.setDirectoryInaccessible(treeUriB, "doc:b_err", IOException("Errore lettura"))
        val s2 = runAndAwaitSession(ScanSessionStatus.COMPLETED_WITH_ERRORS)

        // Disabilita B e lancia 4 scansioni successive della sola A (S3, S4, S5, S6)
        folderRepository.updateEnabled(folderIdB, false).getOrThrow()
        val s3 = runAndAwaitSession(ScanSessionStatus.COMPLETED)
        val s4 = runAndAwaitSession(ScanSessionStatus.COMPLETED)
        val s5 = runAndAwaitSession(ScanSessionStatus.COMPLETED)
        val s6 = runAndAwaitSession(ScanSessionStatus.COMPLETED)

        // S1 (ultimo inventario affidabile di B) e S2 (ultimo tentativo diagnostico di B) devono sopravvivere
        assertNotNull("S1 (inventario affidabile di B) deve essere conservata", database.scanSessionDao().getSessionById(s1.id))
        assertNotNull("S2 (ultimo tentativo di B) deve essere conservata", database.scanSessionDao().getSessionById(s2.id))
        assertEquals(s1.id, scanRepository.getLatestReliableInventorySessionForFolder(folderIdB)?.id)
        assertEquals(s2.id, scanRepository.getLatestSessionForFolder(folderIdB)?.id)

        // I documenti e i fingerprint di B in S1 restano intatti
        val reliableDocsB = database.scannedDocumentDao().getIncludedFilesForFolderInSession(s1.id, folderIdB)
        assertEquals(2, reliableDocsB.size)
        assertEquals(2, database.fileFingerprintDao().countByFolder(folderIdB))

        // La retention NON deve conservare indiscriminatamente tutte le sessioni obsolete della sola A (S3 e S4 eliminate)
        assertNull("S3 obsoleta di sola A deve essere eliminata dalla retention", database.scanSessionDao().getSessionById(s3.id))
        assertNull("S4 obsoleta di sola A deve essere eliminata dalla retention", database.scanSessionDao().getSessionById(s4.id))
        assertNotNull(database.scanSessionDao().getSessionById(s5.id))
        assertNotNull(database.scanSessionDao().getSessionById(s6.id))
    }

    @Test
    fun test11_FolderStatsNeverExposePartialSessionAndShowActiveProgressDuringRunningScan() = runBlocking {
        insertFolder(folderIdA, treeUriA, "FolderA", addedTimestamp = 1000L)
        insertFolder(folderIdB, treeUriB, "FolderB", addedTimestamp = 2000L)

        // Caso 1: B ha solo una sessione parziale (errore Discovery), nessun inventario affidabile precedente
        addFile(treeUriA, rootDocA, "doc:a1", "a1.txt", "a1".toByteArray())
        addFile(treeUriB, rootDocB, "doc:b1", "b1.txt", "b1".toByteArray())
        treeReader.addDirectory(treeUriB, rootDocB, "doc:b_err", "broken")
        treeReader.setDirectoryInaccessible(treeUriB, "doc:b_err", IOException("Subdir bloccata"))

        runAndAwaitSession(ScanSessionStatus.COMPLETED_WITH_ERRORS)

        val statsBNoReliable = scanRepository.getFolderStats(folderIdB)
        assertEquals(FolderInventoryStatsSource.NO_RELIABLE_INVENTORY, statsBNoReliable.source)
        assertFalse(statsBNoReliable.hasReliableInventory)
        assertNull(statsBNoReliable.sourceSessionId)
        assertEquals(0, statsBNoReliable.fileCount)

        // Caso 2: S2 completa e affidabile di B (2 file), poi S3 parziale (1 file + errore Discovery)
        treeReader.clear()
        addFile(treeUriA, rootDocA, "doc:a1", "a1.txt", "a1".toByteArray())
        addFile(treeUriB, rootDocB, "doc:b1", "b1.txt", "b1-payload".toByteArray())
        addFile(treeUriB, rootDocB, "doc:b2", "b2.txt", "b2-payload".toByteArray())
        val s2Reliable = runAndAwaitSession(ScanSessionStatus.COMPLETED)

        treeReader.clear()
        addFile(treeUriA, rootDocA, "doc:a1", "a1.txt", "a1".toByteArray())
        addFile(treeUriB, rootDocB, "doc:b1", "b1.txt", "b1-payload".toByteArray())
        treeReader.addDirectory(treeUriB, rootDocB, "doc:b_err2", "broken2")
        treeReader.setDirectoryInaccessible(treeUriB, "doc:b_err2", IOException("Subdir bloccata"))
        runAndAwaitSession(ScanSessionStatus.COMPLETED_WITH_ERRORS)

        val statsBAfterPartial = scanRepository.getFolderStats(folderIdB)
        assertEquals(FolderInventoryStatsSource.RELIABLE_INVENTORY, statsBAfterPartial.source)
        assertEquals(s2Reliable.id, statsBAfterPartial.sourceSessionId)
        assertTrue(statsBAfterPartial.hasReliableInventory)
        assertEquals("Le statistiche devono restare su S2 (2 file), mai sulla parziale (1 file)", 2, statsBAfterPartial.fileCount)

        // Caso 3: Durante una scansione RUNNING attiva di B, getFolderStats(B) espone ACTIVE_SCAN_IN_PROGRESS
        treeReader.clear()
        addFile(treeUriA, rootDocA, "doc:a1", "a1.txt", "a1".toByteArray())
        addFile(treeUriB, rootDocB, "doc:b1", "b1.txt", "b1-new".toByteArray(), lastModified = 9999L)
        val enteredBlocking = CountDownLatch(1)
        contentReader.setBlockingStream(docUri(treeUriB, "doc:b1"), onBlockedEntered = { enteredBlocking.countDown() })

        // Disabilita A così la scansione attiva riguarda solo B; A deve continuare a leggere il proprio inventario affidabile
        folderRepository.updateEnabled(folderIdA, false).getOrThrow()
        val runningSession = scanRepository.startNewScan().getOrThrow()
        assertTrue(enteredBlocking.await(5, TimeUnit.SECONDS))

        val statsBActive = scanRepository.getFolderStats(folderIdB)
        assertEquals(FolderInventoryStatsSource.ACTIVE_SCAN_IN_PROGRESS, statsBActive.source)
        assertEquals(runningSession.id, statsBActive.sourceSessionId)
        assertTrue(statsBActive.hasReliableInventory)
        assertEquals(1, statsBActive.fileCount)

        // A non partecipa alla scansione attiva: legge dal suo ultimo inventario affidabile
        val statsAWhileBRunning = scanRepository.getFolderStats(folderIdA)
        assertEquals(FolderInventoryStatsSource.RELIABLE_INVENTORY, statsAWhileBRunning.source)
        assertEquals(1, statsAWhileBRunning.fileCount)

        // Caso 4: Mette in pausa la scansione di B -> PAUSED NON deve restituire ACTIVE_SCAN_IN_PROGRESS
        scanRepository.pauseScan().getOrThrow()
        assertEquals(ScanSessionStatus.PAUSED.name, database.scanSessionDao().getSessionById(runningSession.id)?.status)

        val statsBWhilePaused = scanRepository.getFolderStats(folderIdB)
        assertEquals(FolderInventoryStatsSource.RELIABLE_INVENTORY, statsBWhilePaused.source)
        assertEquals(s2Reliable.id, statsBWhilePaused.sourceSessionId)
        assertTrue(statsBWhilePaused.hasReliableInventory)
        assertEquals(2, statsBWhilePaused.fileCount)

        scanRepository.cancelScan().getOrThrow()

        // Dopo cancel: B resta sull'ultimo inventario affidabile S2
        val statsBAfterCancel = scanRepository.getFolderStats(folderIdB)
        assertEquals(FolderInventoryStatsSource.RELIABLE_INVENTORY, statsBAfterCancel.source)
        assertEquals(s2Reliable.id, statsBAfterCancel.sourceSessionId)
        assertEquals(2, statsBAfterCancel.fileCount)

        // Caso 5: Sessione RUNNING orfana rimasta nel DB dopo un crash (nessun job vivo) -> mai ACTIVE_SCAN_IN_PROGRESS
        val orphanRunningId = "sess-orphan-running"
        database.scanSessionDao().insertSession(
            ScanSessionEntity(
                id = orphanRunningId,
                status = ScanSessionStatus.RUNNING.name,
                scanPhase = ScanPhase.DISCOVERY.name
            )
        )
        database.scannedDocumentDao().insertDocument(
            com.androidbackup.app.data.local.entity.ScannedDocumentEntity(
                id = "orphan-root-b",
                scanSessionId = orphanRunningId,
                backupFolderId = folderIdB,
                documentId = rootDocB,
                documentUri = treeUriB.toString(),
                relativePath = "",
                displayName = "FolderB",
                mimeType = "vnd.android.document/directory",
                isDirectory = true,
                isExcluded = false,
                fingerprintStatus = FingerprintStatus.NOT_REQUIRED.name
            )
        )

        val statsBWithOrphanRunning = scanRepository.getFolderStats(folderIdB)
        assertEquals(FolderInventoryStatsSource.RELIABLE_INVENTORY, statsBWithOrphanRunning.source)
        assertEquals(s2Reliable.id, statsBWithOrphanRunning.sourceSessionId)
        assertTrue(statsBWithOrphanRunning.hasReliableInventory)
        assertEquals(2, statsBWithOrphanRunning.fileCount)
    }

    @Test
    fun test12_EmptyReliableFolderIsExplicitlyDistinguishableFromNeverScannedFolder() = runBlocking {
        // FolderA: abilitata e accessibile ma vuota (0 file)
        insertFolder(folderIdA, treeUriA, "EmptyFolderA", enabled = true, accessible = true, addedTimestamp = 1000L)
        // FolderB: disabilitata -> mai scansionata
        insertFolder(folderIdB, treeUriB, "NeverScannedB", enabled = false, accessible = true, addedTimestamp = 2000L)

        val s1 = runAndAwaitSession(ScanSessionStatus.COMPLETED)

        val statsA = scanRepository.getFolderStats(folderIdA)
        assertEquals(FolderInventoryStatsSource.RELIABLE_INVENTORY, statsA.source)
        assertTrue(statsA.hasReliableInventory)
        assertEquals(s1.id, statsA.sourceSessionId)
        assertEquals(0, statsA.fileCount)
        assertEquals(0L, statsA.totalKnownBytes)

        val compA = scanRepository.evaluateFolderScanCompleteness(s1.id, folderIdA)
        assertEquals(FolderScanCompletenessReason.COMPLETE, compA.reason)
        assertTrue(compA.isReliableInventory)
        assertTrue(compA.canClassifyMissingLocally)

        val statsB = scanRepository.getFolderStats(folderIdB)
        assertEquals(FolderInventoryStatsSource.NO_RELIABLE_INVENTORY, statsB.source)
        assertFalse(statsB.hasReliableInventory)
        assertNull(statsB.sourceSessionId)
        assertEquals(0, statsB.fileCount)

        val compB = scanRepository.evaluateFolderScanCompleteness(s1.id, folderIdB)
        assertEquals(FolderScanCompletenessReason.FOLDER_NOT_SCANNED_IN_SESSION, compB.reason)
        assertFalse(compB.isReliableInventory)
        assertFalse(compB.canClassifyMissingLocally)
    }

    @Test
    fun test13_PerFileFingerprintingErrorsAreDistinguishableFromFolderDiscoveryErrors() = runBlocking {
        insertFolder(folderIdA, treeUriA, "FolderA", addedTimestamp = 1000L)
        insertFolder(folderIdB, treeUriB, "FolderB", addedTimestamp = 2000L)

        // FolderA: Discovery completamente pulita, ma 1 file con errore I/O in fingerprinting + 1 file virtuale UNSUPPORTED
        addFile(treeUriA, rootDocA, "doc:a_ok", "ok.txt", "ok-data".toByteArray())
        addFile(treeUriA, rootDocA, "doc:a_io", "broken_io.bin", "12345678".toByteArray())
        contentReader.setMidReadError(docUri(treeUriA, "doc:a_io"), "12345678".toByteArray(), failAfterBytes = 3L)
        addFile(
            treeUri = treeUriA,
            parentDocId = rootDocA,
            docId = "doc:a_virt",
            name = "virtual.gdoc",
            payload = ByteArray(0),
            flags = DocumentsContract.Document.FLAG_VIRTUAL_DOCUMENT
        )

        // FolderB: errore Discovery su sottocartella
        addFile(treeUriB, rootDocB, "doc:b_ok", "b_ok.txt", "b-data".toByteArray())
        treeReader.addDirectory(treeUriB, rootDocB, "doc:b_broken", "broken")
        treeReader.setDirectoryInaccessible(treeUriB, "doc:b_broken", IOException("Errore Discovery B"))

        val s1 = runAndAwaitSession(ScanSessionStatus.COMPLETED_WITH_ERRORS)

        // FolderA: inventario Discovery AFFIDABILE, ma con contatori per-file espliciti
        val compA = scanRepository.evaluateFolderScanCompleteness(s1.id, folderIdA)
        assertEquals(FolderScanCompletenessReason.COMPLETE, compA.reason)
        assertTrue(compA.isReliableInventory)
        assertTrue(compA.canClassifyMissingLocally)
        assertEquals(0, compA.discoveryErrorCount)
        assertEquals(0, compA.permissionRevokedErrorCount)
        assertEquals(1, compA.fingerprintingFailedCount)
        assertEquals(1, compA.unsupportedFileCount)
        assertTrue(compA.hasPerFileFingerprintIssues)
        assertEquals(s1.id, scanRepository.getLatestReliableInventorySessionForFolder(folderIdA)?.id)

        val statsA = scanRepository.getFolderStats(folderIdA)
        assertEquals(FolderInventoryStatsSource.RELIABLE_INVENTORY, statsA.source)
        assertEquals(3, statsA.fileCount)
        assertEquals(1, statsA.fingerprintingFailedCount)
        assertEquals(1, statsA.unsupportedFileCount)

        // Verifica stato per singolo file: solo il file COMPUTED/REUSED_CACHE risulta verificato
        val docsA = database.scannedDocumentDao().getIncludedFilesForFolderInSession(s1.id, folderIdA)
        val okDoc = docsA.first { it.documentId == "doc:a_ok" }
        val ioDoc = docsA.first { it.documentId == "doc:a_io" }
        val virtDoc = docsA.first { it.documentId == "doc:a_virt" }
        assertEquals(FingerprintStatus.COMPUTED, okDoc.parsedFingerprintStatus)
        assertTrue(okDoc.isFingerprintVerified)
        assertEquals(FingerprintStatus.FAILED, ioDoc.parsedFingerprintStatus)
        assertFalse(ioDoc.isFingerprintVerified)
        assertEquals(FingerprintStatus.UNSUPPORTED, virtDoc.parsedFingerprintStatus)
        assertFalse(virtDoc.isFingerprintVerified)

        // Verifica esplicita anche per PENDING (non verificato)
        val pendingDoc = okDoc.copy(
            id = "doc-pending-check",
            fingerprintStatus = FingerprintStatus.PENDING.name,
            sha256Hex = null
        )
        assertFalse(pendingDoc.isFingerprintVerified)

        // Seconda scansione incrementale: doc:a_ok riusa la cache -> REUSED_CACHE deve risultare verificato
        val s2 = runAndAwaitSession(ScanSessionStatus.COMPLETED_WITH_ERRORS)
        val docsAS2 = database.scannedDocumentDao().getIncludedFilesForFolderInSession(s2.id, folderIdA)
        val cachedOkDoc = docsAS2.first { it.documentId == "doc:a_ok" }
        assertEquals(FingerprintStatus.REUSED_CACHE, cachedOkDoc.parsedFingerprintStatus)
        assertTrue("REUSED_CACHE con sha256Hex valido deve risultare verificato", cachedOkDoc.isFingerprintVerified)

        // FolderB: errore Discovery invalida l'intera cartella
        val compB = scanRepository.evaluateFolderScanCompleteness(s1.id, folderIdB)
        assertEquals(FolderScanCompletenessReason.DISCOVERY_ERRORS_PRESENT, compB.reason)
        assertFalse(compB.isReliableInventory)
        assertFalse(compB.canClassifyMissingLocally)
        assertEquals(1, compB.discoveryErrorCount)
        assertNull(scanRepository.getLatestReliableInventorySessionForFolder(folderIdB))
    }

    @Test
    fun test14_CompletenessReasonFollowsDeterministicPrecedenceWhileComputingAllDiagnosticCounters() = runBlocking {
        // 1. SESSION_NOT_FOUND
        val missing = scanRepository.evaluateFolderScanCompleteness("no-such-session", folderIdA)
        assertEquals(FolderScanCompletenessReason.SESSION_NOT_FOUND, missing.reason)
        assertFalse(missing.canClassifyMissingLocally)

        // Prepara sessione sintetica con TUTTI i problemi simultanei per verificare precedenza + contatori sempre calcolati
        insertFolder(folderIdA, treeUriA, "FolderA")
        val sessionId = "sess-precedence"
        database.scanSessionDao().insertSession(
            ScanSessionEntity(
                id = sessionId,
                status = ScanSessionStatus.PAUSED.name,
                scanPhase = ScanPhase.DISCOVERY.name
            )
        )
        // Inserisce directory pendente, errore Discovery e errore PERMISSION_REVOKED (ma ancora SENZA riga radice)
        database.pendingDirectoryDao().insertDirectory(
            PendingDirectoryEntity(
                id = "pend-1",
                scanSessionId = sessionId,
                backupFolderId = folderIdA,
                treeUri = treeUriA.toString(),
                documentId = rootDocA,
                relativePath = ""
            )
        )
        database.scanErrorDao().insertErrors(
            listOf(
                ScanErrorEntity(
                    id = "err-disc",
                    scanSessionId = sessionId,
                    backupFolderId = folderIdA,
                    errorType = "DIRECTORY_READ_ERROR",
                    message = "err",
                    errorPhase = ScanErrorPhase.DISCOVERY.name,
                    severity = ScanErrorSeverity.ERROR.name
                ),
                ScanErrorEntity(
                    id = "err-perm",
                    scanSessionId = sessionId,
                    backupFolderId = folderIdA,
                    errorType = "PERMISSION_REVOKED",
                    message = "revoked",
                    errorPhase = ScanErrorPhase.FINGERPRINTING.name,
                    severity = ScanErrorSeverity.ERROR.name
                )
            )
        )

        // Inserisce anche file FAILED e UNSUPPORTED per verificare che i relativi contatori vengano sempre calcolati
        database.scannedDocumentDao().insertDocuments(
            listOf(
                com.androidbackup.app.data.local.entity.ScannedDocumentEntity(
                    id = "doc-prec-failed",
                    scanSessionId = sessionId,
                    backupFolderId = folderIdA,
                    documentId = "doc:prec_failed",
                    documentUri = docUri(treeUriA, "doc:prec_failed").toString(),
                    relativePath = "failed.bin",
                    displayName = "failed.bin",
                    isDirectory = false,
                    isExcluded = false,
                    fingerprintStatus = FingerprintStatus.FAILED.name
                ),
                com.androidbackup.app.data.local.entity.ScannedDocumentEntity(
                    id = "doc-prec-unsupported",
                    scanSessionId = sessionId,
                    backupFolderId = folderIdA,
                    documentId = "doc:prec_unsupported",
                    documentUri = docUri(treeUriA, "doc:prec_unsupported").toString(),
                    relativePath = "virtual.gdoc",
                    displayName = "virtual.gdoc",
                    isDirectory = false,
                    isExcluded = false,
                    fingerprintStatus = FingerprintStatus.UNSUPPORTED.name
                )
            )
        )

        // 2. SESSION_NOT_FINALIZED vince, ma tutti i contatori diagnostici sono comunque popolati
        val rNotFinalized = scanRepository.evaluateFolderScanCompleteness(sessionId, folderIdA)
        assertEquals(FolderScanCompletenessReason.SESSION_NOT_FINALIZED, rNotFinalized.reason)
        assertFalse(rNotFinalized.wasScannedInSession)
        assertEquals(1, rNotFinalized.pendingDirectoryCount)
        assertEquals(1, rNotFinalized.discoveryErrorCount)
        assertEquals(1, rNotFinalized.permissionRevokedErrorCount)
        assertEquals(1, rNotFinalized.fingerprintingFailedCount)
        assertEquals(1, rNotFinalized.unsupportedFileCount)

        // 2b. Verifica comportamento fail-closed con valore scan_phase non riconosciuto nel DB
        database.scanSessionDao().updatePhase(sessionId, "INVALID_PHASE_VALUE")
        database.scanSessionDao().updateStatus(sessionId, ScanSessionStatus.COMPLETED.name)
        val rCorruptPhase = scanRepository.evaluateFolderScanCompleteness(sessionId, folderIdA)
        assertEquals(FolderScanCompletenessReason.SESSION_NOT_FINALIZED, rCorruptPhase.reason)
        assertFalse(rCorruptPhase.canClassifyMissingLocally)
        assertEquals(1, rCorruptPhase.fingerprintingFailedCount)
        assertEquals(1, rCorruptPhase.unsupportedFileCount)

        // 3. Finalizza la sessione (senza riga radice) -> vince FOLDER_NOT_SCANNED_IN_SESSION, contatori ancora popolati
        database.scanSessionDao().updatePhase(sessionId, ScanPhase.COMPLETED.name)
        database.scanSessionDao().updateStatus(sessionId, ScanSessionStatus.COMPLETED_WITH_ERRORS.name)
        val rNotScanned = scanRepository.evaluateFolderScanCompleteness(sessionId, folderIdA)
        assertEquals(FolderScanCompletenessReason.FOLDER_NOT_SCANNED_IN_SESSION, rNotScanned.reason)
        assertEquals(1, rNotScanned.pendingDirectoryCount)
        assertEquals(1, rNotScanned.discoveryErrorCount)
        assertEquals(1, rNotScanned.permissionRevokedErrorCount)
        assertEquals(1, rNotScanned.fingerprintingFailedCount)
        assertEquals(1, rNotScanned.unsupportedFileCount)

        // 4. Aggiunge riga radice -> vince PERMISSION_REVOKED_DURING_SESSION su PENDING e DISCOVERY
        database.scannedDocumentDao().insertDocument(
            com.androidbackup.app.data.local.entity.ScannedDocumentEntity(
                id = "root-a",
                scanSessionId = sessionId,
                backupFolderId = folderIdA,
                documentId = rootDocA,
                documentUri = treeUriA.toString(),
                relativePath = "",
                displayName = "FolderA",
                mimeType = "vnd.android.document/directory",
                isDirectory = true,
                isExcluded = false,
                fingerprintStatus = FingerprintStatus.NOT_REQUIRED.name
            )
        )
        val rPerm = scanRepository.evaluateFolderScanCompleteness(sessionId, folderIdA)
        assertEquals(FolderScanCompletenessReason.PERMISSION_REVOKED_DURING_SESSION, rPerm.reason)
        assertTrue(rPerm.wasScannedInSession)
        assertEquals(1, rPerm.pendingDirectoryCount)
        assertEquals(1, rPerm.discoveryErrorCount)
        assertEquals(1, rPerm.permissionRevokedErrorCount)
        assertEquals(1, rPerm.fingerprintingFailedCount)
        assertEquals(1, rPerm.unsupportedFileCount)

        // 5. Rimuove PERMISSION_REVOKED -> vince PENDING_DIRECTORIES_REMAINING su DISCOVERY_ERRORS_PRESENT
        database.scanErrorDao().deleteErrorsBySession(sessionId)
        database.scanErrorDao().insertError(
            ScanErrorEntity(
                id = "err-disc-only",
                scanSessionId = sessionId,
                backupFolderId = folderIdA,
                errorType = "DIRECTORY_READ_ERROR",
                message = "err",
                errorPhase = ScanErrorPhase.DISCOVERY.name,
                severity = ScanErrorSeverity.ERROR.name
            )
        )
        val rPending = scanRepository.evaluateFolderScanCompleteness(sessionId, folderIdA)
        assertEquals(FolderScanCompletenessReason.PENDING_DIRECTORIES_REMAINING, rPending.reason)
        assertEquals(1, rPending.pendingDirectoryCount)
        assertEquals(1, rPending.discoveryErrorCount)
        assertEquals(0, rPending.permissionRevokedErrorCount)
        assertEquals(1, rPending.fingerprintingFailedCount)
        assertEquals(1, rPending.unsupportedFileCount)

        // 6. Rimuove pending directory -> vince DISCOVERY_ERRORS_PRESENT
        database.pendingDirectoryDao().clearPendingForSession(sessionId)
        val rDiscovery = scanRepository.evaluateFolderScanCompleteness(sessionId, folderIdA)
        assertEquals(FolderScanCompletenessReason.DISCOVERY_ERRORS_PRESENT, rDiscovery.reason)
        assertEquals(0, rDiscovery.pendingDirectoryCount)
        assertEquals(1, rDiscovery.discoveryErrorCount)
        assertEquals(1, rDiscovery.fingerprintingFailedCount)
        assertEquals(1, rDiscovery.unsupportedFileCount)

        // 7. Rimuove errore Discovery -> COMPLETE (con contatori per-file comunque presenti)
        database.scanErrorDao().deleteErrorsBySession(sessionId)
        val rComplete = scanRepository.evaluateFolderScanCompleteness(sessionId, folderIdA)
        assertEquals(FolderScanCompletenessReason.COMPLETE, rComplete.reason)
        assertTrue(rComplete.isReliableInventory)
        assertTrue(rComplete.canClassifyMissingLocally)
        assertEquals(1, rComplete.fingerprintingFailedCount)
        assertEquals(1, rComplete.unsupportedFileCount)
        assertTrue(rComplete.hasPerFileFingerprintIssues)
    }

    @Test
    fun test15_RemovedFolderFollowsRemoveBehaviorAndStopsPinningOldSessions() = runBlocking {
        insertFolder(folderIdA, treeUriA, "FolderA", addedTimestamp = 1000L)
        insertFolder(folderIdB, treeUriB, "FolderB", addedTimestamp = 2000L)

        addFile(treeUriA, rootDocA, "doc:a1", "a1.txt", "a1".toByteArray())
        addFile(treeUriB, rootDocB, "doc:b1", "b1.txt", "b1".toByteArray())

        val s1 = runAndAwaitSession(ScanSessionStatus.COMPLETED)
        assertEquals(1, database.fileFingerprintDao().countByFolder(folderIdB))

        // Rimuove esplicitamente B tramite FolderRepository.removeFolder()
        folderRepository.removeFolder(folderIdB).getOrThrow()
        assertEquals(0, database.fileFingerprintDao().countByFolder(folderIdB))
        assertFalse(permissionManager.hasPersistedReadPermission(treeUriB))

        // 3 scansioni successive di A: S1 non è più bloccata da B (non più configurata) e viene pulita
        val s2 = runAndAwaitSession(ScanSessionStatus.COMPLETED)
        val s3 = runAndAwaitSession(ScanSessionStatus.COMPLETED)
        val s4 = runAndAwaitSession(ScanSessionStatus.COMPLETED)

        assertNull("S1 non deve restare bloccata dopo la rimozione esplicita di B", database.scanSessionDao().getSessionById(s1.id))
        assertNull(database.scanSessionDao().getSessionById(s2.id))
        assertNotNull(database.scanSessionDao().getSessionById(s3.id))
        assertNotNull(database.scanSessionDao().getSessionById(s4.id))
    }
}
