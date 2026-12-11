package com.sabet.cleaner.drive

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

class DriveHttpException(val code: Int, body: String) :
    IOException("Google Drive HTTP $code: ${body.take(300)}")

data class DriveFile(
    val id: String,
    val name: String,
    val mimeType: String,
    val size: Long,
    val md5: String?,
    val appProperties: Map<String, String>,
)

data class DriveAbout(val email: String?, val limit: Long?, val usage: Long) {
    /** null = unlimited (e.g. some Workspace accounts). */
    val free: Long? get() = limit?.let { it - usage }
}

/**
 * Minimal Google Drive v3 REST client (OkHttp, no Google API client library).
 * All calls are blocking and run on Dispatchers.IO.
 */
class DriveClient(private val tokenProvider: suspend (forceRefresh: Boolean) -> String) {

    private val http = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.MINUTES)
        .writeTimeout(5, TimeUnit.MINUTES)
        .build()

    private val json = "application/json; charset=UTF-8".toMediaType()

    companion object {
        private const val API = "https://www.googleapis.com/drive/v3"
        private const val UPLOAD = "https://www.googleapis.com/upload/drive/v3/files"
        const val FOLDER_MIME = "application/vnd.google-apps.folder"
        /** Must be a multiple of 256 KiB. */
        private const val CHUNK = 32 * 256 * 1024 // 8 MiB
        private const val FILE_FIELDS = "id,name,mimeType,size,md5Checksum,appProperties"
    }

    /** Runs [block] with a token; on HTTP 401 refreshes the token once and retries. */
    private suspend fun <T> authed(block: (token: String) -> T): T = withContext(Dispatchers.IO) {
        val token = tokenProvider(false)
        try {
            block(token)
        } catch (e: DriveHttpException) {
            if (e.code != 401) throw e
            block(tokenProvider(true))
        }
    }

    private fun Request.Builder.auth(token: String) = header("Authorization", "Bearer $token")

    private fun Response.bodyOrThrow(): String {
        val text = body?.string() ?: ""
        if (!isSuccessful) throw DriveHttpException(code, text)
        return text
    }

    private fun parseFile(o: JSONObject): DriveFile {
        val props = mutableMapOf<String, String>()
        o.optJSONObject("appProperties")?.let { p ->
            p.keys().forEach { k -> props[k] = p.optString(k) }
        }
        return DriveFile(
            id = o.getString("id"),
            name = o.optString("name"),
            mimeType = o.optString("mimeType"),
            size = o.optString("size", "0").toLongOrNull() ?: 0L,
            md5 = o.optString("md5Checksum").ifEmpty { null },
            appProperties = props,
        )
    }

    suspend fun about(): DriveAbout = authed { token ->
        val url = "$API/about".toHttpUrl().newBuilder()
            .addQueryParameter("fields", "user(emailAddress),storageQuota(limit,usage)")
            .build()
        http.newCall(Request.Builder().url(url).auth(token).build()).execute().use { r ->
            val o = JSONObject(r.bodyOrThrow())
            val q = o.optJSONObject("storageQuota")
            DriveAbout(
                email = o.optJSONObject("user")?.optString("emailAddress"),
                limit = q?.optString("limit")?.toLongOrNull(),
                usage = q?.optString("usage")?.toLongOrNull() ?: 0L,
            )
        }
    }

    private fun escape(s: String) = s.replace("\\", "\\\\").replace("'", "\\'")

    suspend fun findFolder(name: String, parentId: String?): String? = authed { token ->
        val parent = parentId ?: "root"
        val q = "mimeType='$FOLDER_MIME' and name='${escape(name)}' and '$parent' in parents and trashed=false"
        val url = "$API/files".toHttpUrl().newBuilder()
            .addQueryParameter("q", q)
            .addQueryParameter("fields", "files(id)")
            .addQueryParameter("spaces", "drive")
            .build()
        http.newCall(Request.Builder().url(url).auth(token).build()).execute().use { r ->
            val arr = JSONObject(r.bodyOrThrow()).optJSONArray("files")
            if (arr != null && arr.length() > 0) arr.getJSONObject(0).getString("id") else null
        }
    }

    suspend fun createFolder(name: String, parentId: String?): String = authed { token ->
        val meta = JSONObject().put("name", name).put("mimeType", FOLDER_MIME)
        if (parentId != null) meta.put("parents", org.json.JSONArray().put(parentId))
        val url = "$API/files?fields=id"
        http.newCall(
            Request.Builder().url(url).auth(token).post(meta.toString().toRequestBody(json)).build()
        ).execute().use { r -> JSONObject(r.bodyOrThrow()).getString("id") }
    }

    /** Returns true if the file/folder exists and is not in the trash. */
    suspend fun exists(id: String): Boolean = authed { token ->
        val url = "$API/files/$id?fields=id,trashed"
        http.newCall(Request.Builder().url(url).auth(token).build()).execute().use { r ->
            if (r.code == 404) return@use false
            !JSONObject(r.bodyOrThrow()).optBoolean("trashed", false)
        }
    }

    suspend fun listChildren(parentId: String): List<DriveFile> {
        val out = mutableListOf<DriveFile>()
        var pageToken: String? = null
        do {
            val pt = pageToken
            val page = authed { token ->
                val b = "$API/files".toHttpUrl().newBuilder()
                    .addQueryParameter("q", "'$parentId' in parents and trashed=false")
                    .addQueryParameter("fields", "nextPageToken,files($FILE_FIELDS)")
                    .addQueryParameter("pageSize", "1000")
                if (pt != null) b.addQueryParameter("pageToken", pt)
                http.newCall(Request.Builder().url(b.build()).auth(token).build()).execute()
                    .use { r -> JSONObject(r.bodyOrThrow()) }
            }
            val arr = page.optJSONArray("files")
            if (arr != null) for (i in 0 until arr.length()) out += parseFile(arr.getJSONObject(i))
            pageToken = page.optString("nextPageToken").ifEmpty { null }
        } while (pageToken != null)
        return out
    }

    data class UploadResult(val file: DriveFile, val localMd5: String)

    /**
     * Resumable upload in 8 MiB chunks. Computes the MD5 of what was sent so the
     * caller can compare it with the checksum Google Drive reports.
     */
    suspend fun upload(
        name: String,
        mime: String,
        parentId: String,
        size: Long,
        appProperties: Map<String, String>,
        open: () -> InputStream,
        onProgress: (sent: Long) -> Unit,
    ): UploadResult {
        val meta = JSONObject()
            .put("name", name)
            .put("mimeType", mime)
            .put("parents", org.json.JSONArray().put(parentId))
            .put("appProperties", JSONObject(appProperties))

        val sessionUrl = authed { token ->
            val url = "$UPLOAD?uploadType=resumable&fields=$FILE_FIELDS"
            http.newCall(
                Request.Builder().url(url).auth(token)
                    .header("X-Upload-Content-Type", mime)
                    .header("X-Upload-Content-Length", size.toString())
                    .post(meta.toString().toRequestBody(json))
                    .build()
            ).execute().use { r ->
                r.bodyOrThrow()
                r.header("Location") ?: throw IOException("No upload session URL")
            }
        }

        val digest = MessageDigest.getInstance("MD5")
        val buffer = ByteArray(CHUNK)
        var result: DriveFile? = null

        withContext(Dispatchers.IO) {
            open().use { input ->
                var offset = 0L
                while (offset < size && result == null) {
                    // Fill the buffer with the next chunk.
                    val want = minOf(CHUNK.toLong(), size - offset).toInt()
                    var len = 0
                    while (len < want) {
                        val n = input.read(buffer, len, want - len)
                        if (n < 0) break
                        len += n
                    }
                    if (len < want) throw IOException("File ended early (${offset + len} of $size bytes)")
                    digest.update(buffer, 0, len)

                    // Send this chunk; on errors ask the server how much it has and resume.
                    var sentInChunk = 0
                    var attempts = 0
                    var refreshToken = false
                    while (sentInChunk < len && result == null) {
                        val start = offset + sentInChunk
                        val end = offset + len - 1
                        val body = buffer.copyOfRange(sentInChunk, len).toRequestBody(null)
                        try {
                            val token = tokenProvider(refreshToken)
                            refreshToken = false
                            http.newCall(
                                Request.Builder().url(sessionUrl).auth(token)
                                    .header("Content-Range", "bytes $start-$end/$size")
                                    .put(body)
                                    .build()
                            ).execute().use { r ->
                                when {
                                    r.code == 308 -> {
                                        val committed = committedBytes(r)
                                        sentInChunk = (committed - offset).toInt().coerceIn(0, len)
                                        if (committed > end) sentInChunk = len
                                    }
                                    r.isSuccessful -> {
                                        result = parseFile(JSONObject(r.body!!.string()))
                                        sentInChunk = len
                                    }
                                    r.code in 500..599 || r.code == 429 ->
                                        throw IOException("Server busy (${r.code})")
                                    else -> throw DriveHttpException(r.code, r.body?.string() ?: "")
                                }
                            }
                        } catch (e: IOException) {
                            attempts++
                            if (attempts > 6) throw e
                            if (e is DriveHttpException) {
                                // Token expired during a long upload: refresh and resume.
                                if (e.code != 401) throw e
                                refreshToken = true
                            } else {
                                Thread.sleep(1000L shl attempts.coerceAtMost(5))
                            }
                            if (!refreshToken) {
                                // Ask the server how many bytes it actually received.
                                val status = runCatching { queryStatus(sessionUrl, size) }.getOrNull()
                                when {
                                    status?.file != null -> { result = status.file; sentInChunk = len }
                                    status != null ->
                                        sentInChunk = (status.committed - offset).toInt().coerceIn(0, len)
                                }
                            }
                        }
                        onProgress(offset + sentInChunk)
                    }
                    offset += len
                }
            }
        }

        val file = result ?: throw IOException("Upload did not finish")
        val localMd5 = digest.digest().joinToString("") { "%02x".format(it) }
        return UploadResult(file, localMd5)
    }

    private fun committedBytes(r: Response): Long {
        // "Range: bytes=0-12345" -> 12346 bytes stored
        val range = r.header("Range") ?: return 0L
        return range.substringAfter('-').toLongOrNull()?.plus(1) ?: 0L
    }

    private class UploadStatus(val committed: Long, val file: DriveFile?)

    /** Asks the upload session how many bytes it holds (or returns the file if complete). */
    private suspend fun queryStatus(sessionUrl: String, size: Long): UploadStatus {
        val token = tokenProvider(false)
        return http.newCall(
            Request.Builder().url(sessionUrl).auth(token)
                .header("Content-Range", "bytes */$size")
                .put(ByteArray(0).toRequestBody(null))
                .build()
        ).execute().use { r ->
            when {
                r.code == 308 -> UploadStatus(committedBytes(r), null)
                r.isSuccessful -> UploadStatus(size, parseFile(JSONObject(r.body!!.string())))
                else -> throw DriveHttpException(r.code, r.body?.string() ?: "")
            }
        }
    }

    /** Streams the file content into [out]. */
    suspend fun download(fileId: String, out: OutputStream, onProgress: (Long) -> Unit) = authed { token ->
        val url = "$API/files/$fileId?alt=media"
        http.newCall(Request.Builder().url(url).auth(token).build()).execute().use { r ->
            if (!r.isSuccessful) throw DriveHttpException(r.code, r.body?.string() ?: "")
            val input = r.body!!.byteStream()
            val buf = ByteArray(256 * 1024)
            var total = 0L
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                total += n
                onProgress(total)
            }
            out.flush()
        }
    }

    /** Downloads a JPEG thumbnail (longest side ≈ [px]) of an image/video. Returns false if none. */
    suspend fun thumbnail(fileId: String, px: Int, out: OutputStream): Boolean = authed { token ->
        val link = http.newCall(
            Request.Builder().url("$API/files/$fileId?fields=thumbnailLink").auth(token).build()
        ).execute().use { r -> JSONObject(r.bodyOrThrow()).optString("thumbnailLink") }
        if (link.isEmpty()) return@authed false
        val sized = link.replace(Regex("=s\\d+$"), "=s$px")
        http.newCall(Request.Builder().url(sized).auth(token).build()).execute().use { r ->
            if (!r.isSuccessful) return@use false
            r.body!!.byteStream().copyTo(out)
            true
        }
    }
}
