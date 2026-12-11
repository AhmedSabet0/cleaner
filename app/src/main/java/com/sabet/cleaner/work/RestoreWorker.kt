package com.sabet.cleaner.work

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.sabet.cleaner.data.CloudItem
import com.sabet.cleaner.data.MediaScanner
import com.sabet.cleaner.data.MediaType
import com.sabet.cleaner.data.OffloadDb
import com.sabet.cleaner.data.Prefs
import com.sabet.cleaner.data.Status
import com.sabet.cleaner.data.formatBytes
import com.sabet.cleaner.drive.DriveFolders
import com.sabet.cleaner.drive.NeedsSignInException

/** Downloads every item marked RESTORE_QUEUED back into the phone's gallery / music. */
class RestoreWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    private val db = OffloadDb.get(context)
    private val prefs = Prefs(context)

    override suspend fun getForegroundInfo() =
        Notifier.progress(applicationContext, Notifier.ID_RESTORE, "Restoring files", "Preparing…", -1)

    override suspend fun doWork(): Result {
        setForeground(getForegroundInfo())
        val queue = db.byStatus(Status.RESTORE_QUEUED)
        val total = queue.sumOf { it.size }
        val free = MediaScanner.storage().freeBytes
        if (total > free) {
            val msg = "Need ${formatBytes(total)} but only ${formatBytes(free)} is free on the phone. Restore fewer files."
            db.setStatusBulk(queue.map { it.id }, Status.OFFLOADED)
            return done("Not enough space", msg, false)
        }

        var ok = 0
        var failed = 0
        var bytesDone = 0L
        for ((i, item) in queue.withIndex()) {
            if (isStopped) break
            setProgress(
                workDataOf(
                    OffloadWorker.KEY_DONE to i, OffloadWorker.KEY_TOTAL to queue.size,
                    OffloadWorker.KEY_BYTES_DONE to bytesDone, OffloadWorker.KEY_BYTES_TOTAL to total,
                    OffloadWorker.KEY_CURRENT to item.name,
                )
            )
            try {
                val uri = restoreOne(item) { got ->
                    val pct = if (total > 0) ((bytesDone + got) * 100 / total).toInt() else 0
                    setForegroundAsync(
                        Notifier.progress(
                            applicationContext, Notifier.ID_RESTORE, "Restoring files",
                            "${i + 1}/${queue.size}: ${item.name}", pct,
                        )
                    )
                }
                db.setStatus(item.id, Status.RESTORED, localUri = uri.toString())
                ok++
            } catch (e: NeedsSignInException) {
                releaseLeftovers(queue)
                return done("Sign in needed", e.message ?: "", false)
            } catch (e: Exception) {
                db.setStatus(item.id, Status.OFFLOADED)
                failed++
            }
            bytesDone += item.size
        }
        // Anything left (cancelled) goes back to the cloud list.
        releaseLeftovers(queue)

        val msg = "Restored $ok file(s)" + if (failed > 0) ", $failed failed." else "."
        return done("Restore finished", msg, failed == 0)
    }

    private suspend fun restoreOne(item: CloudItem, onProgress: (Long) -> Unit): Uri {
        val resolver = applicationContext.contentResolver
        val drive = DriveFolders.client(applicationContext)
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

        // Try the original folder first; some folders (e.g. Android/media/…) are not
        // writable by other apps, so fall back to a "Restored" folder.
        val fallback = when (item.type) {
            MediaType.IMAGE -> "Pictures/Restored/"
            MediaType.VIDEO -> "Movies/Restored/"
            MediaType.AUDIO -> "Music/Restored/"
        }
        val uri = runCatching { insert(item.relativePath.ifEmpty { fallback }) }.getOrNull()
            ?: insert(fallback)
            ?: error("Could not create ${item.name}")

        try {
            resolver.openOutputStream(uri, "w")!!.use { out ->
                drive.download(item.driveId, out, onProgress)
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

    /** Items of this run that were not restored go back to the cloud list. */
    private fun releaseLeftovers(queue: List<CloudItem>) {
        val mine = queue.map { it.id }.toSet()
        db.setStatusBulk(
            db.byStatus(Status.RESTORE_QUEUED).map { it.id }.filter { it in mine },
            Status.OFFLOADED,
        )
    }

    private fun done(title: String, msg: String, ok: Boolean): Result {
        prefs.lastResult = "$title — $msg"
        Notifier.result(applicationContext, title, msg)
        val data = workDataOf(OffloadWorker.KEY_MESSAGE to msg)
        return if (ok) Result.success(data) else Result.failure(data)
    }
}
