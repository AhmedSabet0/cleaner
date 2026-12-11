package com.sabet.cleaner.docs

import android.content.Context
import com.sabet.cleaner.data.CloudItem
import com.sabet.cleaner.drive.DriveFolders
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Temporary local copies of Drive files, used when another app (WhatsApp, Gmail…)
 * picks a file through Cleaner. Kept in the app cache and trimmed to [MAX_BYTES].
 */
object DocCache {
    private const val MAX_BYTES = 3_000_000_000L
    private val locks = ConcurrentHashMap<String, Mutex>()

    private fun dir(context: Context) = File(context.cacheDir, "docs").apply { mkdirs() }
    private fun thumbDir(context: Context) = File(context.cacheDir, "thumbs").apply { mkdirs() }

    fun cachedFile(context: Context, item: CloudItem): File =
        File(File(dir(context), item.driveId).apply { mkdirs() }, item.name)

    /** Returns a complete local copy, downloading it from Drive first if needed. */
    suspend fun fetch(context: Context, item: CloudItem, onProgress: (Long) -> Unit = {}): File {
        val lock = locks.getOrPut(item.driveId) { Mutex() }
        return lock.withLock {
            val file = cachedFile(context, item)
            if (file.exists() && file.length() == item.size) {
                file.setLastModified(System.currentTimeMillis())
                return@withLock file
            }
            trim(context, item.size)
            val part = File(file.parentFile, file.name + ".part")
            try {
                withContext(Dispatchers.IO) {
                    part.outputStream().use { out ->
                        DriveFolders.client(context).download(item.driveId, out, onProgress)
                    }
                    if (!part.renameTo(file)) error("Could not save ${item.name}")
                }
            } catch (e: Exception) {
                part.delete()
                throw e
            }
            file
        }
    }

    /** Thumbnail JPEG for images/videos, or null if Drive has none. */
    suspend fun thumbnail(context: Context, item: CloudItem, px: Int): File? {
        val f = File(thumbDir(context), "${item.driveId}_$px.jpg")
        if (f.exists() && f.length() > 0) return f
        return withContext(Dispatchers.IO) {
            val ok = runCatching {
                f.outputStream().use { DriveFolders.client(context).thumbnail(item.driveId, px, it) }
            }.getOrDefault(false)
            if (ok && f.length() > 0) f else { f.delete(); null }
        }
    }

    /** Deletes least-recently-used copies until [incoming] more bytes fit under the cap. */
    private fun trim(context: Context, incoming: Long) {
        val files = dir(context).walkTopDown().filter { it.isFile }.toMutableList()
        var total = files.sumOf { it.length() }
        files.sortBy { it.lastModified() }
        for (f in files) {
            if (total + incoming <= MAX_BYTES) break
            total -= f.length()
            f.delete()
        }
    }

    fun clear(context: Context) {
        dir(context).deleteRecursively()
        thumbDir(context).deleteRecursively()
    }
}
