package com.sabet.cleaner

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.lifecycleScope
import androidx.work.WorkInfo
import com.sabet.cleaner.drive.DriveAuth
import com.sabet.cleaner.ui.CloudScreen
import com.sabet.cleaner.ui.HomeScreen
import com.sabet.cleaner.ui.MainViewModel
import com.sabet.cleaner.ui.SettingsScreen
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val vm: MainViewModel by viewModels()
    private var pendingDeleteUris: List<Uri> = emptyList()

    private val permissionsLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { vm.refresh() }

    private val authLauncher =
        registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { res ->
            if (res.resultCode == RESULT_OK) {
                runCatching { DriveAuth.resultFromIntent(this, res.data) }
                    .onSuccess { vm.onSignedIn(it.accessToken); vm.toast("Connected to Google Drive") }
                    .onFailure { vm.toast("Sign-in failed: ${it.message}") }
            } else vm.toast("Sign-in cancelled")
        }

    private val deleteLauncher =
        registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { res ->
            vm.onDeleteConfirmed(pendingDeleteUris, res.resultCode == RESULT_OK)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        askPermissions()

        setContent {
            val scheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()
            MaterialTheme(colorScheme = scheme) {
                var tab by rememberSaveable { mutableIntStateOf(0) }
                val snackbar = remember { SnackbarHostState() }
                val message by vm.message.collectAsState()
                val offload by vm.offloadWork.collectAsState()
                val restore by vm.restoreWork.collectAsState()

                LaunchedEffect(message) {
                    message?.let { snackbar.showSnackbar(it); vm.messageShown() }
                }
                // Refresh numbers whenever a job finishes.
                LaunchedEffect(offload?.state, restore?.state) {
                    if (offload?.state == WorkInfo.State.SUCCEEDED || offload?.state == WorkInfo.State.FAILED ||
                        restore?.state == WorkInfo.State.SUCCEEDED || restore?.state == WorkInfo.State.FAILED
                    ) vm.refresh()
                }

                Scaffold(
                    snackbarHost = { SnackbarHost(snackbar) },
                    bottomBar = {
                        NavigationBar {
                            NavigationBarItem(tab == 0, { tab = 0 }, { Icon(Icons.Filled.Home, null) }, label = { Text("Free up") })
                            NavigationBarItem(tab == 1, { tab = 1 }, { Icon(Icons.Filled.List, null) }, label = { Text("In Drive") })
                            NavigationBarItem(tab == 2, { tab = 2 }, { Icon(Icons.Filled.Settings, null) }, label = { Text("Settings") })
                        }
                    },
                ) { padding ->
                    val m = Modifier.padding(padding)
                    when (tab) {
                        0 -> HomeScreen(
                            vm, onSignIn = ::signIn, onConfirmDeletes = ::confirmDeletes,
                            onGrantAllFiles = ::openAllFilesSettings, modifier = m,
                        )
                        1 -> CloudScreen(vm, modifier = m)
                        else -> SettingsScreen(vm, onSignIn = ::signIn, modifier = m)
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        vm.refresh()
    }

    private fun askPermissions() {
        val perms = if (Build.VERSION.SDK_INT >= 33) arrayOf(
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VIDEO,
            Manifest.permission.READ_MEDIA_AUDIO,
            Manifest.permission.POST_NOTIFICATIONS,
        ) else arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        permissionsLauncher.launch(perms)
    }

    private fun signIn() {
        lifecycleScope.launch {
            try {
                val result = DriveAuth.authorize(this@MainActivity)
                val pi = result.pendingIntent
                if (result.hasResolution() && pi != null) {
                    authLauncher.launch(IntentSenderRequest.Builder(pi.intentSender).build())
                } else {
                    vm.onSignedIn(result.accessToken)
                    vm.toast("Connected to Google Drive")
                }
            } catch (e: Exception) {
                vm.toast("Sign-in failed: ${e.message}")
            }
        }
    }

    private fun confirmDeletes() {
        lifecycleScope.launch {
            val uris = vm.pendingDeleteUris()
            if (uris.isEmpty()) { vm.refresh(); return@launch }
            pendingDeleteUris = uris
            val pi = MediaStore.createDeleteRequest(contentResolver, uris)
            deleteLauncher.launch(IntentSenderRequest.Builder(pi.intentSender).build())
        }
    }

    private fun openAllFilesSettings() {
        val intent = Intent(
            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
            Uri.parse("package:$packageName"),
        )
        runCatching { startActivity(intent) }
            .onFailure { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
    }
}
