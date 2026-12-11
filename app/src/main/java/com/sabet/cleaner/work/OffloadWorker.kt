package com.sabet.cleaner.work

import android.content.Context
import android.os.Environment
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.sabet.cleaner.data.CloudItem
import com.sabet.cleaner.data.GB
import com.sabet.cleaner.data.MediaItem
import com.sabet.cleaner.data.MediaScanner
import com.sabet.cleaner.data.OffloadDb
import com.sabet.cleaner.data.Placeholder
import com.sabet.cleaner.data.Prefs
import com.sabet.cleaner.data.Status
import com.sabet.cleaner.data.formatBytes
import com.sabet.cleaner.drive.DriveFolders
import com.sabet.cleaner.drive.NeedsSignInException
import java.io.File

/**
 * Uploads media to Google Drive until the phone's used space reaches the target,
 * verifies every upload by MD5, and only then removes the local file.
 */
class OffloadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    companion object {
        const val KEY_DONE = "done"
        const val KEY_TOTAL = "total"
        const val KEY_BYTES_DONE = "bytes_done"
        const val KEY_BYTES_TOTAL = "bytes_total"
        const val KEY_CURRENT = "current"
        const val KEY_MESSAGE = "message"

        /** Keep this much free in Drive as a safety margin. */
        private const val DRIVE_MARGIN = 200_000_000L
    }

    private val prefs = Prefs(context)
    private val db = OffloadDb.get(context)

    override suspend fun getForegroundInfo() =
        Notifier.progress(applicationContext, Notifier.ID_OFFLOAD, "Freeing up space", "Preparing…", -1)

    override suspend fun doWork(): Result {
        setForeground(getForegroundInfo())
        return try {
            run()
        } catch (e: NeedsSignInException) {
            finish("Sign in needed", e.message ?: "Open Cleaner and sign in to Google Drive again.", false)
        } catch (e: Exception) {
            finish("Freeing space failed", e.message ?: e.toString(), false)
        }
    }

    private suspend fun run(): Result {
        val ctx = applicationContext
        val drive = DriveFolders.client(ctx)

        val about = drive.about()
        about.email?.let { prefs.accountEmail = it }

        val plan = MediaScanner.buildPlan(ctx, prefs)
        if (plan.neededBytes <= 0) {
            return finish("Nothing to do", "Used space is already at or below ${prefs.targetUsedGb} GB.", true)
        }

        // Skip files already uploaded and waiting for delete confirmation.
        val pending = db.byStatus(Status.PENDING_DELETE).map { it.localUri }.toSet()
        var items = plan.items.filter { it.uri.toString() !in pending }

        // Don't plan more than Google Drive can hold.
        about.free?.let { free ->
            val room = free - DRIVE_MARGIN
            var sum = 0L
            items = items.filter { item ->
                val existing = db.findSame(item.relativePath, item.name, item.size)
                if (existing != null) return@filter true // no upload needed
                if (sum + item.size <= room) { sum += item.size; true } else false
            }
            if (items.isEmpty()) {
                return finish(
                    "Google Drive is full",
                    "Only ${formatBytes(free.coerceAtLeast(0))} free in Drive. Free up Drive space or upgrade your Google One plan.",
                    false,
                )
            }
        }

        val totalBytes = items.sumOf { it.size }
        var bytesDone = 0L
        var freed = 0L
        var uploaded = 0
        var waitingConfirm = 0
        var failed = 0
        val allFiles = Environment.isExternalStorageManager()

        for ((index, item) in items.withIndex()) {
            if (isStopped) break
            if (MediaScanner.storage().usedBytes <= prefs.targetUsedGb.toLong() * GB) break

            val label = "${index + 1}/${items.size}: ${item.name}"
            report(index, items.size, bytesDone, totalBytes, item.name)

            val record = try {
                uploadOne(item) { sent ->
                    val pct = if (totalBytes > 0) ((bytesDone + sent) * 100 / totalBytes).toInt() else 0
                    setForegroundAsync(Notifier.progress(ctx, Notifier.ID_OFFLOAD, "Uploading to Drive", label, pct))
                }
            } catch (e: NeedsSignInException) {
                throw e
            } catch (e: Exception) {
                failed++
                null
            }
            bytesDone += item.size
            if (record == null) continue
            uploaded++

            if (allFiles && deleteLocal(item)) {
                db.setStatus(record, Status.OFFLOADED)
                db.byId(record)?.let { db.setPlaceholder(record, Placeholder.write(applicationContext, it)) }
                freed += item.size
            } else {
                db.setStatus(record, Status.PENDING_DELETE)
                waitingConfirm++
            }
        }

        val msg = buildString {
            append("Uploaded $uploaded file(s), freed ${formatBytes(freed)}.")
            if (waitingConfirm > 0) append(" $waitingConfirm file(s) are backed up and wait for your delete confirmation in the app.")
            if (failed > 0) append(" $failed file(s) failed and were kept on the phone.")
            if (isStopped) append(" Stopped early.")
        }
        return finish("Freeing space finished", msg, true)
    }

    /** Uploads (or reuses an existing Drive copy) and returns the DB row id. */
    private suspend fun uploadOne(item: MediaItem, onProgress: (Long) -> Unit): Long {
        val ctx = applicationContext
        val resolver = ctx.contentResolver

        // Already in Drive (e.g. restored before and untouched)? Skip re-upload.
        db.findSame(item.relativePath, item.name, item.size)?.let { existing ->
            if (existing.status == Status.RESTORED) {
                db.setStatus(existing.id, Status.PENDING_DELETE, localUri = item.uri.toString(), localPath = item.dataPath)
                return existing.id
            }
        }

        // Use the real on-disk size; MediaStore can be stale.
        val size = resolver.openFileDescriptor(item.uri, "r")?.use { it.statSize } ?: item.size
        val drive = DriveFolders.client(ctx)
        val folder = DriveFolders.forItem(drive, prefs, item.type, item.relativePath)

        val props = mapOf(
            "relPath" to utf8Prefix(item.relativePath, 110),
            "dateMs" to item.dateMs.toString(),
            "type" to item.type.name,
        )
        val res = drive.upload(
            name = item.name,
            mime = item.mime,
            parentId = folder,
            size = size,
            appProperties = props,
            open = { resolver.openInputStream(item.uri) ?: error("Cannot open ${item.name}") },
            onProgress = onProgress,
        )

        // Verify before anything gets deleted.
        if (res.file.size != size || (res.file.md5 != null && !res.file.md5.equals(res.localMd5, true))) {
            error("Checksum mismatch for ${item.name}; local file kept")
        }

        val id = db.insert(
            CloudItem(
                id = 0, driveId = res.file.id, name = item.name, relativePath = item.relativePath,
                mime = item.mime, size = size, md5 = res.file.md5 ?: res.localMd5, dateMs = item.dateMs,
                type = item.type, status = Status.PENDING_DELETE, localUri = item.uri.toString(),
                localPath = item.dataPath, offloadedAt = System.currentTimeMillis(),
            )
        )
        return if (id > 0) id else db.byDriveId(res.file.id)!!.id
    }

    /** Deletes the local copy silently (needs "All files access"). */
    private fun deleteLocal(item: MediaItem): Boolean {
        val resolver = applicationContext.contentResolver
        val path = item.dataPath
        val file = path?.let { File(it) }
        if (file != null && file.exists()) {
            if (file.delete()) {
                runCatching { resolver.delete(item.uri, null, null) }
                return true
            }
        }
        return runCatching { resolver.delete(item.uri, null, null) > 0 }.getOrDefault(false) ||
            (file != null && !file.exists())
    }

    private suspend fun report(done: Int, total: Int, bytesDone: Long, bytesTotal: Long, current: String) {
        setProgress(
            workDataOf(
                KEY_DONE to done, KEY_TOTAL to total,
                KEY_BYTES_DONE to bytesDone, KEY_BYTES_TOTAL to bytesTotal,
                KEY_CURRENT to current,
            )
        )
    }

    private fun finish(title: String, message: String, ok: Boolean): Result {
        prefs.lastResult = "$title — $message"
        Notifier.result(applicationContext, title, message)
        val data = workDataOf(KEY_MESSAGE to message)
        return if (ok) Result.success(data) else Result.failure(data)
    }

    /** Drive limits each appProperty (key + value) to 124 UTF-8 bytes. */
    private fun utf8Prefix(s: String, maxBytes: Int): String {
        val sb = StringBuilder()
        var bytes = 0
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            val n = String(Character.toChars(cp)).toByteArray(Charsets.UTF_8).size
            if (bytes + n > maxBytes) break
            sb.appendCodePoint(cp)
            bytes += n
            i += Character.charCount(cp)
        }
        return sb.toString()
    }
}
