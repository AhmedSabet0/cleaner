package com.sabet.cleaner.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.sabet.cleaner.docs.CleanerDocumentsProvider

enum class MediaType(val folderName: String) {
    IMAGE("Images"), VIDEO("Videos"), AUDIO("Audio")
}

object Status {
    /** Uploaded and verified, but the local file still needs user-confirmed deletion. */
    const val PENDING_DELETE = "PENDING_DELETE"
    /** Lives only in Google Drive now. */
    const val OFFLOADED = "OFFLOADED"
    /** User asked to bring it back; RestoreWorker will download it. */
    const val RESTORE_QUEUED = "RESTORE_QUEUED"
    /** Downloaded back to the phone (Drive copy is kept as a backup). */
    const val RESTORED = "RESTORED"
}

data class CloudItem(
    val id: Long,
    val driveId: String,
    val name: String,
    val relativePath: String,
    val mime: String,
    val size: Long,
    val md5: String?,
    val dateMs: Long,
    val type: MediaType,
    val status: String,
    val localUri: String?,
    val localPath: String?,
    val offloadedAt: Long,
    /** Where the small ".cloud" stand-in file lives ("file:/…" path or content:// uri). */
    val placeholder: String? = null,
)

/** Local index of everything the app has put in Google Drive. */
class OffloadDb private constructor(private val appContext: Context) :
    SQLiteOpenHelper(appContext, "offload.db", null, 2) {

    companion object {
        @Volatile private var instance: OffloadDb? = null
        fun get(context: Context): OffloadDb =
            instance ?: synchronized(this) {
                instance ?: OffloadDb(context.applicationContext).also { instance = it }
            }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE items (
              id INTEGER PRIMARY KEY AUTOINCREMENT,
              drive_id TEXT NOT NULL UNIQUE,
              name TEXT NOT NULL,
              rel_path TEXT NOT NULL,
              mime TEXT NOT NULL,
              size INTEGER NOT NULL,
              md5 TEXT,
              date_ms INTEGER NOT NULL,
              type TEXT NOT NULL,
              status TEXT NOT NULL,
              local_uri TEXT,
              local_path TEXT,
              offloaded_at INTEGER NOT NULL,
              placeholder TEXT
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_status ON items(status)")
        db.execSQL("CREATE INDEX idx_local ON items(rel_path, name, size)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) db.execSQL("ALTER TABLE items ADD COLUMN placeholder TEXT")
    }

    private fun Cursor.toItem() = CloudItem(
        id = getLong(getColumnIndexOrThrow("id")),
        driveId = getString(getColumnIndexOrThrow("drive_id")),
        name = getString(getColumnIndexOrThrow("name")),
        relativePath = getString(getColumnIndexOrThrow("rel_path")),
        mime = getString(getColumnIndexOrThrow("mime")),
        size = getLong(getColumnIndexOrThrow("size")),
        md5 = getString(getColumnIndexOrThrow("md5")),
        dateMs = getLong(getColumnIndexOrThrow("date_ms")),
        type = MediaType.valueOf(getString(getColumnIndexOrThrow("type"))),
        status = getString(getColumnIndexOrThrow("status")),
        localUri = getString(getColumnIndexOrThrow("local_uri")),
        localPath = getString(getColumnIndexOrThrow("local_path")),
        offloadedAt = getLong(getColumnIndexOrThrow("offloaded_at")),
        placeholder = getString(getColumnIndexOrThrow("placeholder")),
    )

    private fun query(where: String?, args: Array<String>?, order: String = "date_ms DESC"): List<CloudItem> =
        readableDatabase.query("items", null, where, args, null, null, order).use { c ->
            buildList { while (c.moveToNext()) add(c.toItem()) }
        }

    fun all(): List<CloudItem> = query(null, null)

    fun byStatus(vararg statuses: String): List<CloudItem> =
        query(
            "status IN (${statuses.joinToString(",") { "?" }})",
            arrayOf(*statuses),
        )

    fun byId(id: Long): CloudItem? = query("id = ?", arrayOf(id.toString())).firstOrNull()

    fun setPlaceholder(id: Long, ref: String?) {
        val v = ContentValues().apply { put("placeholder", ref) }
        writableDatabase.update("items", v, "id = ?", arrayOf(id.toString()))
    }

    fun byDriveId(driveId: String): CloudItem? =
        query("drive_id = ?", arrayOf(driveId)).firstOrNull()

    /** A file we already have in Drive (e.g. restored earlier) — lets us skip a re-upload. */
    fun findSame(relPath: String, name: String, size: Long): CloudItem? =
        query("rel_path = ? AND name = ? AND size = ?", arrayOf(relPath, name, size.toString()))
            .firstOrNull()

    fun insert(item: CloudItem): Long {
        val v = ContentValues().apply {
            put("drive_id", item.driveId)
            put("name", item.name)
            put("rel_path", item.relativePath)
            put("mime", item.mime)
            put("size", item.size)
            put("md5", item.md5)
            put("date_ms", item.dateMs)
            put("type", item.type.name)
            put("status", item.status)
            put("local_uri", item.localUri)
            put("local_path", item.localPath)
            put("offloaded_at", item.offloadedAt)
            put("placeholder", item.placeholder)
        }
        return writableDatabase.insertWithOnConflict("items", null, v, SQLiteDatabase.CONFLICT_IGNORE)
            .also { changed() }
    }

    fun setStatus(id: Long, status: String, localUri: String? = null, localPath: String? = null) {
        val v = ContentValues().apply {
            put("status", status)
            if (localUri != null) put("local_uri", localUri)
            if (localPath != null) put("local_path", localPath)
            if (status == Status.OFFLOADED || status == Status.PENDING_DELETE) {
                put("offloaded_at", System.currentTimeMillis())
            }
        }
        writableDatabase.update("items", v, "id = ?", arrayOf(id.toString()))
        changed()
    }

    /** Refresh the "Cleaner" entry in other apps' file pickers. */
    private fun changed() {
        runCatching { CleanerDocumentsProvider.notifyChanged(appContext) }
    }

    fun setStatusBulk(ids: Collection<Long>, status: String) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            ids.forEach { setStatus(it, status) }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun totalBytes(vararg statuses: String): Long =
        readableDatabase.rawQuery(
            "SELECT COALESCE(SUM(size),0) FROM items WHERE status IN (${statuses.joinToString(",") { "?" }})",
            arrayOf(*statuses),
        ).use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }
}
