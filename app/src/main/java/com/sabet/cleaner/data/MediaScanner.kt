package com.sabet.cleaner.data

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore

const val GB = 1_000_000_000L

data class MediaItem(
    val uri: Uri,
    val name: String,
    val relativePath: String,
    val size: Long,
    val mime: String,
    val dateMs: Long,
    val type: MediaType,
    val dataPath: String?,
)

data class StorageInfo(val totalBytes: Long, val freeBytes: Long) {
    val usedBytes: Long get() = totalBytes - freeBytes
}

data class Plan(
    val items: List<MediaItem>,
    val neededBytes: Long,
    val candidatesCount: Int,
    val candidatesBytes: Long,
) {
    val plannedBytes: Long get() = items.sumOf { it.size }
}

object MediaScanner {

    fun storage(): StorageInfo {
        val stat = StatFs(Environment.getExternalStorageDirectory().path)
        return StorageInfo(stat.totalBytes, stat.availableBytes)
    }

    fun collection(type: MediaType): Uri = when (type) {
        MediaType.IMAGE -> MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        MediaType.VIDEO -> MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        MediaType.AUDIO -> MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    }

    /** Lists media files on the phone's internal storage that are allowed to be offloaded. */
    fun scan(context: Context, prefs: Prefs): List<MediaItem> {
        val types = buildList {
            if (prefs.includeVideos) add(MediaType.VIDEO)
            if (prefs.includeImages) add(MediaType.IMAGE)
            if (prefs.includeAudio) add(MediaType.AUDIO)
        }
        val cutoffMs = System.currentTimeMillis() - prefs.keepRecentDays * 86_400_000L
        return types.flatMap { scanType(context, it, cutoffMs, prefs.skipFavorites) }
    }

    private fun scanType(
        context: Context,
        type: MediaType,
        cutoffMs: Long,
        skipFavorites: Boolean,
    ): List<MediaItem> {
        val col = collection(type)
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.RELATIVE_PATH,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.DATE_TAKEN,
            MediaStore.MediaColumns.DATE_ADDED,
            MediaStore.MediaColumns.DATE_MODIFIED,
            MediaStore.MediaColumns.DATA,
        )
        val where = StringBuilder(
            "${MediaStore.MediaColumns.SIZE} > 0 AND ${MediaStore.MediaColumns.IS_PENDING} = 0"
        )
        if (skipFavorites) where.append(" AND ${MediaStore.MediaColumns.IS_FAVORITE} = 0")
        if (type == MediaType.AUDIO) {
            // Never touch ringtones / notification / alarm sounds.
            where.append(
                " AND ${MediaStore.Audio.Media.IS_RINGTONE} = 0" +
                    " AND ${MediaStore.Audio.Media.IS_NOTIFICATION} = 0" +
                    " AND ${MediaStore.Audio.Media.IS_ALARM} = 0"
            )
        }

        val out = mutableListOf<MediaItem>()
        context.contentResolver.query(col, projection, where.toString(), null, null)?.use { c ->
            val iId = c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            val iName = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
            val iRel = c.getColumnIndexOrThrow(MediaStore.MediaColumns.RELATIVE_PATH)
            val iSize = c.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
            val iMime = c.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
            val iTaken = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_TAKEN)
            val iAdded = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_ADDED)
            val iMod = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)
            val iData = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATA)
            while (c.moveToNext()) {
                val rel = c.getString(iRel) ?: ""
                // Skip app-private and hidden folders.
                if (rel.startsWith("Android/data/") || rel.startsWith("Android/obb/")) continue
                if (rel.split('/').any { it.startsWith(".") }) continue

                val taken = if (c.isNull(iTaken)) 0L else c.getLong(iTaken)
                val dateMs = when {
                    taken > 0 -> taken
                    !c.isNull(iMod) && c.getLong(iMod) > 0 -> c.getLong(iMod) * 1000
                    else -> c.getLong(iAdded) * 1000
                }
                if (dateMs > cutoffMs) continue

                val id = c.getLong(iId)
                out += MediaItem(
                    uri = ContentUris.withAppendedId(col, id),
                    name = c.getString(iName) ?: "file_$id",
                    relativePath = rel,
                    size = c.getLong(iSize),
                    mime = c.getString(iMime) ?: "application/octet-stream",
                    dateMs = dateMs,
                    type = type,
                    dataPath = c.getString(iData),
                )
            }
        }
        return out
    }

    /** Picks files until enough space would be freed to reach the target. */
    fun buildPlan(context: Context, prefs: Prefs): Plan {
        val storage = storage()
        val needed = (storage.usedBytes - prefs.targetUsedGb.toLong() * GB).coerceAtLeast(0)
        val candidates = scan(context, prefs)
        val sorted = when (prefs.order) {
            Order.OLDEST_FIRST -> candidates.sortedBy { it.dateMs }
            Order.LARGEST_FIRST -> candidates.sortedByDescending { it.size }
        }
        val picked = mutableListOf<MediaItem>()
        var sum = 0L
        if (needed > 0) {
            for (item in sorted) {
                if (sum >= needed) break
                picked += item
                sum += item.size
            }
        }
        return Plan(picked, needed, candidates.size, candidates.sumOf { it.size })
    }
}

fun formatBytes(bytes: Long): String {
    val b = bytes.toDouble()
    return when {
        b >= GB -> String.format("%.2f GB", b / GB)
        b >= 1_000_000 -> String.format("%.1f MB", b / 1_000_000)
        b >= 1_000 -> String.format("%.0f KB", b / 1_000)
        else -> "$bytes B"
    }
}
