package com.sabet.cleaner.drive

import android.content.Context
import com.sabet.cleaner.data.MediaType
import com.sabet.cleaner.data.Prefs

/** Finds or creates "Cleaner Backup/{Images,Videos,Audio}" in the user's Drive. */
object DriveFolders {
    const val ROOT_NAME = "Cleaner Backup"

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

    private suspend fun ensure(
        drive: DriveClient,
        prefs: Prefs,
        key: String,
        name: String,
        parent: String?,
    ): String {
        prefs.cachedFolderId(key)?.let { cached ->
            if (drive.exists(cached)) return cached
            prefs.cacheFolderId(key, null)
        }
        val id = drive.findFolder(name, parent) ?: drive.createFolder(name, parent)
        prefs.cacheFolderId(key, id)
        return id
    }
}
