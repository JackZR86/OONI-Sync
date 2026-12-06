package com.androidbackup.app.data.drive

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.SocketTimeoutException

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class HttpDriveFolderClientTest {

    private class FakeHttpConnectionHandle(
        private val statusCode: Int,
        private val body: String = "",
        private val errorBody: String? = null,
        private val exceptionOnResponseCode: IOException? = null
    ) : HttpConnectionHandle {
        var requestedUrl: String? = null
        var requestedMethod: String? = null
        val requestHeaders = mutableMapOf<String, String>()
        var doOutputFlag: Boolean = false
        val capturedOutputStream = ByteArrayOutputStream()

        override fun setRequestMethod(method: String) {
            requestedMethod = method
        }

        override fun setConnectTimeout(timeoutMs: Int) {}
        override fun setReadTimeout(timeoutMs: Int) {}
        override fun setUseCaches(useCaches: Boolean) {}

        override fun setRequestProperty(key: String, value: String) {
            requestHeaders[key] = value
        }

        override fun setDoOutput(doOutput: Boolean) {
            doOutputFlag = doOutput
        }

        override fun getOutputStream(): java.io.OutputStream = capturedOutputStream

        override fun getResponseCode(): Int {
            exceptionOnResponseCode?.let { throw it }
            return statusCode
        }

        override fun getInputStream(): InputStream = ByteArrayInputStream(body.toByteArray())

        override fun getErrorStream(): InputStream? {
            return errorBody?.let { ByteArrayInputStream(it.toByteArray()) }
        }

        override fun disconnect() {}
    }

    @Test
    fun listRootFolderMatches_includesSharedWithMeFalseInQueryAndParsesActiveAndTrashedFolders() = runTest {
        var openedUrl: String? = null
        val handle = FakeHttpConnectionHandle(
            statusCode = 200,
            body = """
                {
                  "files": [
                    {
                      "id": "folder-1",
                      "name": "OONI-Sync",
                      "mimeType": "application/vnd.google-apps.folder",
                      "trashed": false,
                      "appProperties": { "ooniSyncRole": "backup-root-v1" }
                    },
                    {
                      "id": "folder-2",
                      "name": "OONI-Sync-Old",
                      "mimeType": "application/vnd.google-apps.folder",
                      "trashed": true,
                      "appProperties": { "ooniSyncRole": "backup-root-v1" }
                    }
                  ]
                }
            """.trimIndent()
        )

        val client = HttpDriveFolderClient(
            connectionFactory = { url ->
                openedUrl = url
                handle
            },
            ioDispatcher = UnconfinedTestDispatcher(testScheduler)
        )

        val matches = client.listRootFolderMatches("valid-token")

        assertNotNull(openedUrl)
        assertTrue(openedUrl!!.contains("sharedWithMe"))
        assertEquals(2, matches.size)
        assertEquals("folder-1", matches[0].id)
        assertFalse(matches[0].trashed)
        assertEquals("folder-2", matches[1].id)
        assertTrue(matches[1].trashed)
    }

    @Test
    fun listRootFolderMatches_manualFolderWithoutAppProperties_isNotMatchedByQuery() = runTest {
        // Query server-side drive API filters by appProperties
        val handle = FakeHttpConnectionHandle(
            statusCode = 200,
            body = """{ "files": [] }"""
        )
        val client = HttpDriveFolderClient(
            connectionFactory = { handle },
            ioDispatcher = UnconfinedTestDispatcher(testScheduler)
        )

        val matches = client.listRootFolderMatches("valid-token")
        assertTrue(matches.isEmpty())
    }

    @Test
    fun listRootFolderMatches_renamedOrMovedFolderWithAppProperties_isMatched() = runTest {
        val handle = FakeHttpConnectionHandle(
            statusCode = 200,
            body = """
                {
                  "files": [
                    {
                      "id": "folder-renamed",
                      "name": "OONI-Sync-RenamedByConsumer",
                      "mimeType": "application/vnd.google-apps.folder",
                      "trashed": false,
                      "appProperties": { "ooniSyncRole": "backup-root-v1" }
                    }
                  ]
                }
            """.trimIndent()
        )
        val client = HttpDriveFolderClient(
            connectionFactory = { handle },
            ioDispatcher = UnconfinedTestDispatcher(testScheduler)
        )

        val matches = client.listRootFolderMatches("valid-token")
        assertEquals(1, matches.size)
        assertEquals("folder-renamed", matches[0].id)
        assertEquals("OONI-Sync-RenamedByConsumer", matches[0].name)
    }

    @Test
    fun listRootFolderMatches_handlesPaginationWithPageToken() = runTest {
        val urlsOpened = mutableListOf<String>()
        val handle1 = FakeHttpConnectionHandle(
            statusCode = 200,
            body = """
                {
                  "nextPageToken": "token-page-2",
                  "files": [
                    {
                      "id": "p1-f1",
                      "mimeType": "application/vnd.google-apps.folder",
                      "trashed": false,
                      "appProperties": { "ooniSyncRole": "backup-root-v1" }
                    }
                  ]
                }
            """.trimIndent()
        )
        val handle2 = FakeHttpConnectionHandle(
            statusCode = 200,
            body = """
                {
                  "files": [
                    {
                      "id": "p2-f2",
                      "mimeType": "application/vnd.google-apps.folder",
                      "trashed": false,
                      "appProperties": { "ooniSyncRole": "backup-root-v1" }
                    }
                  ]
                }
            """.trimIndent()
        )

        val client = HttpDriveFolderClient(
            connectionFactory = { url ->
                urlsOpened.add(url)
                if (url.contains("pageToken=token-page-2")) handle2 else handle1
            },
            ioDispatcher = UnconfinedTestDispatcher(testScheduler)
        )

        val matches = client.listRootFolderMatches("valid-token")

        assertEquals(2, urlsOpened.size)
        assertTrue(urlsOpened[1].contains("pageToken=token-page-2"))
        assertEquals(2, matches.size)
        assertEquals("p1-f1", matches[0].id)
        assertEquals("p2-f2", matches[1].id)
    }

    @Test
    fun listRootFolderMatches_duplicatePageTokenLoop_throwsIncompleteSearchError() = runTest {
        val handleLoop = FakeHttpConnectionHandle(
            statusCode = 200,
            body = """
                {
                  "nextPageToken": "loop-token",
                  "files": [
                    {
                      "id": "f1",
                      "mimeType": "application/vnd.google-apps.folder",
                      "trashed": false
                    }
                  ]
                }
            """.trimIndent()
        )

        val client = HttpDriveFolderClient(
            connectionFactory = { handleLoop },
            ioDispatcher = UnconfinedTestDispatcher(testScheduler)
        )

        try {
            client.listRootFolderMatches("valid-token")
            fail("Attesa IncompleteSearchError per token di paginazione duplicato")
        } catch (e: DriveFolderException.IncompleteSearchError) {
            assertTrue(e.message!!.contains("Token di paginazione duplicato"))
        }
    }

    @Test
    fun listRootFolderMatches_incompleteSearchFlagTrue_throwsIncompleteSearchError() = runTest {
        val handle = FakeHttpConnectionHandle(
            statusCode = 200,
            body = """
                {
                  "incompleteSearch": true,
                  "files": []
                }
            """.trimIndent()
        )
        val client = HttpDriveFolderClient(
            connectionFactory = { handle },
            ioDispatcher = UnconfinedTestDispatcher(testScheduler)
        )

        try {
            client.listRootFolderMatches("valid-token")
            fail("Attesa IncompleteSearchError per incompleteSearch=true")
        } catch (e: DriveFolderException.IncompleteSearchError) {
            assertTrue(e.message!!.contains("incompleteSearch=true"))
        }
    }

    @Test
    fun listRootFolderMatches_incompleteSearchNull_throwsMalformedResponse() = runTest {
        val handle = FakeHttpConnectionHandle(
            statusCode = 200,
            body = """
                {
                  "incompleteSearch": null,
                  "files": []
                }
            """.trimIndent()
        )
        val client = HttpDriveFolderClient(
            connectionFactory = { handle },
            ioDispatcher = UnconfinedTestDispatcher(testScheduler)
        )

        try {
            client.listRootFolderMatches("valid-token")
            fail("Attesa MalformedResponse per incompleteSearch=null")
        } catch (e: DriveFolderException.MalformedResponse) {
            assertTrue(e.message!!.contains("incompleteSearch"))
        }
    }

    @Test
    fun listRootFolderMatches_itemMissingMandatoryFields_throwsMalformedResponse() = runTest {
        val handle = FakeHttpConnectionHandle(
            statusCode = 200,
            body = """
                {
                  "files": [
                    {
                      "name": "Missing ID and mimeType"
                    }
                  ]
                }
            """.trimIndent()
        )
        val client = HttpDriveFolderClient(
            connectionFactory = { handle },
            ioDispatcher = UnconfinedTestDispatcher(testScheduler)
        )

        try {
            client.listRootFolderMatches("valid-token")
            fail("Attesa MalformedResponse per campi mancanti")
        } catch (e: DriveFolderException.MalformedResponse) {
            assertTrue(e.message!!.contains("campi obbligatori"))
        }
    }

    @Test
    fun createRootFolder_validResponse_parsesCreatedFolderMetadata() = runTest {
        val handle = FakeHttpConnectionHandle(
            statusCode = 200,
            body = """
                {
                  "id": "new-folder-123",
                  "name": "OONI-Sync",
                  "mimeType": "application/vnd.google-apps.folder",
                  "trashed": false,
                  "createdTime": "2026-11-27T10:00:00Z",
                  "appProperties": { "ooniSyncRole": "backup-root-v1" }
                }
            """.trimIndent()
        )
        val client = HttpDriveFolderClient(
            connectionFactory = { handle },
            ioDispatcher = UnconfinedTestDispatcher(testScheduler)
        )

        val created = client.createRootFolder("valid-token")

        assertEquals("new-folder-123", created.id)
        assertEquals("OONI-Sync", created.name)
        assertFalse(created.trashed)
        assertEquals("backup-root-v1", created.appProperties["ooniSyncRole"])
    }

    @Test
    fun createRootFolder_malformedOrMissingAppProperties_throwsMalformedResponse() = runTest {
        val handle = FakeHttpConnectionHandle(
            statusCode = 200,
            body = """
                {
                  "id": "new-folder-bad",
                  "name": "OONI-Sync",
                  "mimeType": "application/vnd.google-apps.folder",
                  "trashed": false,
                  "appProperties": {}
                }
            """.trimIndent()
        )
        val client = HttpDriveFolderClient(
            connectionFactory = { handle },
            ioDispatcher = UnconfinedTestDispatcher(testScheduler)
        )

        try {
            client.createRootFolder("valid-token")
            fail("Attesa MalformedResponse per marcatore mancante nella risposta POST")
        } catch (e: DriveFolderException.MalformedResponse) {
            assertTrue(e.message!!.contains("non conforme"))
        }
    }

    @Test
    fun listRootFolderMatches_filesFieldMissingOrNullOrWrongType_throwsMalformedResponse() = runTest {
        val handleMissing = FakeHttpConnectionHandle(200, """{}""")
        val client1 = HttpDriveFolderClient({ handleMissing }, UnconfinedTestDispatcher(testScheduler))
        try {
            client1.listRootFolderMatches("valid-token")
            fail("Attesa MalformedResponse per 'files' mancante")
        } catch (e: DriveFolderException.MalformedResponse) {
            assertTrue(e.message!!.contains("files"))
        }

        val handleNull = FakeHttpConnectionHandle(200, """{"files": null}""")
        val client2 = HttpDriveFolderClient({ handleNull }, UnconfinedTestDispatcher(testScheduler))
        try {
            client2.listRootFolderMatches("valid-token")
            fail("Attesa MalformedResponse per 'files' null")
        } catch (e: DriveFolderException.MalformedResponse) {
            assertTrue(e.message!!.contains("files"))
        }

        val handleWrongType = FakeHttpConnectionHandle(200, """{"files": "not-an-array"}""")
        val client3 = HttpDriveFolderClient({ handleWrongType }, UnconfinedTestDispatcher(testScheduler))
        try {
            client3.listRootFolderMatches("valid-token")
            fail("Attesa MalformedResponse per 'files' tipo errato")
        } catch (e: DriveFolderException.MalformedResponse) {
            assertTrue(e.message!!.contains("files"))
        }
    }

    @Test
    fun listRootFolderMatches_incompleteSearchWrongType_throwsMalformedResponse() = runTest {
        val handle = FakeHttpConnectionHandle(200, """{"incompleteSearch": "yes", "files": []}""")
        val client = HttpDriveFolderClient({ handle }, UnconfinedTestDispatcher(testScheduler))
        try {
            client.listRootFolderMatches("valid-token")
            fail("Attesa MalformedResponse per incompleteSearch non booleano")
        } catch (e: DriveFolderException.MalformedResponse) {
            assertTrue(e.message!!.contains("incompleteSearch"))
        }
    }

    @Test
    fun listRootFolderMatches_nextPageTokenWrongTypeOrBlank_throwsMalformedResponse() = runTest {
        val handleWrongType = FakeHttpConnectionHandle(200, """{"nextPageToken": 123, "files": []}""")
        val client1 = HttpDriveFolderClient({ handleWrongType }, UnconfinedTestDispatcher(testScheduler))
        try {
            client1.listRootFolderMatches("valid-token")
            fail("Attesa MalformedResponse per nextPageToken non stringa")
        } catch (e: DriveFolderException.MalformedResponse) {
            assertTrue(e.message!!.contains("nextPageToken"))
        }

        val handleBlank = FakeHttpConnectionHandle(200, """{"nextPageToken": "   ", "files": []}""")
        val client2 = HttpDriveFolderClient({ handleBlank }, UnconfinedTestDispatcher(testScheduler))
        try {
            client2.listRootFolderMatches("valid-token")
            fail("Attesa MalformedResponse per nextPageToken vuoto")
        } catch (e: DriveFolderException.MalformedResponse) {
            assertTrue(e.message!!.contains("nextPageToken"))
        }
    }

    @Test
    fun listRootFolderMatches_itemIdEmptyOrTrashedWrongType_throwsMalformedResponse() = runTest {
        val handleEmptyId = FakeHttpConnectionHandle(200, """{"files": [{"id": "", "mimeType": "application/vnd.google-apps.folder", "trashed": false}]}""")
        val client1 = HttpDriveFolderClient({ handleEmptyId }, UnconfinedTestDispatcher(testScheduler))
        try {
            client1.listRootFolderMatches("valid-token")
            fail("Attesa MalformedResponse per id vuoto")
        } catch (e: DriveFolderException.MalformedResponse) {
            assertTrue(e.message!!.contains("id"))
        }

        val handleTrashedString = FakeHttpConnectionHandle(200, """{"files": [{"id": "f1", "mimeType": "application/vnd.google-apps.folder", "trashed": "false"}]}""")
        val client2 = HttpDriveFolderClient({ handleTrashedString }, UnconfinedTestDispatcher(testScheduler))
        try {
            client2.listRootFolderMatches("valid-token")
            fail("Attesa MalformedResponse per trashed non booleano")
        } catch (e: DriveFolderException.MalformedResponse) {
            assertTrue(e.message!!.contains("trashed"))
        }
    }

    @Test
    fun createRootFolder_trashedFieldMissingOrNullOrWrongType_throwsMalformedResponse() = runTest {
        val handleMissing = FakeHttpConnectionHandle(200, """{"id": "f1", "name": "OONI-Sync", "mimeType": "application/vnd.google-apps.folder", "appProperties": {"ooniSyncRole": "backup-root-v1"}}""")
        val client1 = HttpDriveFolderClient({ handleMissing }, UnconfinedTestDispatcher(testScheduler))
        try {
            client1.createRootFolder("valid-token")
            fail("Attesa MalformedResponse per trashed mancante in POST")
        } catch (e: DriveFolderException.MalformedResponse) {
            assertTrue(e.message!!.contains("trashed"))
        }

        val handleWrongType = FakeHttpConnectionHandle(200, """{"id": "f1", "name": "OONI-Sync", "mimeType": "application/vnd.google-apps.folder", "trashed": "false", "appProperties": {"ooniSyncRole": "backup-root-v1"}}""")
        val client2 = HttpDriveFolderClient({ handleWrongType }, UnconfinedTestDispatcher(testScheduler))
        try {
            client2.createRootFolder("valid-token")
            fail("Attesa MalformedResponse per trashed non booleano in POST")
        } catch (e: DriveFolderException.MalformedResponse) {
            assertTrue(e.message!!.contains("trashed"))
        }
    }
}
