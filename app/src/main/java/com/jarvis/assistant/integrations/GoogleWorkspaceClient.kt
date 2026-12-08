package com.jarvis.assistant.integrations

import android.util.Log
import com.jarvis.assistant.agent.JarvisSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.UUID

data class GoogleApiResult<T>(
    val success: Boolean,
    val value: T? = null,
    val httpCode: Int = 0,
    val error: String = ""
)

data class ServiceHealthItem(
    val service: String,
    val ok: Boolean,
    val detail: String
)

data class DriveFileEntry(
    val id: String,
    val name: String,
    val mimeType: String,
    val modifiedTimeIso: String = "",
    val modifiedTimeMs: Long = 0L,
    val sizeBytes: Long = 0L,
    val webViewLink: String = "",
    val trashed: Boolean = false,
    val appProperties: Map<String, String> = emptyMap()
)

/**
 * Unified Google Workspace REST Client (v6.7.0):
 * Gmail, Calendar, Drive, Docs, Sheets, Slides, Tasks, People (Contacts), and optional Enterprise Keep.
 * Uses a Mutex-guarded short-lived access token cache with automatic refresh (<60s remaining or on HTTP 401).
 */
class GoogleWorkspaceClient(
    private val settingsProvider: () -> JarvisSettings,
    private val httpClient: OkHttpClient = OAuthLoopbackManager.defaultHttpClient(),
    private val oauthManager: OAuthLoopbackManager = OAuthLoopbackManager(httpClient),
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    private val tokenMutex = Mutex()
    private var cachedAccessToken: String = ""
    private var tokenExpiresAtMs: Long = 0L
    private var cachedRefreshTokenKey: String = ""

    fun primeAccessToken(accessToken: String, expiresInSec: Long, refreshToken: String) {
        cachedAccessToken = accessToken.trim()
        tokenExpiresAtMs = clock() + (expiresInSec.coerceAtLeast(60L) * 1_000L)
        cachedRefreshTokenKey = refreshToken.trim()
    }

    fun invalidateToken() {
        cachedAccessToken = ""
        tokenExpiresAtMs = 0L
        cachedRefreshTokenKey = ""
    }

    suspend fun getValidAccessToken(forceRefresh: Boolean = false): Result<String> = tokenMutex.withLock {
        val s = settingsProvider()
        if (!s.isGoogleWorkspaceConnected()) {
            return Result.failure(IllegalStateException("Google Workspace is not connected. Connect your Google account in Jarvis Settings -> Ecosystem & integrations."))
        }
        val now = clock()
        val sameToken = cachedRefreshTokenKey == s.googleRefreshToken.trim()
        if (!forceRefresh && sameToken && cachedAccessToken.isNotBlank() && (tokenExpiresAtMs - now) > REFRESH_MARGIN_MS) {
            return Result.success(cachedAccessToken)
        }
        val refreshed = withContext(Dispatchers.IO) {
            oauthManager.refreshGoogleAccessToken(
                clientId = s.googleClientId,
                clientSecret = s.googleClientSecret,
                refreshToken = s.googleRefreshToken
            )
        }
        if (refreshed.isFailure) {
            cachedAccessToken = ""
            tokenExpiresAtMs = 0L
            return Result.failure(
                refreshed.exceptionOrNull() ?: IllegalStateException("Failed to refresh Google access token.")
            )
        }
        val tok = refreshed.getOrThrow()
        cachedAccessToken = tok.accessToken
        tokenExpiresAtMs = clock() + (tok.expiresInSec * 1_000L)
        cachedRefreshTokenKey = s.googleRefreshToken.trim()
        Result.success(cachedAccessToken)
    }

    private suspend fun executeRaw(
        method: String,
        url: String,
        body: RequestBody? = null,
        extraHeaders: Map<String, String> = emptyMap(),
        retryOn401: Boolean = true
    ): GoogleApiResult<String> {
        val tokenRes = getValidAccessToken(forceRefresh = false)
        if (tokenRes.isFailure) {
            return GoogleApiResult(
                success = false,
                error = tokenRes.exceptionOrNull()?.message ?: "Google authentication unavailable."
            )
        }
        val first = runHttp(method, url, tokenRes.getOrThrow(), body, extraHeaders)
        if (first.httpCode == 401 && retryOn401) {
            val refreshed = getValidAccessToken(forceRefresh = true)
            if (refreshed.isSuccess) {
                return runHttp(method, url, refreshed.getOrThrow(), body, extraHeaders)
            }
        }
        return first
    }

    private suspend fun runHttp(
        method: String,
        url: String,
        accessToken: String,
        body: RequestBody?,
        extraHeaders: Map<String, String>
    ): GoogleApiResult<String> = withContext(Dispatchers.IO) {
        runCatching {
            val reqBuilder = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $accessToken")
                .header("Accept", "application/json")
            extraHeaders.forEach { (k, v) -> reqBuilder.header(k, v) }
            when (method.uppercase()) {
                "GET" -> reqBuilder.get()
                "DELETE" -> if (body != null) reqBuilder.delete(body) else reqBuilder.delete()
                "POST" -> reqBuilder.post(body ?: "".toRequestBody(JSON_MEDIA_TYPE))
                "PUT" -> reqBuilder.put(body ?: "".toRequestBody(JSON_MEDIA_TYPE))
                "PATCH" -> reqBuilder.patch(body ?: "".toRequestBody(JSON_MEDIA_TYPE))
                else -> reqBuilder.method(method.uppercase(), body)
            }
            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (resp.isSuccessful) {
                    GoogleApiResult(success = true, value = raw, httpCode = resp.code)
                } else {
                    val msg = extractGoogleError(raw, resp.code)
                    Log.w(TAG, "HTTP ${resp.code} ${method.uppercase()} ${url.substringBefore('?')} -> $msg")
                    GoogleApiResult(success = false, value = raw, httpCode = resp.code, error = msg)
                }
            }
        }.getOrElse { err ->
            Log.w(TAG, "Network error ${method.uppercase()} ${url.substringBefore('?')}: ${err.message ?: "unknown"}")
            GoogleApiResult(success = false, error = "Google API network error: ${err.message ?: "unknown"}")
        }
    }

    private suspend fun executeJson(
        method: String,
        url: String,
        jsonBody: JSONObject? = null
    ): GoogleApiResult<JSONObject> {
        val body = jsonBody?.toString()?.toRequestBody(JSON_MEDIA_TYPE)
        val raw = executeRaw(method, url, body)
        if (!raw.success) {
            return GoogleApiResult(success = false, httpCode = raw.httpCode, error = raw.error)
        }
        val text = raw.value.orEmpty().trim()
        val parsed = if (text.isBlank()) JSONObject() else runCatching { JSONObject(text) }.getOrNull()
        return if (parsed != null) {
            GoogleApiResult(success = true, value = parsed, httpCode = raw.httpCode)
        } else {
            GoogleApiResult(success = false, httpCode = raw.httpCode, error = "Malformed JSON response from Google API.")
        }
    }

    // =========================================================================
    // 1. GMAIL
    // =========================================================================

    suspend fun gmailListMessages(
        query: String = "",
        maxResults: Int = 10,
        labelIds: List<String> = emptyList()
    ): GoogleApiResult<JSONArray> {
        val limit = maxResults.coerceIn(1, 20)
        val url = buildString {
            append("$GMAIL_BASE/messages?maxResults=$limit")
            if (query.isNotBlank()) append("&q=${enc(query)}")
            labelIds.forEach { lbl ->
                if (lbl.isNotBlank()) append("&labelIds=${enc(lbl)}")
            }
        }
        val listRes = executeJson("GET", url)
        if (!listRes.success) return GoogleApiResult(false, httpCode = listRes.httpCode, error = listRes.error)
        val refs = listRes.value?.optJSONArray("messages") ?: return GoogleApiResult(true, JSONArray(), listRes.httpCode)
        val summaries = JSONArray()
        val fetchCap = minOf(refs.length(), limit)
        for (i in 0 until fetchCap) {
            val id = refs.optJSONObject(i)?.optString("id").orEmpty()
            if (id.isBlank()) continue
            val metaUrl = "$GMAIL_BASE/messages/${enc(id)}?format=metadata" +
                "&metadataHeaders=From&metadataHeaders=To&metadataHeaders=Subject&metadataHeaders=Date"
            val msgRes = executeJson("GET", metaUrl)
            val m = msgRes.value ?: continue
            val headers = extractHeadersMap(m.optJSONObject("payload")?.optJSONArray("headers"))
            val labels = jsonStringList(m.optJSONArray("labelIds"))
            summaries.put(
                JSONObject()
                    .put("id", m.optString("id", id))
                    .put("thread_id", m.optString("threadId", ""))
                    .put("from", headers["from"].orEmpty())
                    .put("to", headers["to"].orEmpty())
                    .put("subject", headers["subject"].orEmpty().ifBlank { "(No Subject)" })
                    .put("date", headers["date"].orEmpty())
                    .put("snippet", m.optString("snippet", ""))
                    .put("unread", "UNREAD" in labels)
            )
        }
        return GoogleApiResult(true, summaries, listRes.httpCode)
    }

    suspend fun gmailReadMessage(messageId: String): GoogleApiResult<JSONObject> {
        val cleanId = messageId.trim()
        if (cleanId.isBlank()) return GoogleApiResult(false, error = "Missing message_id.")
        val res = executeJson("GET", "$GMAIL_BASE/messages/${enc(cleanId)}?format=full")
        if (!res.success || res.value == null) return GoogleApiResult(false, httpCode = res.httpCode, error = res.error)
        val m = res.value
        val payload = m.optJSONObject("payload")
        val headers = extractHeadersMap(payload?.optJSONArray("headers"))
        val bodyText = extractGmailBodyText(payload).take(8_000)
        val labels = jsonStringList(m.optJSONArray("labelIds"))
        val out = JSONObject()
            .put("id", m.optString("id", cleanId))
            .put("thread_id", m.optString("threadId", ""))
            .put("from", headers["from"].orEmpty())
            .put("reply_to", headers["reply-to"].orEmpty())
            .put("to", headers["to"].orEmpty())
            .put("cc", headers["cc"].orEmpty())
            .put("subject", headers["subject"].orEmpty().ifBlank { "(No Subject)" })
            .put("date", headers["date"].orEmpty())
            .put("message_id_header", headers["message-id"].orEmpty())
            .put("references_header", headers["references"].orEmpty())
            .put("snippet", m.optString("snippet", ""))
            .put("unread", "UNREAD" in labels)
            .put("body", bodyText)
        return GoogleApiResult(true, out, res.httpCode)
    }

    suspend fun gmailCreateDraft(
        to: String,
        subject: String,
        body: String,
        cc: String = "",
        bcc: String = ""
    ): GoogleApiResult<JSONObject> {
        val rawMime = buildRfc2822Base64Url(to = to, subject = subject, body = body, cc = cc, bcc = bcc)
        val payload = JSONObject().put("message", JSONObject().put("raw", rawMime))
        return executeJson("POST", "$GMAIL_BASE/drafts", payload)
    }

    suspend fun gmailSendMessage(
        to: String,
        subject: String,
        body: String,
        cc: String = "",
        bcc: String = "",
        threadId: String = "",
        inReplyTo: String = "",
        references: String = ""
    ): GoogleApiResult<JSONObject> {
        val rawMime = buildRfc2822Base64Url(
            to = to,
            subject = subject,
            body = body,
            cc = cc,
            bcc = bcc,
            inReplyTo = inReplyTo,
            references = references
        )
        val payload = JSONObject().put("raw", rawMime)
        if (threadId.isNotBlank()) payload.put("threadId", threadId.trim())
        return executeJson("POST", "$GMAIL_BASE/messages/send", payload)
    }

    suspend fun gmailReplyMessage(messageId: String, body: String): GoogleApiResult<JSONObject> {
        val origRes = gmailReadMessage(messageId)
        if (!origRes.success || origRes.value == null) return origRes
        val orig = origRes.value
        val toAddr = orig.optString("reply_to", "").ifBlank { orig.optString("from", "") }.trim()
        if (toAddr.isBlank()) return GoogleApiResult(false, error = "Could not determine sender address to reply to.")
        val rawSubject = orig.optString("subject", "").trim()
        val replySubject = if (rawSubject.startsWith("Re:", ignoreCase = true)) rawSubject else "Re: $rawSubject"
        val origMsgId = orig.optString("message_id_header", "").trim()
        val origRefs = orig.optString("references_header", "").trim()
        val combinedRefs = listOf(origRefs, origMsgId).filter { it.isNotBlank() }.joinToString(" ")
        return gmailSendMessage(
            to = toAddr,
            subject = replySubject,
            body = body,
            threadId = orig.optString("thread_id", ""),
            inReplyTo = origMsgId,
            references = combinedRefs
        )
    }

    suspend fun gmailModifyLabels(
        messageId: String,
        addLabels: List<String> = emptyList(),
        removeLabels: List<String> = emptyList()
    ): GoogleApiResult<JSONObject> {
        val payload = JSONObject()
            .put("addLabelIds", JSONArray(addLabels))
            .put("removeLabelIds", JSONArray(removeLabels))
        return executeJson("POST", "$GMAIL_BASE/messages/${enc(messageId.trim())}/modify", payload)
    }

    suspend fun gmailTrashMessage(messageId: String): GoogleApiResult<JSONObject> =
        executeJson("POST", "$GMAIL_BASE/messages/${enc(messageId.trim())}/trash", JSONObject())

    // =========================================================================
    // 2. GOOGLE CALENDAR
    // =========================================================================

    suspend fun calendarListCalendars(): GoogleApiResult<JSONArray> {
        val res = executeJson("GET", "$CALENDAR_BASE/users/me/calendarList?minAccessRole=reader")
        if (!res.success) return GoogleApiResult(false, httpCode = res.httpCode, error = res.error)
        val items = res.value?.optJSONArray("items") ?: JSONArray()
        val out = JSONArray()
        for (i in 0 until items.length()) {
            val c = items.optJSONObject(i) ?: continue
            out.put(
                JSONObject()
                    .put("id", c.optString("id"))
                    .put("summary", c.optString("summary"))
                    .put("primary", c.optBoolean("primary", false))
                    .put("access_role", c.optString("accessRole"))
            )
        }
        return GoogleApiResult(true, out, res.httpCode)
    }

    suspend fun calendarListEvents(
        calendarId: String = "primary",
        timeMinIso: String = "",
        timeMaxIso: String = "",
        query: String = "",
        maxResults: Int = 15
    ): GoogleApiResult<JSONArray> {
        val cal = calendarId.trim().ifBlank { "primary" }
        val limit = maxResults.coerceIn(1, 50)
        val url = buildString {
            append("$CALENDAR_BASE/calendars/${enc(cal)}/events?singleEvents=true&orderBy=startTime&maxResults=$limit")
            if (timeMinIso.isNotBlank()) append("&timeMin=${enc(timeMinIso)}")
            if (timeMaxIso.isNotBlank()) append("&timeMax=${enc(timeMaxIso)}")
            if (query.isNotBlank()) append("&q=${enc(query)}")
        }
        val res = executeJson("GET", url)
        if (!res.success) return GoogleApiResult(false, httpCode = res.httpCode, error = res.error)
        val items = res.value?.optJSONArray("items") ?: JSONArray()
        val out = JSONArray()
        for (i in 0 until items.length()) {
            val e = items.optJSONObject(i) ?: continue
            val startObj = e.optJSONObject("start")
            val endObj = e.optJSONObject("end")
            out.put(
                JSONObject()
                    .put("id", e.optString("id"))
                    .put("summary", e.optString("summary").ifBlank { "(Untitled Event)" })
                    .put("start", startObj?.optString("dateTime").orEmpty().ifBlank { startObj?.optString("date").orEmpty() })
                    .put("end", endObj?.optString("dateTime").orEmpty().ifBlank { endObj?.optString("date").orEmpty() })
                    .put("location", e.optString("location", ""))
                    .put("description", e.optString("description", "").take(400))
                    .put("html_link", e.optString("htmlLink", ""))
            )
        }
        return GoogleApiResult(true, out, res.httpCode)
    }

    suspend fun calendarCreateEvent(
        calendarId: String = "primary",
        summary: String,
        startIso: String,
        endIso: String = "",
        description: String = "",
        location: String = "",
        attendees: List<String> = emptyList()
    ): GoogleApiResult<JSONObject> {
        val cal = calendarId.trim().ifBlank { "primary" }
        val resolvedEndIso = endIso.trim().ifBlank { computeDefaultEndIso(startIso) }
        val body = JSONObject()
            .put("summary", summary.trim())
            .put("start", buildCalendarTimeObject(startIso))
            .put("end", buildCalendarTimeObject(resolvedEndIso))
        if (description.isNotBlank()) body.put("description", description.trim())
        if (location.isNotBlank()) body.put("location", location.trim())
        if (attendees.isNotEmpty()) {
            val att = JSONArray()
            attendees.map { it.trim() }.filter { it.contains("@") }.forEach { email ->
                att.put(JSONObject().put("email", email))
            }
            if (att.length() > 0) body.put("attendees", att)
        }
        return executeJson("POST", "$CALENDAR_BASE/calendars/${enc(cal)}/events", body)
    }

    suspend fun calendarUpdateEvent(
        calendarId: String = "primary",
        eventId: String,
        summary: String = "",
        startIso: String = "",
        endIso: String = "",
        description: String = "",
        location: String = ""
    ): GoogleApiResult<JSONObject> {
        val cal = calendarId.trim().ifBlank { "primary" }
        val body = JSONObject()
        if (summary.isNotBlank()) body.put("summary", summary.trim())
        if (startIso.isNotBlank()) body.put("start", buildCalendarTimeObject(startIso))
        if (endIso.isNotBlank()) body.put("end", buildCalendarTimeObject(endIso))
        if (description.isNotBlank()) body.put("description", description.trim())
        if (location.isNotBlank()) body.put("location", location.trim())
        return executeJson("PATCH", "$CALENDAR_BASE/calendars/${enc(cal)}/events/${enc(eventId.trim())}", body)
    }

    suspend fun calendarDeleteEvent(
        calendarId: String = "primary",
        eventId: String
    ): GoogleApiResult<JSONObject> {
        val cal = calendarId.trim().ifBlank { "primary" }
        return executeJson("DELETE", "$CALENDAR_BASE/calendars/${enc(cal)}/events/${enc(eventId.trim())}")
    }

    // =========================================================================
    // 3. GOOGLE DRIVE
    // =========================================================================

    suspend fun driveListFiles(
        query: String = "",
        folderId: String = "",
        maxResults: Int = 25,
        includeTrashed: Boolean = false
    ): GoogleApiResult<List<DriveFileEntry>> {
        val limit = maxResults.coerceIn(1, 100)
        val clauses = mutableListOf<String>()
        if (!includeTrashed) clauses.add("trashed = false")
        if (folderId.isNotBlank()) clauses.add("'${escapeDriveQuery(folderId)}' in parents")
        if (query.isNotBlank()) clauses.add("(${query.trim()})")
        val qParam = clauses.joinToString(" and ")
        val fields = "files(id,name,mimeType,modifiedTime,size,webViewLink,trashed,appProperties)"
        val url = "$DRIVE_BASE/files?pageSize=$limit&orderBy=modifiedTime%20desc&fields=${enc(fields)}" +
            if (qParam.isNotBlank()) "&q=${enc(qParam)}" else ""
        val res = executeJson("GET", url)
        if (!res.success) return GoogleApiResult(false, httpCode = res.httpCode, error = res.error)
        val arr = res.value?.optJSONArray("files") ?: JSONArray()
        val list = buildList {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                add(parseDriveFileEntry(obj))
            }
        }
        return GoogleApiResult(true, list, res.httpCode)
    }

    suspend fun driveGetFileMetadata(fileId: String): GoogleApiResult<DriveFileEntry> {
        val fields = "id,name,mimeType,modifiedTime,size,webViewLink,trashed,appProperties"
        val res = executeJson("GET", "$DRIVE_BASE/files/${enc(fileId.trim())}?fields=${enc(fields)}")
        if (!res.success || res.value == null) {
            return GoogleApiResult(false, httpCode = res.httpCode, error = res.error)
        }
        return GoogleApiResult(true, parseDriveFileEntry(res.value), res.httpCode)
    }

    suspend fun driveReadFileText(fileId: String, mimeTypeHint: String = ""): GoogleApiResult<String> {
        val cleanId = fileId.trim()
        if (cleanId.isBlank()) return GoogleApiResult(false, error = "Missing file_id.")
        val mime = mimeTypeHint.ifBlank {
            driveGetFileMetadata(cleanId).value?.mimeType.orEmpty()
        }
        val url = when (mime) {
            MIME_GOOGLE_DOC -> "$DRIVE_BASE/files/${enc(cleanId)}/export?mimeType=${enc("text/plain")}"
            MIME_GOOGLE_SHEET -> "$DRIVE_BASE/files/${enc(cleanId)}/export?mimeType=${enc("text/csv")}"
            MIME_GOOGLE_SLIDES -> "$DRIVE_BASE/files/${enc(cleanId)}/export?mimeType=${enc("text/plain")}"
            else -> "$DRIVE_BASE/files/${enc(cleanId)}?alt=media"
        }
        return executeRaw("GET", url)
    }

    suspend fun driveCreateFolder(name: String, parentId: String = ""): GoogleApiResult<DriveFileEntry> {
        val meta = JSONObject()
            .put("name", name.trim())
            .put("mimeType", MIME_GOOGLE_FOLDER)
        if (parentId.isNotBlank()) meta.put("parents", JSONArray().put(parentId.trim()))
        val fields = "id,name,mimeType,modifiedTime,size,webViewLink,trashed,appProperties"
        val res = executeJson("POST", "$DRIVE_BASE/files?fields=${enc(fields)}", meta)
        if (!res.success || res.value == null) return GoogleApiResult(false, httpCode = res.httpCode, error = res.error)
        return GoogleApiResult(true, parseDriveFileEntry(res.value), res.httpCode)
    }

    suspend fun driveCreateFile(
        name: String,
        content: String,
        mimeType: String = "text/plain",
        parentId: String = "",
        appProperties: Map<String, String> = emptyMap()
    ): GoogleApiResult<DriveFileEntry> {
        val meta = JSONObject()
            .put("name", name.trim())
            .put("mimeType", mimeType)
        if (parentId.isNotBlank()) meta.put("parents", JSONArray().put(parentId.trim()))
        if (appProperties.isNotEmpty()) {
            val props = JSONObject()
            appProperties.forEach { (k, v) -> props.put(k, v) }
            meta.put("appProperties", props)
        }
        val boundary = "jarvis_${UUID.randomUUID().toString().replace("-", "").take(16)}"
        val multipartBody = buildDriveMultipartBody(boundary, meta, content, mimeType)
        val fields = "id,name,mimeType,modifiedTime,size,webViewLink,trashed,appProperties"
        val raw = executeRaw(
            method = "POST",
            url = "$DRIVE_UPLOAD_BASE/files?uploadType=multipart&fields=${enc(fields)}",
            body = multipartBody
        )
        if (!raw.success) return GoogleApiResult(false, httpCode = raw.httpCode, error = raw.error)
        val obj = runCatching { JSONObject(raw.value.orEmpty()) }.getOrNull()
            ?: return GoogleApiResult(false, httpCode = raw.httpCode, error = "Invalid JSON returned on Drive create.")
        return GoogleApiResult(true, parseDriveFileEntry(obj), raw.httpCode)
    }

    suspend fun driveUpdateFile(
        fileId: String,
        content: String,
        mimeType: String = "text/plain",
        newName: String = "",
        appProperties: Map<String, String> = emptyMap()
    ): GoogleApiResult<DriveFileEntry> {
        val meta = JSONObject()
        if (newName.isNotBlank()) meta.put("name", newName.trim())
        if (appProperties.isNotEmpty()) {
            val props = JSONObject()
            appProperties.forEach { (k, v) -> props.put(k, v) }
            meta.put("appProperties", props)
        }
        val boundary = "jarvis_${UUID.randomUUID().toString().replace("-", "").take(16)}"
        val multipartBody = buildDriveMultipartBody(boundary, meta, content, mimeType)
        val fields = "id,name,mimeType,modifiedTime,size,webViewLink,trashed,appProperties"
        val raw = executeRaw(
            method = "PATCH",
            url = "$DRIVE_UPLOAD_BASE/files/${enc(fileId.trim())}?uploadType=multipart&fields=${enc(fields)}",
            body = multipartBody
        )
        if (!raw.success) return GoogleApiResult(false, httpCode = raw.httpCode, error = raw.error)
        val obj = runCatching { JSONObject(raw.value.orEmpty()) }.getOrNull()
            ?: return GoogleApiResult(false, httpCode = raw.httpCode, error = "Invalid JSON returned on Drive update.")
        return GoogleApiResult(true, parseDriveFileEntry(obj), raw.httpCode)
    }

    suspend fun driveTrashFile(fileId: String): GoogleApiResult<JSONObject> =
        executeJson("PATCH", "$DRIVE_BASE/files/${enc(fileId.trim())}", JSONObject().put("trashed", true))

    /**
     * Finds the best matching non-trashed Google Drive file of [mimeType] for natural title/name lookup.
     * Prefers exact case-insensitive title match, then substring match, ordered by `modifiedTime desc`.
     */
    suspend fun driveFindFirstByNameAndMime(
        nameQuery: String,
        mimeType: String
    ): GoogleApiResult<DriveFileEntry?> {
        val cleanQuery = nameQuery.trim()
        if (cleanQuery.isBlank()) return GoogleApiResult(true, null)
        val escapedMime = escapeDriveQuery(mimeType.trim())
        val escapedName = escapeDriveQuery(cleanQuery)
        val directRes = driveListFiles(
            query = "mimeType = '$escapedMime' and name contains '$escapedName'",
            maxResults = 20,
            includeTrashed = false
        )
        if (!directRes.success) {
            return GoogleApiResult(false, httpCode = directRes.httpCode, error = directRes.error)
        }
        val directFiles = directRes.value.orEmpty()
        if (directFiles.isNotEmpty()) {
            val best = directFiles.firstOrNull { it.name.equals(cleanQuery, ignoreCase = true) }
                ?: directFiles.firstOrNull { it.name.contains(cleanQuery, ignoreCase = true) }
                ?: directFiles.first()
            return GoogleApiResult(true, best, directRes.httpCode)
        }

        // Fallback: inspect recent files of that MIME type for fuzzy spoken title matches
        val recentRes = driveListFiles(
            query = "mimeType = '$escapedMime'",
            maxResults = 25,
            includeTrashed = false
        )
        if (!recentRes.success) {
            return GoogleApiResult(false, httpCode = recentRes.httpCode, error = recentRes.error)
        }
        val recent = recentRes.value.orEmpty()
        val match = recent.firstOrNull { it.name.equals(cleanQuery, ignoreCase = true) }
            ?: recent.firstOrNull { it.name.contains(cleanQuery, ignoreCase = true) }
            ?: recent.firstOrNull { it.name.length >= 3 && cleanQuery.contains(it.name, ignoreCase = true) }
        return GoogleApiResult(true, match, recentRes.httpCode)
    }

    // =========================================================================
    // 4. GOOGLE DOCS
    // =========================================================================

    suspend fun docsReadDocument(documentId: String): GoogleApiResult<JSONObject> {
        val res = executeJson("GET", "$DOCS_BASE/documents/${enc(documentId.trim())}")
        if (!res.success || res.value == null) return res
        val doc = res.value
        val text = extractGoogleDocPlainText(doc)
        val out = JSONObject()
            .put("document_id", doc.optString("documentId", documentId))
            .put("title", doc.optString("title", "Untitled"))
            .put("text", text.take(12_000))
        return GoogleApiResult(true, out, res.httpCode)
    }

    suspend fun docsCreateDocument(title: String, initialContent: String = ""): GoogleApiResult<JSONObject> {
        val cleanTitle = title.trim().ifBlank { "Untitled Document" }
        val createRes = executeJson("POST", "$DOCS_BASE/documents", JSONObject().put("title", cleanTitle))
        if (!createRes.success || createRes.value == null) return createRes
        val docId = createRes.value.optString("documentId", "")
        val actualTitle = createRes.value.optString("title", cleanTitle).ifBlank { cleanTitle }
        if (docId.isNotBlank() && initialContent.isNotBlank()) {
            val batch = JSONObject().put(
                "requests",
                JSONArray().put(
                    JSONObject().put(
                        "insertText",
                        JSONObject()
                            .put("location", JSONObject().put("index", 1))
                            .put("text", initialContent)
                    )
                )
            )
            val insertRes = executeJson("POST", "$DOCS_BASE/documents/${enc(docId)}:batchUpdate", batch)
            if (!insertRes.success) {
                return GoogleApiResult(
                    success = false,
                    httpCode = insertRes.httpCode,
                    error = "Created doc '$actualTitle' (id=$docId) but failed to insert text: ${insertRes.error}"
                )
            }
        }
        return GoogleApiResult(
            true,
            JSONObject()
                .put("document_id", docId)
                .put("title", actualTitle)
                .put("url", if (docId.isNotBlank()) "https://docs.google.com/document/d/$docId/edit" else ""),
            createRes.httpCode
        )
    }

    suspend fun docsAppendText(documentId: String, text: String): GoogleApiResult<JSONObject> {
        val cleanId = documentId.trim()
        val getRes = executeJson("GET", "$DOCS_BASE/documents/${enc(cleanId)}")
        if (!getRes.success || getRes.value == null) return getRes
        val docTitle = getRes.value.optString("title", "Untitled")
        val contentArr = getRes.value.optJSONObject("body")?.optJSONArray("content")
        val endIndex = if (contentArr != null && contentArr.length() > 0) {
            (contentArr.optJSONObject(contentArr.length() - 1)?.optInt("endIndex", 2) ?: 2) - 1
        } else 1
        val insertIndex = endIndex.coerceAtLeast(1)
        val toInsert = if (insertIndex > 1 && !text.startsWith("\n")) "\n$text" else text
        val batch = JSONObject().put(
            "requests",
            JSONArray().put(
                JSONObject().put(
                    "insertText",
                    JSONObject()
                        .put("location", JSONObject().put("index", insertIndex))
                        .put("text", toInsert)
                )
            )
        )
        val batchRes = executeJson("POST", "$DOCS_BASE/documents/${enc(cleanId)}:batchUpdate", batch)
        if (!batchRes.success) return batchRes
        return GoogleApiResult(
            true,
            JSONObject()
                .put("document_id", cleanId)
                .put("title", docTitle)
                .put("url", "https://docs.google.com/document/d/$cleanId/edit"),
            batchRes.httpCode
        )
    }

    // =========================================================================
    // 5. GOOGLE SHEETS
    // =========================================================================

    suspend fun sheetsReadRange(spreadsheetId: String, range: String): GoogleApiResult<JSONObject> {
        val r = range.trim().ifBlank { "A1:Z50" }
        return executeJson("GET", "$SHEETS_BASE/spreadsheets/${enc(spreadsheetId.trim())}/values/${enc(r)}")
    }

    suspend fun sheetsAppendRow(
        spreadsheetId: String,
        range: String,
        values: List<String>
    ): GoogleApiResult<JSONObject> {
        val r = range.trim().ifBlank { "A1" }
        val payload = JSONObject()
            .put("majorDimension", "ROWS")
            .put("values", JSONArray().put(JSONArray(values)))
        val url = "$SHEETS_BASE/spreadsheets/${enc(spreadsheetId.trim())}/values/${enc(r)}:append?valueInputOption=USER_ENTERED&insertDataOption=INSERT_ROWS"
        return executeJson("POST", url, payload)
    }

    suspend fun sheetsUpdateRange(
        spreadsheetId: String,
        range: String,
        rows: List<List<String>>
    ): GoogleApiResult<JSONObject> {
        val r = range.trim().ifBlank { "A1" }
        val rowsArr = JSONArray()
        rows.forEach { row -> rowsArr.put(JSONArray(row)) }
        val payload = JSONObject()
            .put("majorDimension", "ROWS")
            .put("values", rowsArr)
        val url = "$SHEETS_BASE/spreadsheets/${enc(spreadsheetId.trim())}/values/${enc(r)}?valueInputOption=USER_ENTERED"
        return executeJson("PUT", url, payload)
    }

    suspend fun sheetsCreateSpreadsheet(title: String, sheetTitle: String = ""): GoogleApiResult<JSONObject> {
        val body = JSONObject().put("properties", JSONObject().put("title", title.trim().ifBlank { "Untitled Spreadsheet" }))
        if (sheetTitle.isNotBlank()) {
            body.put(
                "sheets",
                JSONArray().put(JSONObject().put("properties", JSONObject().put("title", sheetTitle.trim())))
            )
        }
        return executeJson("POST", "$SHEETS_BASE/spreadsheets", body)
    }

    // =========================================================================
    // 6. GOOGLE SLIDES
    // =========================================================================

    suspend fun slidesReadPresentation(presentationId: String): GoogleApiResult<JSONObject> {
        val res = executeJson("GET", "$SLIDES_BASE/presentations/${enc(presentationId.trim())}")
        if (!res.success || res.value == null) return res
        val pres = res.value
        val slides = pres.optJSONArray("slides") ?: JSONArray()
        val slideSummaries = JSONArray()
        for (i in 0 until slides.length()) {
            val slide = slides.optJSONObject(i) ?: continue
            val sb = StringBuilder()
            val elements = slide.optJSONArray("pageElements") ?: JSONArray()
            for (j in 0 until elements.length()) {
                val shapeText = elements.optJSONObject(j)?.optJSONObject("shape")?.optJSONObject("text")?.optJSONArray("textElements")
                    ?: continue
                for (k in 0 until shapeText.length()) {
                    val run = shapeText.optJSONObject(k)?.optJSONObject("textRun")?.optString("content").orEmpty()
                    if (run.isNotBlank()) sb.append(run)
                }
            }
            slideSummaries.put(
                JSONObject()
                    .put("slide_number", i + 1)
                    .put("object_id", slide.optString("objectId"))
                    .put("text", sb.toString().trim().take(1_500))
            )
        }
        return GoogleApiResult(
            true,
            JSONObject()
                .put("presentation_id", pres.optString("presentationId", presentationId))
                .put("title", pres.optString("title", "Untitled"))
                .put("slide_count", slides.length())
                .put("slides", slideSummaries),
            res.httpCode
        )
    }

    suspend fun slidesCreatePresentation(title: String): GoogleApiResult<JSONObject> =
        executeJson("POST", "$SLIDES_BASE/presentations", JSONObject().put("title", title.trim().ifBlank { "Untitled Presentation" }))

    suspend fun slidesAddSlide(
        presentationId: String,
        title: String = "",
        body: String = ""
    ): GoogleApiResult<JSONObject> {
        val suffix = UUID.randomUUID().toString().replace("-", "").take(10)
        val slideId = "slide_$suffix"
        val titleId = "title_$suffix"
        val bodyId = "body_$suffix"

        val mappings = JSONArray()
        if (title.isNotBlank()) {
            mappings.put(
                JSONObject()
                    .put("layoutPlaceholder", JSONObject().put("type", "TITLE").put("index", 0))
                    .put("objectId", titleId)
            )
        }
        if (body.isNotBlank()) {
            mappings.put(
                JSONObject()
                    .put("layoutPlaceholder", JSONObject().put("type", "BODY").put("index", 0))
                    .put("objectId", bodyId)
            )
        }
        val createSlide = JSONObject()
            .put("objectId", slideId)
            .put("slideLayoutReference", JSONObject().put("predefinedLayout", "TITLE_AND_BODY"))
        if (mappings.length() > 0) {
            createSlide.put("placeholderIdMappings", mappings)
        }
        val requests = JSONArray().put(JSONObject().put("createSlide", createSlide))
        if (title.isNotBlank()) {
            requests.put(
                JSONObject().put(
                    "insertText",
                    JSONObject().put("objectId", titleId).put("insertionIndex", 0).put("text", title.trim())
                )
            )
        }
        if (body.isNotBlank()) {
            requests.put(
                JSONObject().put(
                    "insertText",
                    JSONObject().put("objectId", bodyId).put("insertionIndex", 0).put("text", body.trim())
                )
            )
        }
        return executeJson("POST", "$SLIDES_BASE/presentations/${enc(presentationId.trim())}:batchUpdate", JSONObject().put("requests", requests))
    }

    // =========================================================================
    // 7. GOOGLE TASKS
    // =========================================================================

    suspend fun tasksListLists(): GoogleApiResult<JSONArray> {
        val res = executeJson("GET", "$TASKS_BASE/users/@me/lists?maxResults=30")
        if (!res.success) return GoogleApiResult(false, httpCode = res.httpCode, error = res.error)
        val items = res.value?.optJSONArray("items") ?: JSONArray()
        return GoogleApiResult(true, items, res.httpCode)
    }

    suspend fun tasksListTasks(
        taskListId: String = "@default",
        showCompleted: Boolean = false,
        maxResults: Int = 25
    ): GoogleApiResult<JSONArray> {
        val listId = taskListId.trim().ifBlank { "@default" }
        val limit = maxResults.coerceIn(1, 50)
        val url = "$TASKS_BASE/lists/${enc(listId)}/tasks?maxResults=$limit&showCompleted=$showCompleted&showHidden=$showCompleted"
        val res = executeJson("GET", url)
        if (!res.success) return GoogleApiResult(false, httpCode = res.httpCode, error = res.error)
        return GoogleApiResult(true, res.value?.optJSONArray("items") ?: JSONArray(), res.httpCode)
    }

    suspend fun tasksCreateTask(
        taskListId: String = "@default",
        title: String,
        notes: String = "",
        dueIso: String = ""
    ): GoogleApiResult<JSONObject> {
        val listId = taskListId.trim().ifBlank { "@default" }
        val body = JSONObject().put("title", title.trim())
        if (notes.isNotBlank()) body.put("notes", notes.trim())
        if (dueIso.isNotBlank()) {
            val normalizedDue = if (dueIso.trim().length == 10) "${dueIso.trim()}T00:00:00.000Z" else dueIso.trim()
            body.put("due", normalizedDue)
        }
        return executeJson("POST", "$TASKS_BASE/lists/${enc(listId)}/tasks", body)
    }

    suspend fun tasksCompleteTask(
        taskListId: String = "@default",
        taskId: String
    ): GoogleApiResult<JSONObject> {
        val listId = taskListId.trim().ifBlank { "@default" }
        val body = JSONObject().put("status", "completed")
        return executeJson("PATCH", "$TASKS_BASE/lists/${enc(listId)}/tasks/${enc(taskId.trim())}", body)
    }

    suspend fun tasksDeleteTask(
        taskListId: String = "@default",
        taskId: String
    ): GoogleApiResult<JSONObject> {
        val listId = taskListId.trim().ifBlank { "@default" }
        return executeJson("DELETE", "$TASKS_BASE/lists/${enc(listId)}/tasks/${enc(taskId.trim())}")
    }

    // =========================================================================
    // 8. GOOGLE CONTACTS (PEOPLE API)
    // =========================================================================

    suspend fun contactsSearch(query: String, maxResults: Int = 15): GoogleApiResult<JSONArray> {
        val limit = maxResults.coerceIn(1, 30)
        val url = "$PEOPLE_BASE/people:searchContacts?query=${enc(query.trim())}&pageSize=$limit&readMask=names,emailAddresses,phoneNumbers,organizations"
        val res = executeJson("GET", url)
        if (!res.success) return GoogleApiResult(false, httpCode = res.httpCode, error = res.error)
        val results = res.value?.optJSONArray("results") ?: JSONArray()
        val out = JSONArray()
        for (i in 0 until results.length()) {
            val person = results.optJSONObject(i)?.optJSONObject("person") ?: continue
            out.put(simplifyContactPerson(person))
        }
        return GoogleApiResult(true, out, res.httpCode)
    }

    suspend fun contactsList(maxResults: Int = 25): GoogleApiResult<JSONArray> {
        val limit = maxResults.coerceIn(1, 50)
        val url = "$PEOPLE_BASE/people/me/connections?pageSize=$limit&personFields=names,emailAddresses,phoneNumbers,organizations&sortOrder=FIRST_NAME_ASCENDING"
        val res = executeJson("GET", url)
        if (!res.success) return GoogleApiResult(false, httpCode = res.httpCode, error = res.error)
        val connections = res.value?.optJSONArray("connections") ?: JSONArray()
        val out = JSONArray()
        for (i in 0 until connections.length()) {
            val person = connections.optJSONObject(i) ?: continue
            out.put(simplifyContactPerson(person))
        }
        return GoogleApiResult(true, out, res.httpCode)
    }

    // =========================================================================
    // 9. GOOGLE KEEP (ENTERPRISE WORKSPACE REST API)
    // =========================================================================

    suspend fun keepListNotes(maxResults: Int = 20): GoogleApiResult<JSONArray> {
        val limit = maxResults.coerceIn(1, 50)
        val res = executeJson("GET", "$KEEP_BASE/notes?pageSize=$limit")
        if (!res.success) return GoogleApiResult(false, httpCode = res.httpCode, error = res.error)
        return GoogleApiResult(true, res.value?.optJSONArray("notes") ?: JSONArray(), res.httpCode)
    }

    suspend fun keepGetNote(noteName: String): GoogleApiResult<JSONObject> {
        val normalized = normalizeKeepNoteName(noteName)
        return executeJson("GET", "$KEEP_BASE/$normalized")
    }

    suspend fun keepCreateNote(title: String, bodyText: String): GoogleApiResult<JSONObject> {
        val payload = JSONObject()
            .put("title", title.trim())
            .put("body", JSONObject().put("text", JSONObject().put("text", bodyText)))
        return executeJson("POST", "$KEEP_BASE/notes", payload)
    }

    suspend fun keepDeleteNote(noteName: String): GoogleApiResult<JSONObject> {
        val normalized = normalizeKeepNoteName(noteName)
        return executeJson("DELETE", "$KEEP_BASE/$normalized")
    }

    // =========================================================================
    // 10. LIVE NON-DESTRUCTIVE HEALTH CHECK
    // =========================================================================

    /**
     * Safely verifies live read-only connectivity across all 9 Google Workspace services
     * without creating any dummy files in the user's Drive.
     */
    suspend fun runFullHealthCheck(): List<ServiceHealthItem> {
        if (!settingsProvider().isGoogleWorkspaceConnected()) {
            return listOf(ServiceHealthItem("Workspace", false, "Not connected"))
        }
        val results = mutableListOf<ServiceHealthItem>()

        val tokRes = getValidAccessToken(forceRefresh = true)
        if (tokRes.isFailure) {
            results.add(
                ServiceHealthItem(
                    "OAuth Token",
                    false,
                    tokRes.exceptionOrNull()?.message ?: "Token refresh failed"
                )
            )
            return results
        }
        results.add(ServiceHealthItem("OAuth Token", true, "Refreshed OK"))

        val gmailRes = gmailListMessages(maxResults = 1)
        results.add(
            ServiceHealthItem(
                "Gmail",
                gmailRes.success,
                if (gmailRes.success) "OK (${gmailRes.value?.length() ?: 0} msg)" else gmailRes.error
            )
        )

        val calRes = calendarListCalendars()
        results.add(
            ServiceHealthItem(
                "Calendar",
                calRes.success,
                if (calRes.success) "OK (${calRes.value?.length() ?: 0} calendars)" else calRes.error
            )
        )

        val driveRes = driveListFiles(maxResults = 1)
        results.add(
            ServiceHealthItem(
                "Drive",
                driveRes.success,
                if (driveRes.success) "OK (${driveRes.value?.size ?: 0} files)" else driveRes.error
            )
        )

        results.add(
            probeDocumentApi(
                serviceLabel = "Docs",
                apiName = "Google Docs",
                mimeType = MIME_GOOGLE_DOC,
                probeUrl = "$DOCS_BASE/documents/jarvis_health_probe",
                liveReader = { id -> docsReadDocument(id) }
            )
        )

        results.add(
            probeDocumentApi(
                serviceLabel = "Sheets",
                apiName = "Google Sheets",
                mimeType = MIME_GOOGLE_SHEET,
                probeUrl = "$SHEETS_BASE/spreadsheets/jarvis_health_probe",
                liveReader = { id -> sheetsReadRange(id, "A1:B2") }
            )
        )

        results.add(
            probeDocumentApi(
                serviceLabel = "Slides",
                apiName = "Google Slides",
                mimeType = MIME_GOOGLE_SLIDES,
                probeUrl = "$SLIDES_BASE/presentations/jarvis_health_probe",
                liveReader = { id -> slidesReadPresentation(id) }
            )
        )

        val tasksRes = tasksListLists()
        results.add(
            ServiceHealthItem(
                "Tasks",
                tasksRes.success,
                if (tasksRes.success) "OK (${tasksRes.value?.length() ?: 0} lists)" else tasksRes.error
            )
        )

        val contactsRes = contactsList(maxResults = 1)
        results.add(
            ServiceHealthItem(
                "Contacts",
                contactsRes.success,
                if (contactsRes.success) "OK (${contactsRes.value?.length() ?: 0} contacts)" else contactsRes.error
            )
        )

        return results
    }

    private suspend fun probeDocumentApi(
        serviceLabel: String,
        apiName: String,
        mimeType: String,
        probeUrl: String,
        liveReader: suspend (String) -> GoogleApiResult<*>
    ): ServiceHealthItem {
        val existing = driveListFiles(
            query = "mimeType = '${escapeDriveQuery(mimeType)}'",
            maxResults = 1,
            includeTrashed = false
        ).value?.firstOrNull()

        if (existing != null) {
            val readRes = liveReader(existing.id)
            return if (readRes.success) {
                ServiceHealthItem(serviceLabel, true, "OK (verified live read)")
            } else {
                ServiceHealthItem(serviceLabel, false, interpretServiceProbeError(apiName, readRes.httpCode, readRes.error))
            }
        }

        // Zero existing files of this type: HTTP 404 proves API is enabled & reachable without creating dummy files!
        val probeRes = executeJson("GET", probeUrl)
        return when {
            probeRes.success || probeRes.httpCode == 404 ->
                ServiceHealthItem(serviceLabel, true, "OK (API enabled, 0 files yet)")
            else ->
                ServiceHealthItem(serviceLabel, false, interpretServiceProbeError(apiName, probeRes.httpCode, probeRes.error))
        }
    }

    private fun interpretServiceProbeError(apiName: String, httpCode: Int, error: String): String {
        val low = error.lowercase()
        val isDisabled = httpCode == 403 && (
            low.contains("service_disabled") ||
                low.contains("accessnotconfigured") ||
                low.contains("has not been used") ||
                low.contains("is disabled") ||
                low.contains("not enabled")
            )
        return if (isDisabled) {
            "$apiName API is not enabled in Google Cloud Console"
        } else {
            error.ifBlank { "HTTP $httpCode" }
        }
    }

    // =========================================================================
    // HELPERS
    // =========================================================================

    private fun buildDriveMultipartBody(
        boundary: String,
        metadata: JSONObject,
        content: String,
        contentMimeType: String
    ): RequestBody {
        val sb = StringBuilder()
        sb.append("--$boundary\r\n")
        sb.append("Content-Type: application/json; charset=UTF-8\r\n\r\n")
        sb.append(metadata.toString())
        sb.append("\r\n--$boundary\r\n")
        sb.append("Content-Type: $contentMimeType; charset=UTF-8\r\n\r\n")
        sb.append(content)
        sb.append("\r\n--$boundary--")
        return sb.toString().toRequestBody("multipart/related; boundary=$boundary".toMediaType())
    }

    private fun parseDriveFileEntry(obj: JSONObject): DriveFileEntry {
        val propsObj = obj.optJSONObject("appProperties")
        val props = buildMap {
            if (propsObj != null) {
                val keys = propsObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    put(k, propsObj.optString(k, ""))
                }
            }
        }
        val modIso = obj.optString("modifiedTime", "")
        return DriveFileEntry(
            id = obj.optString("id", ""),
            name = obj.optString("name", ""),
            mimeType = obj.optString("mimeType", ""),
            modifiedTimeIso = modIso,
            modifiedTimeMs = parseRfc3339ToEpochMs(modIso),
            sizeBytes = obj.optString("size", "0").toLongOrNull() ?: 0L,
            webViewLink = obj.optString("webViewLink", ""),
            trashed = obj.optBoolean("trashed", false),
            appProperties = props
        )
    }

    private fun simplifyContactPerson(person: JSONObject): JSONObject {
        val name = person.optJSONArray("names")?.optJSONObject(0)?.optString("displayName").orEmpty()
        val emails = buildList {
            val arr = person.optJSONArray("emailAddresses") ?: return@buildList
            for (i in 0 until arr.length()) {
                val v = arr.optJSONObject(i)?.optString("value").orEmpty().trim()
                if (v.isNotBlank()) add(v)
            }
        }
        val phones = buildList {
            val arr = person.optJSONArray("phoneNumbers") ?: return@buildList
            for (i in 0 until arr.length()) {
                val v = arr.optJSONObject(i)?.optString("value").orEmpty().trim()
                if (v.isNotBlank()) add(v)
            }
        }
        val org = person.optJSONArray("organizations")?.optJSONObject(0)?.optString("name").orEmpty()
        return JSONObject()
            .put("name", name.ifBlank { emails.firstOrNull().orEmpty().ifBlank { "(Unnamed)" } })
            .put("emails", JSONArray(emails))
            .put("phones", JSONArray(phones))
            .put("organization", org)
    }

    companion object {
        private const val TAG = "GoogleWorkspaceClient"
        private const val REFRESH_MARGIN_MS = 60_000L
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        const val GMAIL_BASE = "https://gmail.googleapis.com/gmail/v1/users/me"
        const val CALENDAR_BASE = "https://www.googleapis.com/calendar/v3"
        const val DRIVE_BASE = "https://www.googleapis.com/drive/v3"
        const val DRIVE_UPLOAD_BASE = "https://www.googleapis.com/upload/drive/v3"
        const val DOCS_BASE = "https://docs.googleapis.com/v1"
        const val SHEETS_BASE = "https://sheets.googleapis.com/v4"
        const val SLIDES_BASE = "https://slides.googleapis.com/v1"
        const val TASKS_BASE = "https://tasks.googleapis.com/tasks/v1"
        const val PEOPLE_BASE = "https://people.googleapis.com/v1"
        const val KEEP_BASE = "https://keep.googleapis.com/v1"

        const val MIME_GOOGLE_FOLDER = "application/vnd.google-apps.folder"
        const val MIME_GOOGLE_DOC = "application/vnd.google-apps.document"
        const val MIME_GOOGLE_SHEET = "application/vnd.google-apps.spreadsheet"
        const val MIME_GOOGLE_SLIDES = "application/vnd.google-apps.presentation"

        fun enc(value: String): String =
            URLEncoder.encode(value, StandardCharsets.UTF_8.name()).replace("+", "%20")

        fun escapeDriveQuery(raw: String): String =
            raw.replace("\\", "\\\\").replace("'", "\\'")

        fun normalizeKeepNoteName(raw: String): String {
            val clean = raw.trim().trimStart('/')
            return if (clean.startsWith("notes/")) clean else "notes/$clean"
        }

        fun buildCalendarTimeObject(
            iso: String,
            defaultTimeZoneId: String = java.util.TimeZone.getDefault().id
        ): JSONObject {
            val trimmed = iso.trim()
            if (Regex("^\\d{4}-\\d{2}-\\d{2}$").matches(trimmed)) {
                return JSONObject().put("date", trimmed)
            }
            val obj = JSONObject().put("dateTime", trimmed)
            val hasOffset = trimmed.endsWith("Z", ignoreCase = true) ||
                Regex("[+-]\\d{2}:\\d{2}$").containsMatchIn(trimmed)
            if (!hasOffset && defaultTimeZoneId.isNotBlank()) {
                obj.put("timeZone", defaultTimeZoneId)
            }
            return obj
        }

        fun computeDefaultEndIso(startIso: String): String {
            val trimmed = startIso.trim()
            if (Regex("^\\d{4}-\\d{2}-\\d{2}$").matches(trimmed)) {
                return runCatching {
                    java.time.LocalDate.parse(trimmed).plusDays(1).toString()
                }.getOrDefault(trimmed)
            }
            runCatching {
                return java.time.OffsetDateTime.parse(trimmed).plusHours(1).toString()
            }
            runCatching {
                return java.time.Instant.parse(trimmed).plusSeconds(3_600L).toString()
            }
            runCatching {
                return java.time.LocalDateTime.parse(trimmed).plusHours(1).toString()
            }
            return trimmed
        }

        fun parseRfc3339ToEpochMs(iso: String): Long {
            val clean = iso.trim()
            if (clean.isBlank()) return 0L
            return runCatching {
                java.time.Instant.parse(clean).toEpochMilli()
            }.getOrElse {
                runCatching { java.time.OffsetDateTime.parse(clean).toInstant().toEpochMilli() }.getOrDefault(0L)
            }
        }

        fun buildRfc2822Base64Url(
            to: String,
            subject: String,
            body: String,
            cc: String = "",
            bcc: String = "",
            inReplyTo: String = "",
            references: String = ""
        ): String {
            val mime = buildString {
                append("To: ${sanitizeHeader(to)}\r\n")
                if (cc.isNotBlank()) append("Cc: ${sanitizeHeader(cc)}\r\n")
                if (bcc.isNotBlank()) append("Bcc: ${sanitizeHeader(bcc)}\r\n")
                append("Subject: ${sanitizeHeader(subject)}\r\n")
                if (inReplyTo.isNotBlank()) append("In-Reply-To: ${sanitizeHeader(inReplyTo)}\r\n")
                if (references.isNotBlank()) append("References: ${sanitizeHeader(references)}\r\n")
                append("MIME-Version: 1.0\r\n")
                append("Content-Type: text/plain; charset=UTF-8\r\n")
                append("\r\n")
                append(body)
            }
            return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(mime.toByteArray(StandardCharsets.UTF_8))
        }

        private fun sanitizeHeader(v: String): String =
            v.replace("\r", " ").replace("\n", " ").trim()

        private fun extractHeadersMap(headers: JSONArray?): Map<String, String> {
            if (headers == null) return emptyMap()
            val out = HashMap<String, String>()
            for (i in 0 until headers.length()) {
                val h = headers.optJSONObject(i) ?: continue
                val name = h.optString("name", "").trim().lowercase()
                val value = h.optString("value", "").trim()
                if (name.isNotBlank()) out[name] = value
            }
            return out
        }

        private fun jsonStringList(arr: JSONArray?): List<String> {
            if (arr == null) return emptyList()
            return buildList {
                for (i in 0 until arr.length()) {
                    val v = arr.optString(i, "").trim()
                    if (v.isNotEmpty()) add(v)
                }
            }
        }

        fun decodeBase64UrlUtf8(raw: String): String {
            if (raw.isBlank()) return ""
            return runCatching {
                val cleaned = raw.trim().replace('-', '+').replace('_', '/')
                val padded = cleaned + "=".repeat((4 - cleaned.length % 4) % 4)
                String(Base64.getDecoder().decode(padded), StandardCharsets.UTF_8)
            }.getOrDefault("")
        }

        fun extractGmailBodyText(payload: JSONObject?): String {
            if (payload == null) return ""
            val plainParts = mutableListOf<String>()
            val htmlParts = mutableListOf<String>()

            fun walk(part: JSONObject) {
                val mime = part.optString("mimeType", "").lowercase()
                val data = part.optJSONObject("body")?.optString("data", "").orEmpty()
                if (data.isNotBlank()) {
                    val decoded = decodeBase64UrlUtf8(data)
                    if (mime.startsWith("text/plain")) {
                        plainParts.add(decoded)
                    } else if (mime.startsWith("text/html")) {
                        htmlParts.add(decoded)
                    }
                }
                val children = part.optJSONArray("parts") ?: return
                for (i in 0 until children.length()) {
                    children.optJSONObject(i)?.let { walk(it) }
                }
            }

            walk(payload)
            val chosen = if (plainParts.isNotEmpty()) {
                plainParts.joinToString("\n").trim()
            } else {
                stripHtml(htmlParts.joinToString("\n")).trim()
            }
            return chosen
        }

        fun extractGoogleDocPlainText(doc: JSONObject): String {
            val sb = StringBuilder()
            val content = doc.optJSONObject("body")?.optJSONArray("content") ?: return ""
            for (i in 0 until content.length()) {
                val el = content.optJSONObject(i) ?: continue
                el.optJSONObject("paragraph")?.optJSONArray("elements")?.let { elems ->
                    for (j in 0 until elems.length()) {
                        val run = elems.optJSONObject(j)?.optJSONObject("textRun")?.optString("content").orEmpty()
                        sb.append(run)
                    }
                }
                el.optJSONObject("table")?.optJSONArray("tableRows")?.let { rows ->
                    for (r in 0 until rows.length()) {
                        val cells = rows.optJSONObject(r)?.optJSONArray("tableCells") ?: continue
                        val rowText = mutableListOf<String>()
                        for (c in 0 until cells.length()) {
                            val cellContent = cells.optJSONObject(c)?.optJSONArray("content") ?: continue
                            val cellSb = StringBuilder()
                            for (k in 0 until cellContent.length()) {
                                cellContent.optJSONObject(k)?.optJSONObject("paragraph")?.optJSONArray("elements")?.let { pe ->
                                    for (m in 0 until pe.length()) {
                                        cellSb.append(pe.optJSONObject(m)?.optJSONObject("textRun")?.optString("content").orEmpty())
                                    }
                                }
                            }
                            rowText.add(cellSb.toString().trim())
                        }
                        if (rowText.any { it.isNotBlank() }) {
                            sb.append(rowText.joinToString(" | ")).append("\n")
                        }
                    }
                }
            }
            return sb.toString().trim()
        }

        private fun stripHtml(html: String): String = html
            .replace(Regex("(?is)<style.*?</style>"), " ")
            .replace(Regex("(?is)<script.*?</script>"), " ")
            .replace(Regex("(?i)<br\\s*/?>"), "\n")
            .replace(Regex("(?i)</p>|</div>|</li>"), "\n")
            .replace(Regex("<[^>]+>"), " ")
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace(Regex("[ \\t]+"), " ")
            .replace(Regex("\\n{3,}"), "\n\n")
            .trim()

        private fun extractGoogleError(rawBody: String, httpCode: Int): String {
            val parsed = runCatching { JSONObject(rawBody) }.getOrNull()
            val errObj = parsed?.optJSONObject("error")
            val message = errObj?.optString("message", "").orEmpty().trim()
            if (message.isNotBlank()) return "Google API HTTP $httpCode: $message"
            val topDesc = parsed?.optString("error_description", "").orEmpty().trim()
            if (topDesc.isNotBlank()) return "Google API HTTP $httpCode: $topDesc"
            return "Google API HTTP $httpCode"
        }
    }
}
