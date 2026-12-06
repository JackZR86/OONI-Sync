package com.androidbackup.app.data.drive

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class HttpDriveIdentityClientTest {

    private class FakeHttpConnectionHandle(
        private val statusCode: Int,
        private val body: String = "",
        private val errorBody: String? = null,
        private val exceptionOnResponseCode: IOException? = null
    ) : HttpConnectionHandle {
        var requestedMethod: String? = null
        var connectTimeoutMs: Int = -1
        var readTimeoutMs: Int = -1
        var useCachesFlag: Boolean? = null
        val requestHeaders = mutableMapOf<String, String>()
        var disconnected: Boolean = false

        var doOutputFlag: Boolean = false
        val capturedOutputStream = java.io.ByteArrayOutputStream()

        override fun setRequestMethod(method: String) {
            requestedMethod = method
        }

        override fun setConnectTimeout(timeoutMs: Int) {
            connectTimeoutMs = timeoutMs
        }

        override fun setReadTimeout(timeoutMs: Int) {
            readTimeoutMs = timeoutMs
        }

        override fun setUseCaches(useCaches: Boolean) {
            useCachesFlag = useCaches
        }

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

        override fun getInputStream(): InputStream =
            ByteArrayInputStream(body.toByteArray(StandardCharsets.UTF_8))

        override fun getErrorStream(): InputStream? =
            errorBody?.let { ByteArrayInputStream(it.toByteArray(StandardCharsets.UTF_8)) }

        override fun disconnect() {
            disconnected = true
        }
    }

    @Test
    fun fetchUserIdentity_200WithFullFields_parsesIdentityAndSetsBearerHeader() = runTest {
        val secretToken = "ya29.secret-test-token-123"
        val handle = FakeHttpConnectionHandle(
            statusCode = 200,
            body = """
                {
                  "user": {
                    "displayName": "Mario Rossi",
                    "emailAddress": "mario.rossi@example.com",
                    "permissionId": "12345678901234567890"
                  }
                }
            """.trimIndent()
        )
        var capturedUrl: String? = null
        val client = HttpDriveIdentityClient(
            connectionFactory = { url ->
                capturedUrl = url
                handle
            },
            ioDispatcher = UnconfinedTestDispatcher(testScheduler)
        )

        val identity = client.fetchUserIdentity(secretToken)

        assertEquals(HttpDriveIdentityClient.DRIVE_ABOUT_USER_URL, capturedUrl)
        assertEquals("GET", handle.requestedMethod)
        assertEquals(false, handle.useCachesFlag)
        assertEquals("Bearer $secretToken", handle.requestHeaders["Authorization"])
        assertEquals("application/json", handle.requestHeaders["Accept"])
        assertTrue(handle.disconnected)
        assertEquals("12345678901234567890", identity.permissionId)
        assertEquals("mario.rossi@example.com", identity.emailAddress)
        assertEquals("Mario Rossi", identity.displayName)
    }

    @Test
    fun fetchUserIdentity_200WithNullAndMissingOptionalFields_returnsKotlinNullNeverLiteralNull() = runTest {
        val handleWithJsonNulls = FakeHttpConnectionHandle(
            statusCode = 200,
            body = """
                {
                  "user": {
                    "displayName": null,
                    "emailAddress": null,
                    "permissionId": "perm-no-email"
                  }
                }
            """.trimIndent()
        )
        val client1 = HttpDriveIdentityClient(
            connectionFactory = { handleWithJsonNulls },
            ioDispatcher = UnconfinedTestDispatcher(testScheduler)
        )

        val identity1 = client1.fetchUserIdentity("valid-token")
        assertEquals("perm-no-email", identity1.permissionId)
        assertNull(identity1.emailAddress)
        assertNull(identity1.displayName)

        val handleWithOmittedFields = FakeHttpConnectionHandle(
            statusCode = 200,
            body = """{"user": {"permissionId": "perm-only", "emailAddress": "  "}}"""
        )
        val client2 = HttpDriveIdentityClient(
            connectionFactory = { handleWithOmittedFields },
            ioDispatcher = UnconfinedTestDispatcher(testScheduler)
        )

        val identity2 = client2.fetchUserIdentity("valid-token")
        assertEquals("perm-only", identity2.permissionId)
        assertNull(identity2.emailAddress)
        assertNull(identity2.displayName)
    }

    @Test
    fun fetchUserIdentity_missingPermissionId_throwsMissingPermissionId() = runTest {
        val handle = FakeHttpConnectionHandle(
            statusCode = 200,
            body = """{"user": {"displayName": "No Id", "emailAddress": "noid@example.com"}}"""
        )
        val client = HttpDriveIdentityClient(
            connectionFactory = { handle },
            ioDispatcher = UnconfinedTestDispatcher(testScheduler)
        )

        try {
            client.fetchUserIdentity("valid-token")
            fail("Avrebbe dovuto lanciare MissingPermissionId")
        } catch (_: DriveIdentityException.MissingPermissionId) {
            assertTrue(handle.disconnected)
        }
    }

    @Test
    fun fetchUserIdentity_malformedJson_throwsMalformedResponse() = runTest {
        val handle = FakeHttpConnectionHandle(statusCode = 200, body = "{not-json")
        val client = HttpDriveIdentityClient(
            connectionFactory = { handle },
            ioDispatcher = UnconfinedTestDispatcher(testScheduler)
        )

        try {
            client.fetchUserIdentity("valid-token")
            fail("Avrebbe dovuto lanciare MalformedResponse")
        } catch (_: DriveIdentityException.MalformedResponse) {
            assertTrue(handle.disconnected)
        }
    }

    @Test
    fun fetchUserIdentity_401And403And500_throwTypedExceptionsWithoutLeakingToken() = runTest {
        val secretToken = "ya29.super-secret-do-not-leak"

        val client401 = HttpDriveIdentityClient(
            connectionFactory = {
                FakeHttpConnectionHandle(401, errorBody = """{"error":{"message":"Invalid Credentials"}}""")
            },
            ioDispatcher = UnconfinedTestDispatcher(testScheduler)
        )
        try {
            client401.fetchUserIdentity(secretToken)
            fail("Atteso Unauthorized")
        } catch (e: DriveIdentityException.Unauthorized) {
            assertFalse(e.message.orEmpty().contains(secretToken))
        }

        val client403 = HttpDriveIdentityClient(
            connectionFactory = {
                FakeHttpConnectionHandle(403, errorBody = """{"error":{"message":"Insufficient Permission"}}""")
            },
            ioDispatcher = UnconfinedTestDispatcher(testScheduler)
        )
        try {
            client403.fetchUserIdentity(secretToken)
            fail("Atteso Forbidden")
        } catch (e: DriveIdentityException.Forbidden) {
            assertTrue(e.message.orEmpty().contains("Insufficient Permission"))
            assertFalse(e.message.orEmpty().contains(secretToken))
        }

        val client500 = HttpDriveIdentityClient(
            connectionFactory = {
                FakeHttpConnectionHandle(500, errorBody = """{"error":{"message":"Backend down"}}""")
            },
            ioDispatcher = UnconfinedTestDispatcher(testScheduler)
        )
        try {
            client500.fetchUserIdentity(secretToken)
            fail("Atteso HttpError")
        } catch (e: DriveIdentityException.HttpError) {
            assertEquals(500, e.statusCode)
            assertFalse(e.message.orEmpty().contains(secretToken))
        }
    }

    @Test
    fun fetchUserIdentity_timeoutAndIoError_throwTypedNetworkExceptions() = runTest {
        val timeoutClient = HttpDriveIdentityClient(
            connectionFactory = {
                FakeHttpConnectionHandle(0, exceptionOnResponseCode = SocketTimeoutException("timed out"))
            },
            ioDispatcher = UnconfinedTestDispatcher(testScheduler)
        )
        try {
            timeoutClient.fetchUserIdentity("token")
            fail("Atteso Timeout")
        } catch (_: DriveIdentityException.Timeout) {
            // ok
        }

        val ioClient = HttpDriveIdentityClient(
            connectionFactory = {
                FakeHttpConnectionHandle(0, exceptionOnResponseCode = IOException("network unreachable"))
            },
            ioDispatcher = UnconfinedTestDispatcher(testScheduler)
        )
        try {
            ioClient.fetchUserIdentity("token")
            fail("Atteso NetworkError")
        } catch (_: DriveIdentityException.NetworkError) {
            // ok
        }
    }

    @Test
    fun fetchUserIdentity_blankToken_throwsUnauthorizedWithoutOpeningConnection() = runTest {
        var opened = false
        val client = HttpDriveIdentityClient(
            connectionFactory = {
                opened = true
                FakeHttpConnectionHandle(200, "{}")
            },
            ioDispatcher = UnconfinedTestDispatcher(testScheduler)
        )

        try {
            client.fetchUserIdentity("   ")
            fail("Atteso Unauthorized")
        } catch (_: DriveIdentityException.Unauthorized) {
            assertFalse(opened)
        }
    }

    @Test
    fun fetchUserIdentity_200WithFullStorageQuota_parsesAllQuotaFields() = runTest {
        val handle = FakeHttpConnectionHandle(
            statusCode = 200,
            body = """
                {
                  "user": {
                    "permissionId": "perm-quota-full",
                    "emailAddress": "quota@example.com",
                    "displayName": "Quota User"
                  },
                  "storageQuota": {
                    "limit": "16106127360",
                    "usage": 8589934592,
                    "usageInDrive": 2147483648,
                    "usageInDriveTrash": 1073741824
                  }
                }
            """.trimIndent()
        )
        val client = HttpDriveIdentityClient(
            connectionFactory = { handle },
            ioDispatcher = UnconfinedTestDispatcher(testScheduler)
        )

        val identity = client.fetchUserIdentity("secret-token")

        assertEquals("perm-quota-full", identity.permissionId)
        assertNotNull(identity.storageQuota)
        assertFalse(identity.storageQuota!!.isUnlimited)
        assertEquals(16106127360L, identity.storageQuota?.limitBytes)
        assertEquals(8589934592L, identity.storageQuota?.usageBytes)
        assertEquals(2147483648L, identity.storageQuota?.usageInDriveBytes)
        assertEquals(1073741824L, identity.storageQuota?.usageInDriveTrashBytes)
    }

    @Test
    fun fetchUserIdentity_200WithUnlimitedStorageQuota_parsesNullLimit() = runTest {
        val handle = FakeHttpConnectionHandle(
            statusCode = 200,
            body = """
                {
                  "user": {
                    "permissionId": "perm-unlimited",
                    "emailAddress": "admin@enterprise.com"
                  },
                  "storageQuota": {
                    "usage": 50000000000,
                    "usageInDrive": 30000000000,
                    "usageInDriveTrash": 0
                  }
                }
            """.trimIndent()
        )
        val client = HttpDriveIdentityClient(
            connectionFactory = { handle },
            ioDispatcher = UnconfinedTestDispatcher(testScheduler)
        )

        val identity = client.fetchUserIdentity("valid-token")

        assertEquals("perm-unlimited", identity.permissionId)
        assertNotNull(identity.storageQuota)
        assertTrue(identity.storageQuota!!.isUnlimited)
        assertNull(identity.storageQuota?.limitBytes)
        assertEquals(50000000000L, identity.storageQuota?.usageBytes)
    }

    @Test
    fun fetchUserIdentity_200WithExplicitNullLimit_parsesNotUnlimitedAndNullLimit() = runTest {
        val handle = FakeHttpConnectionHandle(
            statusCode = 200,
            body = """
                {
                  "user": {
                    "permissionId": "perm-null-limit"
                  },
                  "storageQuota": {
                    "limit": null,
                    "usage": 8589934592,
                    "usageInDrive": 2147483648,
                    "usageInDriveTrash": 1073741824
                  }
                }
            """.trimIndent()
        )
        val client = HttpDriveIdentityClient(
            connectionFactory = { handle },
            ioDispatcher = UnconfinedTestDispatcher(testScheduler)
        )

        val identity = client.fetchUserIdentity("valid-token")

        assertEquals("perm-null-limit", identity.permissionId)
        assertNotNull(identity.storageQuota)
        assertFalse(identity.storageQuota!!.isUnlimited)
        assertNull(identity.storageQuota?.limitBytes)
        assertEquals(8589934592L, identity.storageQuota?.usageBytes)
        assertEquals(2147483648L, identity.storageQuota?.usageInDriveBytes)
        assertEquals(1073741824L, identity.storageQuota?.usageInDriveTrashBytes)
    }

    @Test
    fun fetchUserIdentity_200WithInvalidLimitVariations_handlesSafelyAndPreservesUsage() = runTest {
        // Negative limit
        val handleNeg = FakeHttpConnectionHandle(
            statusCode = 200,
            body = """
                {
                  "user": { "permissionId": "perm-neg" },
                  "storageQuota": {
                    "limit": -100,
                    "usage": 5000,
                    "usageInDrive": 3000,
                    "usageInDriveTrash": 1000
                  }
                }
            """.trimIndent()
        )
        val clientNeg = HttpDriveIdentityClient({ handleNeg }, UnconfinedTestDispatcher(testScheduler))
        val idNeg = clientNeg.fetchUserIdentity("valid-token")
        assertNotNull(idNeg.storageQuota)
        assertFalse(idNeg.storageQuota!!.isUnlimited)
        assertNull(idNeg.storageQuota?.limitBytes)
        assertEquals(5000L, idNeg.storageQuota?.usageBytes)
        assertEquals(3000L, idNeg.storageQuota?.usageInDriveBytes)
        assertEquals(1000L, idNeg.storageQuota?.usageInDriveTrashBytes)

        // Decimal limit
        val handleDec = FakeHttpConnectionHandle(
            statusCode = 200,
            body = """
                {
                  "user": { "permissionId": "perm-dec" },
                  "storageQuota": {
                    "limit": 12.34,
                    "usage": 5000
                  }
                }
            """.trimIndent()
        )
        val clientDec = HttpDriveIdentityClient({ handleDec }, UnconfinedTestDispatcher(testScheduler))
        val idDec = clientDec.fetchUserIdentity("valid-token")
        assertNotNull(idDec.storageQuota)
        assertFalse(idDec.storageQuota!!.isUnlimited)
        assertNull(idDec.storageQuota?.limitBytes)
        assertEquals(5000L, idDec.storageQuota?.usageBytes)

        // Non-numeric string limit
        val handleStr = FakeHttpConnectionHandle(
            statusCode = 200,
            body = """
                {
                  "user": { "permissionId": "perm-str" },
                  "storageQuota": {
                    "limit": "invalid-number",
                    "usage": 5000
                  }
                }
            """.trimIndent()
        )
        val clientStr = HttpDriveIdentityClient({ handleStr }, UnconfinedTestDispatcher(testScheduler))
        val idStr = clientStr.fetchUserIdentity("valid-token")
        assertNotNull(idStr.storageQuota)
        assertFalse(idStr.storageQuota!!.isUnlimited)
        assertNull(idStr.storageQuota?.limitBytes)
        assertEquals(5000L, idStr.storageQuota?.usageBytes)

        // Overflow unquoted numeric limit
        val handleOverflowNum = FakeHttpConnectionHandle(
            statusCode = 200,
            body = """
                {
                  "user": { "permissionId": "perm-overflow-num" },
                  "storageQuota": {
                    "limit": 9223372036854775808,
                    "usage": 5000
                  }
                }
            """.trimIndent()
        )
        val clientOverflowNum = HttpDriveIdentityClient({ handleOverflowNum }, UnconfinedTestDispatcher(testScheduler))
        val idOverflowNum = clientOverflowNum.fetchUserIdentity("valid-token")
        assertNotNull(idOverflowNum.storageQuota)
        assertFalse(idOverflowNum.storageQuota!!.isUnlimited)
        assertNull(idOverflowNum.storageQuota?.limitBytes)
        assertEquals(5000L, idOverflowNum.storageQuota?.usageBytes)

        // Overflow quoted string limit
        val handleOverflowStr = FakeHttpConnectionHandle(
            statusCode = 200,
            body = """
                {
                  "user": { "permissionId": "perm-overflow-str" },
                  "storageQuota": {
                    "limit": "9223372036854775808",
                    "usage": 5000
                  }
                }
            """.trimIndent()
        )
        val clientOverflowStr = HttpDriveIdentityClient({ handleOverflowStr }, UnconfinedTestDispatcher(testScheduler))
        val idOverflowStr = clientOverflowStr.fetchUserIdentity("valid-token")
        assertNotNull(idOverflowStr.storageQuota)
        assertFalse(idOverflowStr.storageQuota!!.isUnlimited)
        assertNull(idOverflowStr.storageQuota?.limitBytes)
        assertEquals(5000L, idOverflowStr.storageQuota?.usageBytes)
    }

    @Test
    fun fetchUserIdentity_200WithoutStorageQuota_parsesNullStorageQuota() = runTest {
        val handle = FakeHttpConnectionHandle(
            statusCode = 200,
            body = """
                {
                  "user": {
                    "permissionId": "perm-no-quota"
                  }
                }
            """.trimIndent()
        )
        val client = HttpDriveIdentityClient(
            connectionFactory = { handle },
            ioDispatcher = UnconfinedTestDispatcher(testScheduler)
        )

        val identity = client.fetchUserIdentity("valid-token")

        assertEquals("perm-no-quota", identity.permissionId)
        assertNull(identity.storageQuota)
    }

    @Test
    fun fetchUserIdentity_200WithLongMaxValueAndOverflow_handlesSafelyWithoutSaturation() = runTest {
        val handle = FakeHttpConnectionHandle(
            statusCode = 200,
            body = """
                {
                  "user": {
                    "permissionId": "perm-edge-cases"
                  },
                  "storageQuota": {
                    "limit": 9223372036854775807,
                    "usage": 9223372036854775808,
                    "usageInDrive": 12.34,
                    "usageInDriveTrash": "9223372036854775808"
                  }
                }
            """.trimIndent()
        )
        val client = HttpDriveIdentityClient(
            connectionFactory = { handle },
            ioDispatcher = UnconfinedTestDispatcher(testScheduler)
        )

        val identity = client.fetchUserIdentity("valid-token")

        assertEquals("perm-edge-cases", identity.permissionId)
        assertNotNull(identity.storageQuota)
        assertFalse(identity.storageQuota!!.isUnlimited)
        assertEquals(Long.MAX_VALUE, identity.storageQuota?.limitBytes)
        assertNull(identity.storageQuota?.usageBytes)
        assertNull(identity.storageQuota?.usageInDriveBytes)
        assertNull(identity.storageQuota?.usageInDriveTrashBytes)
    }
}
