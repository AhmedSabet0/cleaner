package com.sabet.cleaner.data

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import org.json.JSONObject
import java.io.File

/**
 * A tiny "<name>.cloud" file left where the real file used to be.
 * Opening it from any file manager launches Cleaner, which downloads the real
 * file from Google Drive, puts it back in place and opens it.
 */
object Placeholder {
    const val EXT = ".cloud"
    private const val MAGIC = "#CLEANER-PLACEHOLDER v1"

    data class Info(
        val driveId: String,
        val name: String,
        val relativePath: String,
        val mime: String,
        val size: Long,
        val md5: String?,
        val dateMs: Long,
        val type: MediaType,
    )

    private fun encode(item: CloudItem): String {
        val o = JSONObject()
            .put("driveId", item.driveId)
            .put("name", item.name)
            .put("relPath", item.relativePath)
            .put("mime", item.mime)
            .put("size", item.size)
            .put("md5", item.md5 ?: "")
            .put("dateMs", item.dateMs)
            .put("type", item.type.name)
        return "$MAGIC\n" +
            "This file is stored in Google Drive (Cleaner Backup).\n" +
            "Open it with the Cleaner app to download the original (${formatBytes(item.size)}).\n" +
            o.toString() + "\n"
    }

    fun decode(text: String): Info? {
        if (!text.startsWith(MAGIC)) return null
        val line = text.lineSequence().firstOrNull { it.trimStart().startsWith("{") } ?: return null
        return runCatching {
            val o = JSONObject(line)
            Info(
                driveId = o.getString("driveId"),
                name = o.getString("name"),
                relativePath = o.optString("relPath"),
                mime = o.optString("mime", "application/octet-stream"),
                size = o.optLong("size"),
                md5 = o.optString("md5").ifEmpty { null },
                dateMs = o.optLong("dateMs"),
                type = MediaType.valueOf(o.optString("type", MediaType.IMAGE.name)),
            )
        }.getOrNull()
    }

    /** Reads a placeholder from a uri handed over by a file manager. */
    fun read(context: Context, uri: Uri): Info? = runCatching {
        context.contentResolver.openInputStream(uri)?.use { input ->
            val buf = ByteArray(8 * 1024)
            val n = input.read(buf)
            if (n <= 0) null else decode(String(buf, 0, n, Charsets.UTF_8))
        }
    }.getOrNull()

    /**
     * Writes the stand-in file. With "All files access" it goes right next to where the
     * original was; otherwise into Documents/Cleaner/<original folder>.
     * Returns a reference to store in the DB, or null on failure.
     */
    fun write(context: Context, item: CloudItem): String? = runCatching {
        val text = encode(item).toByteArray(Charsets.UTF_8)
        if (Environment.isExternalStorageManager()) {
            val dir = File(Environment.getExternalStorageDirectory(), item.relativePath)
            dir.mkdirs()
            val f = File(dir, item.name + EXT)
            f.writeBytes(text)
            if (item.dateMs > 0) f.setLastModified(item.dateMs)
            "file:" + f.absolutePath
        } else {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, item.name + EXT)
                put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "Documents/Cleaner/" + item.relativePath)
            }
            val uri = context.contentResolver.insert(
                MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values,
            ) ?: return@runCatching null
            context.contentResolver.openOutputStream(uri, "w")!!.use { it.write(text) }
            uri.toString()
        }
    }.getOrNull()

    fun delete(context: Context, ref: String?) {
        if (ref == null) return
        runCatching {
            if (ref.startsWith("file:")) File(ref.removePrefix("file:")).delete()
            else context.contentResolver.delete(Uri.parse(ref), null, null)
        }
    }
}
