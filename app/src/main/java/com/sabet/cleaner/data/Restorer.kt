package com.sabet.cleaner.data

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import com.sabet.cleaner.drive.DriveFolders
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.resume

/** Downloads one item from Drive back to the phone and removes its placeholder. */
object Restorer {

    suspend fun restore(context: Context, item: CloudItem, onProgress: (Long) -> Unit): Uri {
        val uri = if (Environment.isExternalStorageManager()) {
            restoreToOriginalPath(context, item, onProgress)
        } else {
            restoreViaMediaStore(context, item, onProgress)
        }
        Placeholder.delete(context, item.placeholder)
        val db = OffloadDb.get(context)
        db.setPlaceholder(item.id, null)
        db.setStatus(item.id, Status.RESTORED, localUri = uri.toString())
        return uri
    }

    /** Exact original folder and name (works for any folder, e.g. WhatsApp). */
    private suspend fun restoreToOriginalPath(
        context: Context,
        item: CloudItem,
        onProgress: (Long) -> Unit,
    ): Uri {
        val drive = DriveFolders.client(context)
        val target = withContext(Dispatchers.IO) {
            val dir = File(Environment.getExternalStorageDirectory(), item.relativePath)
            dir.mkdirs()
            var f = File(dir, item.name)
            if (f.exists()) {
                val base = item.name.substringBeforeLast('.')
                val ext = item.name.substringAfterLast('.', "")
                var n = 1
                while (f.exists()) {
                    f = File(dir, if (ext.isEmpty()) "$base ($n)" else "$base ($n).$ext")
                    n++
                }
            }
            f
        }
        val part = File(target.parentFile, ".${target.name}.part")
        try {
            withContext(Dispatchers.IO) {
                part.outputStream().use { out -> drive.download(item.driveId, out, onProgress) }
            }
            withContext(Dispatchers.IO) {
                if (!part.renameTo(target)) error("Could not save ${item.name}")
                if (item.dateMs > 0) target.setLastModified(item.dateMs)
            }
        } catch (e: Exception) {
            part.delete()
            throw e
        }
        return scan(context, target, item.mime) ?: Uri.fromFile(target)
    }

    private suspend fun scan(context: Context, file: File, mime: String): Uri? =
        suspendCancellableCoroutine { cont ->
            MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), arrayOf(mime)) { _, uri ->
                if (cont.isActive) cont.resume(uri)
            }
        }

    private suspend fun restoreViaMediaStore(
        context: Context,
        item: CloudItem,
        onProgress: (Long) -> Unit,
    ): Uri {
        val resolver = context.contentResolver
        val drive = DriveFolders.client(context)
        val collection = MediaScanner.collection(item.type)

        fun insert(relPath: String): Uri? = resolver.insert(
            collection,
            ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, item.name)
                put(MediaStore.MediaColumns.MIME_TYPE, item.mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
                if (item.type != MediaType.AUDIO) put(MediaStore.MediaColumns.DATE_TAKEN, item.dateMs)
            },
        )

        // Some folders (e.g. Android/media/…) can't be written without "All files access".
        val fallback = when (item.type) {
            MediaType.IMAGE -> "Pictures/Restored/"
            MediaType.VIDEO -> "Movies/Restored/"
            MediaType.AUDIO -> "Music/Restored/"
        }
        val uri = runCatching { insert(item.relativePath.ifEmpty { fallback }) }.getOrNull()
            ?: insert(fallback)
            ?: error("Could not create ${item.name}")

        try {
            withContext(Dispatchers.IO) {
                resolver.openOutputStream(uri, "w")!!.use { out -> drive.download(item.driveId, out, onProgress) }
            }
            resolver.update(
                uri,
                ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                null, null,
            )
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
        return uri
    }
}
