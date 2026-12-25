package com.androidbackup.app.data.drive

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * Client per la ricerca e la creazione della cartella radice OONI-Sync su Google Drive API v3.
 */
interface DriveFolderClient {
    @Throws(DriveFolderException::class)
    suspend fun listRootFolderMatches(accessToken: String): List<DriveFolderMetadata>

    @Throws(DriveFolderException::class)
    suspend fun createRootFolder(accessToken: String): DriveFolderMetadata
}

class HttpDriveFolderClient(
    private val connectionFactory: HttpsConnectionFactory = DefaultHttpsConnectionFactory(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : DriveFolderClient {

    override suspend fun listRootFolderMatches(
        accessToken: String
    ): List<DriveFolderMetadata> = withContext(ioDispatcher) {
        if (accessToken.isBlank()) {
            throw DriveFolderException.Unauthorized("Access token assente per la ricerca cartella.")
        }

        val allMatches = mutableListOf<DriveFolderMetadata>()
        val seenPageTokens = mutableSetOf<String>()
        var pageToken: String? = null

        do {
            if (pageToken != null) {
                if (!seenPageTokens.add(pageToken)) {
                    throw DriveFolderException.IncompleteSearchError("Token di paginazione duplicato o ciclo rilevato da Google Drive API.")
                }
            }

            var connection: HttpConnectionHandle? = null
            try {
                val url = buildListUrl(pageToken)
                connection = connectionFactory.openConnection(url).apply {
                    setRequestMethod("GET")
                    setConnectTimeout(CONNECT_TIMEOUT_MS)
                    setReadTimeout(READ_TIMEOUT_MS)
                    setUseCaches(false)
                    setRequestProperty("Accept", "application/json")
                    setRequestProperty("Authorization", "Bearer $accessToken")
                }

                val statusCode = connection.getResponseCode()
                if (statusCode in 200..299) {
                    val responseBody = readBoundedUtf8(connection.getInputStream())
                    val pageResult = parseListResponse(responseBody)

                    if (pageResult.incompleteSearch) {
                        throw DriveFolderException.IncompleteSearchError("Risposta files.list marcata come incompleteSearch=true da Google Drive.")
                    }

                    allMatches.addAll(pageResult.files)
                    pageToken = pageResult.nextPageToken
                } else {
                    val errorBody = connection.getErrorStream()?.let { stream ->
                        runCatching { readBoundedUtf8(stream) }.getOrNull()
                    }
                    val sanitizedReason = errorBody?.let { extractApiErrorMessage(it) }
                    when (statusCode) {
                        401 -> throw DriveFolderException.Unauthorized()
                        403 -> throw DriveFolderException.Forbidden(
                            sanitizedReason?.let { "Accesso Google Drive negato (HTTP 403): $it" }
                                ?: "Accesso Google Drive negato (HTTP 403)."
                        )
                        else -> throw DriveFolderException.HttpError(
                            statusCode = statusCode,
                            message = sanitizedReason?.let { "Errore Google Drive API (HTTP $statusCode): $it" }
                                ?: "Errore Google Drive API (HTTP $statusCode)."
                        )
                    }
                }
            } catch (e: DriveFolderException) {
                throw e
            } catch (e: SocketTimeoutException) {
                throw DriveFolderException.Timeout(cause = e)
            } catch (e: IOException) {
                throw DriveFolderException.NetworkError(cause = e)
            } finally {
                runCatching { connection?.disconnect() }
            }
        } while (pageToken != null)

        allMatches
    }

    override suspend fun createRootFolder(
        accessToken: String
    ): DriveFolderMetadata = withContext(ioDispatcher) {
        if (accessToken.isBlank()) {
            throw DriveFolderException.Unauthorized("Access token assente per la creazione cartella.")
        }

        var connection: HttpConnectionHandle? = null
        try {
            val url = "$FILES_ENDPOINT?fields=$POST_RESPONSE_FIELDS"
            val payload = JSONObject().apply {
                put("name", FOLDER_NAME)
                put("mimeType", FOLDER_MIME_TYPE)
                put("appProperties", JSONObject().apply {
                    put(MARKER_KEY, MARKER_VALUE)
                })
            }.toString().toByteArray(StandardCharsets.UTF_8)

            connection = connectionFactory.openConnection(url).apply {
                setRequestMethod("POST")
                setConnectTimeout(CONNECT_TIMEOUT_MS)
                setReadTimeout(READ_TIMEOUT_MS)
                setUseCaches(false)
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                setRequestProperty("Authorization", "Bearer $accessToken")
                setDoOutput(true)
            }

            connection.getOutputStream().use { out ->
                out.write(payload)
                out.flush()
            }

            val statusCode = connection.getResponseCode()
            if (statusCode in 200..299) {
                val responseBody = readBoundedUtf8(connection.getInputStream())
                parseCreatedFolderResponse(responseBody)
            } else {
                val errorBody = connection.getErrorStream()?.let { stream ->
                    runCatching { readBoundedUtf8(stream) }.getOrNull()
                }
                val sanitizedReason = errorBody?.let { extractApiErrorMessage(it) }
                when (statusCode) {
                    401 -> throw DriveFolderException.Unauthorized()
                    403 -> throw DriveFolderException.Forbidden(
                        sanitizedReason?.let { "Accesso Google Drive negato (HTTP 403): $it" }
                            ?: "Accesso Google Drive negato (HTTP 403)."
                    )
                    else -> throw DriveFolderException.HttpError(
                        statusCode = statusCode,
                        message = sanitizedReason?.let { "Errore Google Drive API (HTTP $statusCode): $it" }
                            ?: "Errore Google Drive API (HTTP $statusCode)."
                    )
                }
            }
        } catch (e: DriveFolderException) {
            throw e
        } catch (e: SocketTimeoutException) {
            throw DriveFolderException.Timeout(cause = e)
        } catch (e: IOException) {
            throw DriveFolderException.NetworkError(cause = e)
        } finally {
            runCatching { connection?.disconnect() }
        }
    }

    private fun buildListUrl(pageToken: String?): String {
        val qQuery = "mimeType = '$FOLDER_MIME_TYPE' and appProperties has { key='$MARKER_KEY' and value='$MARKER_VALUE' }"
        val encodedQ = URLEncoder.encode(qQuery, "UTF-8")
        val encodedFields = URLEncoder.encode(LIST_RESPONSE_FIELDS, "UTF-8")

        val sb = StringBuilder(FILES_ENDPOINT)
            .append("?spaces=drive")
            .append("&corpora=user")
            .append("&pageSize=1000")
            .append("&q=").append(encodedQ)
            .append("&fields=").append(encodedFields)

        if (!pageToken.isNullOrBlank()) {
            sb.append("&pageToken=").append(URLEncoder.encode(pageToken, "UTF-8"))
        }
        return sb.toString()
    }

    private data class ListPageResult(
        val nextPageToken: String?,
        val incompleteSearch: Boolean,
        val files: List<DriveFolderMetadata>
    )

    private fun parseListResponse(jsonBody: String): ListPageResult {
        return try {
            val root = JSONObject(jsonBody)

            if (!root.has("files") || root.isNull("files") || root.opt("files") !is org.json.JSONArray) {
                throw DriveFolderException.MalformedResponse("Risposta files.list priva dell'array 'files' o tipo non valido.")
            }

            val incompleteSearch = if (root.has("incompleteSearch")) {
                if (root.isNull("incompleteSearch")) {
                    throw DriveFolderException.MalformedResponse("Campo 'incompleteSearch' con valore null.")
                }
                val rawInc = root.opt("incompleteSearch")
                if (rawInc !is Boolean) {
                    throw DriveFolderException.MalformedResponse("Campo 'incompleteSearch' con tipo non booleano.")
                }
                rawInc
            } else {
                false
            }

            val nextPageToken = if (root.has("nextPageToken") && !root.isNull("nextPageToken")) {
                val rawToken = root.opt("nextPageToken")
                if (rawToken !is String) {
                    throw DriveFolderException.MalformedResponse("Campo 'nextPageToken' con tipo non stringa.")
                }
                val trimmed = rawToken.trim()
                if (trimmed.isEmpty()) {
                    throw DriveFolderException.MalformedResponse("Campo 'nextPageToken' con valore vuoto o di soli spazi.")
                }
                trimmed
            } else {
                null
            }

            val filesArray = root.getJSONArray("files")
            val list = mutableListOf<DriveFolderMetadata>()

            for (i in 0 until filesArray.length()) {
                val item = filesArray.optJSONObject(i)
                    ?: throw DriveFolderException.MalformedResponse("Elemento dell'array 'files' non è un oggetto JSON valido.")

                if (!item.has("id") || item.isNull("id") || item.opt("id") !is String ||
                    !item.has("mimeType") || item.isNull("mimeType") || item.opt("mimeType") !is String ||
                    !item.has("trashed") || item.isNull("trashed") || item.opt("trashed") !is Boolean
                ) {
                    throw DriveFolderException.MalformedResponse("Elemento cartella restituito da Google Drive privo di campi obbligatori o di tipo non valido (id/mimeType/trashed).")
                }

                val id = item.getString("id").trim()
                if (id.isEmpty()) {
                    throw DriveFolderException.MalformedResponse("Elemento cartella restituito da Google Drive con 'id' vuoto.")
                }

                val mimeType = item.getString("mimeType")
                if (mimeType != FOLDER_MIME_TYPE) {
                    throw DriveFolderException.MalformedResponse("Elemento restituito con mimeType non conforme a cartella ($mimeType).")
                }

                if (!item.has("ownedByMe") || item.isNull("ownedByMe") || item.opt("ownedByMe") !is Boolean) {
                    throw DriveFolderException.MalformedResponse("Elemento cartella restituito da Google Drive privo di campo 'ownedByMe' o di tipo non booleano.")
                }
                val ownedByMe = item.getBoolean("ownedByMe")

                val sharedWithMeTime = if (item.has("sharedWithMeTime") && !item.isNull("sharedWithMeTime")) {
                    val rawSharedTime = item.opt("sharedWithMeTime")
                    if (rawSharedTime !is String) {
                        throw DriveFolderException.MalformedResponse("Campo 'sharedWithMeTime' con tipo non stringa.")
                    }
                    rawSharedTime.trim().takeIf { it.isNotEmpty() }
                } else {
                    null
                }

                if (!ownedByMe || sharedWithMeTime != null) {
                    continue
                }

                val appPropsMap = mutableMapOf<String, String>()
                val appPropsObj = item.optJSONObject("appProperties")
                if (appPropsObj != null) {
                    val keys = appPropsObj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        appPropsObj.optNullableNonBlankString(k)?.let { appPropsMap[k] = it }
                    }
                }

                list.add(
                    DriveFolderMetadata(
                        id = id,
                        name = item.optNullableNonBlankString("name") ?: FOLDER_NAME,
                        mimeType = mimeType,
                        trashed = item.getBoolean("trashed"),
                        createdTime = item.optNullableNonBlankString("createdTime"),
                        modifiedTime = item.optNullableNonBlankString("modifiedTime"),
                        webViewLink = item.optNullableNonBlankString("webViewLink"),
                        appProperties = appPropsMap
                    )
                )
            }

            ListPageResult(
                nextPageToken = nextPageToken,
                incompleteSearch = incompleteSearch,
                files = list
            )
        } catch (e: DriveFolderException) {
            throw e
        } catch (e: JSONException) {
            throw DriveFolderException.MalformedResponse("Risposta JSON files.list non valida.", e)
        }
    }

    private fun parseCreatedFolderResponse(jsonBody: String): DriveFolderMetadata {
        return try {
            val item = JSONObject(jsonBody)

            if (!item.has("trashed") || item.isNull("trashed") || item.opt("trashed") !is Boolean) {
                throw DriveFolderException.MalformedResponse("Risposta POST priva di campo 'trashed' o di tipo non booleano.")
            }

            val id = item.optNullableNonBlankString("id")
            val name = item.optNullableNonBlankString("name")
            val mimeType = item.optNullableNonBlankString("mimeType")
            val trashed = item.getBoolean("trashed")

            val appPropsMap = mutableMapOf<String, String>()
            val appPropsObj = item.optJSONObject("appProperties")
            if (appPropsObj != null) {
                val keys = appPropsObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    appPropsObj.optNullableNonBlankString(k)?.let { appPropsMap[k] = it }
                }
            }

            if (id.isNullOrBlank() || name != FOLDER_NAME || mimeType != FOLDER_MIME_TYPE || trashed || appPropsMap[MARKER_KEY] != MARKER_VALUE) {
                throw DriveFolderException.MalformedResponse("Risposta di creazione cartella non conforme ai metadati attesi.")
            }

            DriveFolderMetadata(
                id = id,
                name = name,
                mimeType = mimeType,
                trashed = trashed,
                createdTime = item.optNullableNonBlankString("createdTime"),
                modifiedTime = item.optNullableNonBlankString("modifiedTime"),
                webViewLink = item.optNullableNonBlankString("webViewLink"),
                appProperties = appPropsMap
            )
        } catch (e: DriveFolderException) {
            throw e
        } catch (e: JSONException) {
            throw DriveFolderException.MalformedResponse("Risposta JSON files.create non valida.", e)
        }
    }

    private fun extractApiErrorMessage(errorJson: String): String? {
        return try {
            val root = JSONObject(errorJson)
            val errorObj = root.optJSONObject("error") ?: return null
            val baseMessage = errorObj.optNullableNonBlankString("message") ?: return null
            val errorsArray = errorObj.optJSONArray("errors")
            if (errorsArray != null && errorsArray.length() > 0) {
                val firstErr = errorsArray.optJSONObject(0)
                if (firstErr != null) {
                    val reason = firstErr.optNullableNonBlankString("reason")
                    val location = firstErr.optNullableNonBlankString("location")
                    val locationType = firstErr.optNullableNonBlankString("locationType")

                    val details = listOfNotNull(
                        reason?.let { "reason=$it" },
                        location?.let { "location=$it" },
                        locationType?.let { "locationType=$it" }
                    ).joinToString(", ")

                    if (details.isNotEmpty()) {
                        return "$baseMessage ($details)".take(200)
                    }
                }
            }
            baseMessage.take(160)
        } catch (_: JSONException) {
            null
        }
    }

    private fun JSONObject.optNullableNonBlankString(key: String): String? {
        if (!has(key) || isNull(key)) return null
        val value = opt(key) as? String ?: return null
        return value.trim().takeIf { it.isNotEmpty() }
    }

    private fun readBoundedUtf8(stream: InputStream): String {
        stream.use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            val output = ByteArrayOutputStream()
            var bytesRead: Int
            var totalRead = 0
            while (input.read(buffer).also { bytesRead = it } != -1) {
                totalRead += bytesRead
                if (totalRead > MAX_RESPONSE_BYTES) {
                    throw DriveFolderException.MalformedResponse("Dimensione della risposta Google Drive superiore al limite massimo consentito ($MAX_RESPONSE_BYTES byte).")
                }
                output.write(buffer, 0, bytesRead)
            }
            return output.toString(StandardCharsets.UTF_8.name())
        }
    }

    companion object {
        const val FOLDER_NAME = "OONI-Sync"
        const val FOLDER_MIME_TYPE = "application/vnd.google-apps.folder"
        const val MARKER_KEY = "ooniSyncRole"
        const val MARKER_VALUE = "backup-root-v1"
        private const val FILES_ENDPOINT = "https://www.googleapis.com/drive/v3/files"
        private const val LIST_RESPONSE_FIELDS = "nextPageToken,incompleteSearch,files(id,name,mimeType,parents,trashed,ownedByMe,sharedWithMeTime,appProperties,webViewLink)"
        private const val POST_RESPONSE_FIELDS = "id,name,mimeType,parents,trashed,appProperties,webViewLink,createdTime,modifiedTime"
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 15_000
        private const val MAX_RESPONSE_BYTES = 128 * 1024
    }
}
