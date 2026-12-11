package com.sabet.cleaner

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.sabet.cleaner.data.CloudItem
import com.sabet.cleaner.data.MediaScanner
import com.sabet.cleaner.data.OffloadDb
import com.sabet.cleaner.data.Placeholder
import com.sabet.cleaner.data.Restorer
import com.sabet.cleaner.data.Status
import com.sabet.cleaner.data.formatBytes
import com.sabet.cleaner.docs.CleanerDocumentsProvider
import com.sabet.cleaner.docs.DocCache
import com.sabet.cleaner.drive.NeedsSignInException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

data class OpenState(
    val title: String = "Preparing…",
    val detail: String = "",
    val progress: Float? = null,
    val error: Boolean = false,
    val needsSignIn: Boolean = false,
    val openUri: Uri? = null,
    val openMime: String? = null,
    val share: Boolean = false,
)

class OpenViewModel(app: Application) : AndroidViewModel(app) {
    private val ctx = app.applicationContext
    private val db = OffloadDb.get(ctx)
    private val _state = MutableStateFlow(OpenState())
    val state: StateFlow<OpenState> = _state.asStateFlow()
    private var job: Job? = null

    fun start(intent: Intent) {
        if (job != null) return
        job = viewModelScope.launch {
            try {
                val item = withContext(Dispatchers.IO) { resolveItem(intent) }
                    ?: return@launch fail("This is not a Cleaner placeholder file.")

                if (intent.getBooleanExtra(OpenActivity.EXTRA_SHARE, false)) {
                    share(item)
                    return@launch
                }

                // Already on the phone? Just open it.
                if (item.status == Status.RESTORED && item.localUri != null && exists(Uri.parse(item.localUri))) {
                    _state.value = OpenState(title = item.name, openUri = Uri.parse(item.localUri), openMime = item.mime)
                    return@launch
                }

                val free = MediaScanner.storage().freeBytes
                if (item.size > free) {
                    return@launch fail("Not enough space: needs ${formatBytes(item.size)}, only ${formatBytes(free)} free.")
                }

                _state.value = OpenState(title = "Downloading ${item.name}", detail = "0 / ${formatBytes(item.size)}", progress = 0f)
                val uri = Restorer.restore(ctx, item) { got ->
                    _state.value = _state.value.copy(
                        detail = "${formatBytes(got)} / ${formatBytes(item.size)}",
                        progress = if (item.size > 0) got.toFloat() / item.size else null,
                    )
                }
                _state.value = OpenState(title = item.name, detail = "Downloaded", progress = 1f, openUri = uri, openMime = item.mime)
            } catch (e: NeedsSignInException) {
                _state.value = OpenState(
                    title = "Sign in needed",
                    detail = "Open Cleaner and sign in to Google Drive, then try again.",
                    error = true, needsSignIn = true,
                )
            } catch (e: Exception) {
                fail("Download failed: ${e.message}")
            }
        }
    }

    /** Downloads to the temporary cache (not the gallery) and hands it to the share sheet. */
    private suspend fun share(item: CloudItem) {
        if (item.status == Status.RESTORED && item.localUri != null && exists(Uri.parse(item.localUri))) {
            _state.value = OpenState(title = item.name, openUri = Uri.parse(item.localUri), openMime = item.mime, share = true)
            return
        }
        _state.value = OpenState(title = "Downloading ${item.name}", detail = "0 / ${formatBytes(item.size)}", progress = 0f)
        DocCache.fetch(ctx, item) { got ->
            _state.value = _state.value.copy(
                detail = "${formatBytes(got)} / ${formatBytes(item.size)}",
                progress = if (item.size > 0) got.toFloat() / item.size else null,
            )
        }
        _state.value = OpenState(
            title = item.name, progress = 1f,
            openUri = CleanerDocumentsProvider.documentUri(item), openMime = item.mime, share = true,
        )
    }

    private fun fail(msg: String) {
        _state.value = OpenState(title = "Can't open file", detail = msg, error = true)
    }

    private fun exists(uri: Uri): Boolean = runCatching {
        ctx.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns._ID), null, null, null)
            ?.use { it.count > 0 } ?: false
    }.getOrDefault(false)

    /** Finds the DB row for an in-app open request or a placeholder handed over by a file manager. */
    private fun resolveItem(intent: Intent): CloudItem? {
        val id = intent.getLongExtra(OpenActivity.EXTRA_ITEM_ID, -1)
        if (id > 0) return db.byId(id)

        val uri = intent.data ?: return null
        val info = Placeholder.read(ctx, uri) ?: return null
        db.byDriveId(info.driveId)?.let { return it }

        // Unknown to this install (e.g. app was reinstalled): rebuild the row from the placeholder.
        val ref = when {
            uri.scheme == "file" -> "file:" + uri.path
            Environment.isExternalStorageManager() -> {
                val f = File(File(Environment.getExternalStorageDirectory(), info.relativePath), info.name + Placeholder.EXT)
                if (f.exists()) "file:" + f.absolutePath else null
            }
            else -> null
        }
        db.insert(
            CloudItem(
                id = 0, driveId = info.driveId, name = info.name, relativePath = info.relativePath,
                mime = info.mime, size = info.size, md5 = info.md5, dateMs = info.dateMs, type = info.type,
                status = Status.OFFLOADED, localUri = null, localPath = null,
                offloadedAt = System.currentTimeMillis(), placeholder = ref,
            )
        )
        return db.byDriveId(info.driveId)
    }
}

/** Opens a ".cloud" placeholder: downloads the original from Drive, then opens it. */
class OpenActivity : ComponentActivity() {
    companion object {
        const val EXTRA_ITEM_ID = "item_id"
        const val EXTRA_SHARE = "share"
    }

    private val vm: OpenViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        vm.start(intent)

        setContent {
            val scheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()
            MaterialTheme(colorScheme = scheme) {
                val s by vm.state.collectAsState()

                LaunchedEffect(s.openUri) {
                    val uri = s.openUri ?: return@LaunchedEffect
                    val next = if (s.share) {
                        val send = Intent(Intent.ACTION_SEND)
                            .setType(s.openMime ?: "*/*")
                            .putExtra(Intent.EXTRA_STREAM, uri)
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        send.clipData = android.content.ClipData.newRawUri(null, uri)
                        Intent.createChooser(send, null)
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                    } else {
                        Intent(Intent.ACTION_VIEW)
                            .setDataAndType(uri, s.openMime ?: "*/*")
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    runCatching { startActivity(next) }
                    finish()
                }

                Surface {
                    Column(
                        Modifier.padding(24.dp).fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(s.title, style = MaterialTheme.typography.titleMedium)
                        if (s.detail.isNotEmpty()) Text(s.detail)
                        if (!s.error) {
                            val p = s.progress
                            if (p != null) LinearProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth())
                            else LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (s.needsSignIn) {
                                Button(onClick = {
                                    startActivity(Intent(this@OpenActivity, MainActivity::class.java))
                                    finish()
                                }) { Text("Open Cleaner") }
                            }
                            TextButton(onClick = { finish() }) { Text(if (s.error) "Close" else "Hide") }
                        }
                    }
                }
            }
        }
    }
}
