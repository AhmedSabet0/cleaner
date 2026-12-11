package com.sabet.cleaner.docs

import android.content.Context
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Point
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import com.sabet.cleaner.R
import com.sabet.cleaner.data.CloudItem
import com.sabet.cleaner.data.MediaType
import com.sabet.cleaner.data.OffloadDb
import com.sabet.cleaner.data.Status
import com.sabet.cleaner.data.formatBytes
import kotlinx.coroutines.runBlocking
import java.io.FileNotFoundException

/**
 * Shows everything Cleaner moved to Google Drive inside the Android file picker
 * ("Cleaner" in the side menu). Any app that uses the system picker — WhatsApp
 * "Document", Gmail, Telegram, browsers… — can pick a file; it is downloaded
 * from Drive on demand and handed over.
 */
class CleanerDocumentsProvider : DocumentsProvider() {

    companion object {
        const val AUTHORITY = "com.sabet.cleaner.documents"
        private const val ROOT_ID = "cleaner"
        private const val ROOT_DOC = "root"
        private const val TYPE_PREFIX = "type:"
        private const val ITEM_PREFIX = "item:"

        private val ROOT_COLUMNS = arrayOf(
            Root.COLUMN_ROOT_ID, Root.COLUMN_FLAGS, Root.COLUMN_ICON, Root.COLUMN_TITLE,
            Root.COLUMN_SUMMARY, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_MIME_TYPES,
        )
        private val DOC_COLUMNS = arrayOf(
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_MIME_TYPE, Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS, Document.COLUMN_SIZE,
            Document.COLUMN_SUMMARY,
        )

        fun documentUri(item: CloudItem): Uri =
            DocumentsContract.buildDocumentUri(AUTHORITY, ITEM_PREFIX + item.id)

        /** Tell open pickers that the list changed. */
        fun notifyChanged(context: Context) {
            context.contentResolver.notifyChange(DocumentsContract.buildRootsUri(AUTHORITY), null)
            context.contentResolver.notifyChange(
                DocumentsContract.buildChildDocumentsUri(AUTHORITY, ROOT_DOC), null,
            )
        }
    }

    private val ctx: Context get() = context!!
    private val db: OffloadDb get() = OffloadDb.get(ctx)

    override fun onCreate(): Boolean = true

    /** Items that live in Drive (restored ones are still listed; they open from the phone). */
    private fun items(): List<CloudItem> =
        db.byStatus(Status.OFFLOADED, Status.RESTORED, Status.RESTORE_QUEUED)

    override fun queryRoots(projection: Array<out String>?): Cursor {
        val c = MatrixCursor(projection ?: ROOT_COLUMNS)
        val all = items()
        c.newRow().apply {
            add(Root.COLUMN_ROOT_ID, ROOT_ID)
            add(Root.COLUMN_FLAGS, Root.FLAG_SUPPORTS_RECENTS or Root.FLAG_SUPPORTS_SEARCH)
            add(Root.COLUMN_ICON, R.drawable.ic_launcher)
            add(Root.COLUMN_TITLE, "Cleaner (Google Drive)")
            add(Root.COLUMN_SUMMARY, "${all.size} files • ${formatBytes(all.sumOf { it.size })}")
            add(Root.COLUMN_DOCUMENT_ID, ROOT_DOC)
            add(Root.COLUMN_MIME_TYPES, "image/*\nvideo/*\naudio/*")
        }
        c.setNotificationUri(ctx.contentResolver, DocumentsContract.buildRootsUri(AUTHORITY))
        return c
    }

    private fun MatrixCursor.addFolder(id: String, name: String) = newRow().apply {
        add(Document.COLUMN_DOCUMENT_ID, id)
        add(Document.COLUMN_MIME_TYPE, Document.MIME_TYPE_DIR)
        add(Document.COLUMN_DISPLAY_NAME, name)
        add(Document.COLUMN_FLAGS, Document.FLAG_DIR_PREFERS_GRID)
        add(Document.COLUMN_SIZE, null)
        add(Document.COLUMN_LAST_MODIFIED, null)
    }

    private fun MatrixCursor.addItem(item: CloudItem) = newRow().apply {
        add(Document.COLUMN_DOCUMENT_ID, ITEM_PREFIX + item.id)
        add(Document.COLUMN_MIME_TYPE, item.mime)
        add(Document.COLUMN_DISPLAY_NAME, item.name)
        add(Document.COLUMN_LAST_MODIFIED, item.dateMs)
        add(Document.COLUMN_SIZE, item.size)
        add(
            Document.COLUMN_FLAGS,
            if (item.type != MediaType.AUDIO) Document.FLAG_SUPPORTS_THUMBNAIL else 0,
        )
        add(
            Document.COLUMN_SUMMARY,
            if (item.status == Status.RESTORED) "On phone" else "In Drive • ${formatBytes(item.size)}",
        )
    }

    private fun folderName(t: MediaType) = when (t) {
        MediaType.IMAGE -> "Photos"
        MediaType.VIDEO -> "Videos"
        MediaType.AUDIO -> "Audio"
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
        val c = MatrixCursor(projection ?: DOC_COLUMNS)
        when {
            documentId == ROOT_DOC -> c.addFolder(ROOT_DOC, "Cleaner")
            documentId.startsWith(TYPE_PREFIX) -> {
                val t = MediaType.valueOf(documentId.removePrefix(TYPE_PREFIX))
                c.addFolder(documentId, folderName(t))
            }
            else -> c.addItem(item(documentId))
        }
        return c
    }

    override fun queryChildDocuments(
        parentDocumentId: String,
        projection: Array<out String>?,
        sortOrder: String?,
    ): Cursor {
        val c = MatrixCursor(projection ?: DOC_COLUMNS)
        if (parentDocumentId == ROOT_DOC) {
            MediaType.entries.forEach { c.addFolder(TYPE_PREFIX + it.name, folderName(it)) }
        } else if (parentDocumentId.startsWith(TYPE_PREFIX)) {
            val t = MediaType.valueOf(parentDocumentId.removePrefix(TYPE_PREFIX))
            items().filter { it.type == t }.sortedByDescending { it.dateMs }.forEach { c.addItem(it) }
        }
        c.setNotificationUri(
            ctx.contentResolver,
            DocumentsContract.buildChildDocumentsUri(AUTHORITY, parentDocumentId),
        )
        return c
    }

    override fun queryRecentDocuments(rootId: String, projection: Array<out String>?): Cursor {
        val c = MatrixCursor(projection ?: DOC_COLUMNS)
        items().sortedByDescending { it.dateMs }.take(64).forEach { c.addItem(it) }
        return c
    }

    override fun querySearchDocuments(rootId: String, query: String, projection: Array<out String>?): Cursor {
        val c = MatrixCursor(projection ?: DOC_COLUMNS)
        items().filter { it.name.contains(query, true) || it.relativePath.contains(query, true) }
            .take(200).forEach { c.addItem(it) }
        return c
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean = when {
        parentDocumentId == ROOT_DOC -> true
        parentDocumentId.startsWith(TYPE_PREFIX) && documentId.startsWith(ITEM_PREFIX) ->
            runCatching { item(documentId).type.name == parentDocumentId.removePrefix(TYPE_PREFIX) }
                .getOrDefault(false)
        else -> false
    }

    private fun item(documentId: String): CloudItem {
        val id = documentId.removePrefix(ITEM_PREFIX).toLongOrNull()
            ?: throw FileNotFoundException(documentId)
        return db.byId(id) ?: throw FileNotFoundException(documentId)
    }

    override fun openDocument(
        documentId: String,
        mode: String,
        signal: CancellationSignal?,
    ): ParcelFileDescriptor {
        if (mode.contains('w')) throw UnsupportedOperationException("Read only")
        val item = item(documentId)

        // Already back on the phone? Hand over the local file.
        if (item.status == Status.RESTORED && item.localUri != null) {
            runCatching {
                ctx.contentResolver.openFileDescriptor(Uri.parse(item.localUri), "r")
            }.getOrNull()?.let { return it }
        }

        // Otherwise download from Drive (the calling app shows its own spinner meanwhile).
        val file = try {
            runBlocking { DocCache.fetch(ctx, item) }
        } catch (e: Exception) {
            throw FileNotFoundException("Could not download ${item.name} from Google Drive: ${e.message}")
        }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun openDocumentThumbnail(
        documentId: String,
        sizeHint: Point?,
        signal: CancellationSignal?,
    ): AssetFileDescriptor {
        val item = item(documentId)
        val px = (sizeHint?.let { maxOf(it.x, it.y) } ?: 256).coerceIn(96, 512)
        val thumb = runBlocking { DocCache.thumbnail(ctx, item, px) }
            ?: throw FileNotFoundException("No thumbnail")
        val pfd = ParcelFileDescriptor.open(thumb, ParcelFileDescriptor.MODE_READ_ONLY)
        return AssetFileDescriptor(pfd, 0, AssetFileDescriptor.UNKNOWN_LENGTH)
    }
}
