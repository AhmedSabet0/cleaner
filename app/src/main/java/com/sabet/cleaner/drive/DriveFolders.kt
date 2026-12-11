package com.sabet.cleaner.drive

import android.content.Context
import com.sabet.cleaner.data.MediaType
import com.sabet.cleaner.data.Prefs
import java.util.Collections

/**
 * Drive layout:
 *   Cleaner Backup/<Images|Videos|Audio>/<phone folder>/file
 * e.g. Cleaner Backup/Images/Camera, Cleaner Backup/Images/WhatsApp Images/Sent
 */
object DriveFolders {
    const val ROOT_NAME = "Cleaner Backup"

    /** Folder ids already confirmed to exist in this process (avoids an API call per file). */
    private val verified: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())

    fun client(context: Context): DriveClient {
        val app = context.applicationContext
        return DriveClient { force -> DriveAuth.token(app, force) }
    }

    suspend fun root(drive: DriveClient, prefs: Prefs): String =
        ensure(drive, prefs, "root", ROOT_NAME, null)

    suspend fun forType(drive: DriveClient, prefs: Prefs, type: MediaType): String {
        val root = root(drive, prefs)
        return ensure(drive, prefs, type.name, type.folderName, root)
    }

    /** Folder for a file, mirroring the phone folder it came from. */
    suspend fun forItem(drive: DriveClient, prefs: Prefs, type: MediaType, relativePath: String): String {
        var parent = forType(drive, prefs, type)
        var key = type.name
        for (segment in displaySegments(relativePath)) {
            key += "/$segment"
            parent = ensure(drive, prefs, key, segment, parent)
        }
        return parent
    }

    /**
     * Turns a phone path into a short, readable folder path:
     *   DCIM/Camera/                                   -> Camera
     *   Pictures/Screenshots/                          -> Screenshots
     *   Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Images/Sent/ -> WhatsApp Images/Sent
     *   Recordings/Call/                               -> Recordings/Call
     */
    fun displaySegments(relativePath: String): List<String> {
        var parts = relativePath.split('/').map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.size >= 3 && parts[0] == "Android" && parts[1] == "media") parts = parts.drop(3)
        val mediaIdx = parts.indexOf("Media")
        if (mediaIdx in 0..1 && parts.size > mediaIdx + 1 && parts[0].startsWith("WhatsApp")) {
            parts = parts.drop(mediaIdx + 1)
        }
        if (parts.size >= 2 && parts[0] in setOf("DCIM", "Pictures", "Movies", "Music")) parts = parts.drop(1)
        return parts.ifEmpty { listOf("Other") }
    }

    private suspend fun ensure(
        drive: DriveClient,
        prefs: Prefs,
        key: String,
        name: String,
        parent: String?,
    ): String {
        prefs.cachedFolderId(key)?.let { cached ->
            if (cached in verified) return cached
            if (drive.exists(cached)) {
                verified += cached
                return cached
            }
            prefs.cacheFolderId(key, null)
        }
        val id = drive.findFolder(name, parent) ?: drive.createFolder(name, parent)
        prefs.cacheFolderId(key, id)
        verified += id
        return id
    }

    fun forget() = verified.clear()
}
