package com.sabet.cleaner.ui

import android.app.Application
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.sabet.cleaner.data.CloudItem
import com.sabet.cleaner.data.MediaScanner
import com.sabet.cleaner.data.MediaType
import com.sabet.cleaner.data.OffloadDb
import com.sabet.cleaner.data.Order
import com.sabet.cleaner.data.Placeholder
import com.sabet.cleaner.data.Plan
import com.sabet.cleaner.data.Prefs
import com.sabet.cleaner.data.Status
import com.sabet.cleaner.data.StorageInfo
import com.sabet.cleaner.drive.DriveAbout
import com.sabet.cleaner.drive.DriveAuth
import com.sabet.cleaner.drive.DriveClient
import com.sabet.cleaner.drive.DriveFolders
import com.sabet.cleaner.drive.NeedsSignInException
import com.sabet.cleaner.work.Scheduler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class SettingsState(
    val targetUsedGb: Int,
    val includeImages: Boolean,
    val includeVideos: Boolean,
    val includeAudio: Boolean,
    val keepRecentDays: Int,
    val skipFavorites: Boolean,
    val order: Order,
    val wifiOnly: Boolean,
    val chargingOnly: Boolean,
    val autoDaily: Boolean,
)

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val ctx = app.applicationContext
    val prefs = Prefs(ctx)
    private val db = OffloadDb.get(ctx)
    private val wm = WorkManager.getInstance(ctx)

    private val _storage = MutableStateFlow(MediaScanner.storage())
    val storage: StateFlow<StorageInfo> = _storage.asStateFlow()

    private val _plan = MutableStateFlow<Plan?>(null)
    val plan: StateFlow<Plan?> = _plan.asStateFlow()

    private val _planning = MutableStateFlow(false)
    val planning: StateFlow<Boolean> = _planning.asStateFlow()

    private val _signedIn = MutableStateFlow(false)
    val signedIn: StateFlow<Boolean> = _signedIn.asStateFlow()

    private val _about = MutableStateFlow<DriveAbout?>(null)
    val about: StateFlow<DriveAbout?> = _about.asStateFlow()

    private val _cloud = MutableStateFlow<List<CloudItem>>(emptyList())
    val cloud: StateFlow<List<CloudItem>> = _cloud.asStateFlow()

    private val _allFilesAccess = MutableStateFlow(Environment.isExternalStorageManager())
    val allFilesAccess: StateFlow<Boolean> = _allFilesAccess.asStateFlow()

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    private val _settings = MutableStateFlow(readSettings())
    val settings: StateFlow<SettingsState> = _settings.asStateFlow()

    private val _lastResult = MutableStateFlow(prefs.lastResult)
    val lastResult: StateFlow<String?> = _lastResult.asStateFlow()

    val offloadWork: StateFlow<WorkInfo?> = wm.getWorkInfosForUniqueWorkFlow(Scheduler.OFFLOAD_NOW)
        .map { list -> list.firstOrNull() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val restoreWork: StateFlow<WorkInfo?> = wm.getWorkInfosForUniqueWorkFlow(Scheduler.RESTORE)
        .map { list -> list.lastOrNull { !it.state.isFinished } ?: list.lastOrNull() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private fun readSettings() = SettingsState(
        targetUsedGb = prefs.targetUsedGb,
        includeImages = prefs.includeImages,
        includeVideos = prefs.includeVideos,
        includeAudio = prefs.includeAudio,
        keepRecentDays = prefs.keepRecentDays,
        skipFavorites = prefs.skipFavorites,
        order = prefs.order,
        wifiOnly = prefs.wifiOnly,
        chargingOnly = prefs.chargingOnly,
        autoDaily = prefs.autoDaily,
    )

    fun toast(msg: String?) { _message.value = msg }
    fun messageShown() { _message.value = null }

    /** Called on resume and after work finishes. */
    fun refresh(withPlan: Boolean = true) {
        _storage.value = MediaScanner.storage()
        _allFilesAccess.value = Environment.isExternalStorageManager()
        _lastResult.value = prefs.lastResult
        viewModelScope.launch {
            _cloud.value = withContext(Dispatchers.IO) { db.all() }
            if (withPlan) computePlan()
        }
        refreshDrive()
    }

    fun computePlan() {
        viewModelScope.launch {
            _planning.value = true
            _plan.value = runCatching {
                withContext(Dispatchers.IO) { MediaScanner.buildPlan(ctx, prefs) }
            }.onFailure { toast("Scan failed: ${it.message}") }.getOrNull()
            _planning.value = false
        }
    }

    fun refreshDrive() {
        viewModelScope.launch {
            try {
                _about.value = DriveFolders.client(ctx).about()
                _signedIn.value = true
                _about.value?.email?.let { prefs.accountEmail = it }
            } catch (e: NeedsSignInException) {
                _signedIn.value = false
                _about.value = null
            } catch (e: Exception) {
                // Offline etc. — keep the previous state.
                if (prefs.accountEmail == null) _signedIn.value = false
            }
        }
    }

    fun onSignedIn(token: String?) {
        DriveAuth.remember(token)
        prefs.clearFolderCache()
        DriveFolders.forget()
        refreshDrive()
    }

    // ---------- Actions ----------

    fun freeUpNow() {
        if (!_signedIn.value) { toast("Sign in to Google Drive first"); return }
        Scheduler.offloadNow(ctx)
        toast(if (prefs.wifiOnly) "Started — waits for Wi-Fi if you're on mobile data" else "Started")
    }

    fun cancelOffload() = Scheduler.cancelOffload(ctx)
    fun cancelRestore() = Scheduler.cancelRestore(ctx)

    fun restore(ids: Collection<Long>) {
        if (ids.isEmpty()) return
        viewModelScope.launch {
            withContext(Dispatchers.IO) { db.setStatusBulk(ids, Status.RESTORE_QUEUED) }
            Scheduler.restoreQueued(ctx)
            _cloud.value = withContext(Dispatchers.IO) { db.all() }
            toast("Restoring ${ids.size} file(s)…")
        }
    }

    /** URIs of backed-up files whose local copy still needs a user-confirmed delete. */
    suspend fun pendingDeleteUris(): List<Uri> = withContext(Dispatchers.IO) {
        val pending = db.byStatus(Status.PENDING_DELETE)
        val existing = mutableListOf<Uri>()
        for (item in pending) {
            val uri = item.localUri?.let(Uri::parse)
            val stillThere = uri != null && runCatching {
                ctx.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns._ID), null, null, null)
                    ?.use { it.count > 0 } ?: false
            }.getOrDefault(false)
            if (stillThere) existing += uri!! else db.setStatus(item.id, Status.OFFLOADED)
        }
        existing.take(500)
    }

    fun onDeleteConfirmed(uris: List<Uri>, ok: Boolean) {
        viewModelScope.launch {
            if (ok) withContext(Dispatchers.IO) {
                val set = uris.map { it.toString() }.toSet()
                db.byStatus(Status.PENDING_DELETE).filter { it.localUri in set }.forEach {
                    db.setStatus(it.id, Status.OFFLOADED)
                    db.setPlaceholder(it.id, Placeholder.write(ctx, it))
                }
            }
            toast(if (ok) "Deleted ${uris.size} file(s) from the phone" else "Delete cancelled — files kept")
            refresh()
        }
    }

    /** Rebuilds the local list from Drive (useful after reinstalling the app). */
    fun syncFromDrive() {
        viewModelScope.launch {
            try {
                val drive = DriveFolders.client(ctx)
                var added = 0
                withContext(Dispatchers.IO) {
                    for (type in MediaType.entries) {
                        // Walk the type folder and all its sub-folders.
                        val stack = ArrayDeque(listOf(DriveFolders.forType(drive, prefs, type)))
                        while (stack.isNotEmpty()) {
                            for (f in drive.listChildren(stack.removeLast())) {
                                if (f.mimeType == DriveClient.FOLDER_MIME) { stack.add(f.id); continue }
                                if (db.byDriveId(f.id) != null) continue
                                db.insert(
                                    CloudItem(
                                        id = 0, driveId = f.id, name = f.name,
                                        relativePath = f.appProperties["relPath"] ?: "",
                                        mime = f.mimeType, size = f.size, md5 = f.md5,
                                        dateMs = f.appProperties["dateMs"]?.toLongOrNull() ?: 0L,
                                        type = runCatching { MediaType.valueOf(f.appProperties["type"] ?: "") }
                                            .getOrDefault(type),
                                        status = Status.OFFLOADED, localUri = null, localPath = null,
                                        offloadedAt = System.currentTimeMillis(),
                                    )
                                )
                                added++
                            }
                        }
                    }
                }
                toast("Synced from Drive: $added new item(s)")
                refresh(withPlan = false)
            } catch (e: Exception) {
                toast("Sync failed: ${e.message}")
            }
        }
    }

    // ---------- Settings ----------

    fun updateSettings(block: Prefs.() -> Unit) {
        prefs.block()
        _settings.value = readSettings()
        Scheduler.applyAutoSchedule(ctx)
    }
}
