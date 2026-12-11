package com.sabet.cleaner.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.work.WorkInfo
import com.sabet.cleaner.data.GB
import com.sabet.cleaner.data.Status
import com.sabet.cleaner.data.formatBytes
import com.sabet.cleaner.work.OffloadWorker

@Composable
fun HomeScreen(
    vm: MainViewModel,
    onSignIn: () -> Unit,
    onConfirmDeletes: () -> Unit,
    onGrantAllFiles: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val storage by vm.storage.collectAsState()
    val plan by vm.plan.collectAsState()
    val planning by vm.planning.collectAsState()
    val signedIn by vm.signedIn.collectAsState()
    val about by vm.about.collectAsState()
    val settings by vm.settings.collectAsState()
    val work by vm.offloadWork.collectAsState()
    val cloud by vm.cloud.collectAsState()
    val allFiles by vm.allFilesAccess.collectAsState()
    val lastResult by vm.lastResult.collectAsState()

    val running = work?.state == WorkInfo.State.RUNNING || work?.state == WorkInfo.State.ENQUEUED
    val pending = cloud.filter { it.status == Status.PENDING_DELETE }
    val offloadedBytes = cloud.filter { it.status == Status.OFFLOADED }.sumOf { it.size }

    Column(
        modifier
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Phone storage
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                Text("Phone storage", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(8.dp))
                val usedFrac = storage.usedBytes.toFloat() / storage.totalBytes.coerceAtLeast(1)
                LinearProgressIndicator(progress = { usedFrac }, modifier = Modifier.fillMaxWidth().height(10.dp))
                Spacer(Modifier.height(8.dp))
                Text("Used ${formatBytes(storage.usedBytes)} of ${formatBytes(storage.totalBytes)}  •  Free ${formatBytes(storage.freeBytes)}")
                Text("Target: keep used space ≤ ${settings.targetUsedGb} GB")
                val over = storage.usedBytes - settings.targetUsedGb.toLong() * GB
                Text(
                    if (over > 0) "Need to free ${formatBytes(over)}" else "You're already under the target 👍",
                    color = if (over > 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                )
                if (offloadedBytes > 0) Text("Already moved to Drive: ${formatBytes(offloadedBytes)}")
            }
        }

        // Google Drive
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                Text("Google Drive", style = MaterialTheme.typography.titleMedium)
                if (signedIn) {
                    Text(about?.email ?: vm.prefs.accountEmail ?: "Signed in")
                    about?.let { a ->
                        val limit = a.limit
                        if (limit != null) {
                            Text("Drive: ${formatBytes(a.usage)} used of ${formatBytes(limit)} (free ${formatBytes(a.free ?: 0)})")
                            if (plan != null && (a.free ?: 0) < plan!!.plannedBytes) {
                                Text(
                                    "Drive doesn't have enough free space for the whole plan. Upgrade Google One or lower the amount.",
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        } else Text("Drive storage: unlimited")
                    }
                } else {
                    Text("Not connected")
                    Spacer(Modifier.height(8.dp))
                    Button(onClick = onSignIn) { Text("Sign in with Google") }
                }
            }
        }

        if (!allFiles) {
            Card(
                Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
            ) {
                Column(Modifier.padding(16.dp)) {
                    Text("Delete automatically", style = MaterialTheme.typography.titleMedium)
                    Text("Allow \"All files access\" so files are deleted right after a verified upload. Without it, you'll confirm deletes in a system popup.")
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(onClick = onGrantAllFiles) { Text("Allow all files access") }
                }
            }
        }

        // Plan + action
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Plan", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    if (planning) CircularProgressIndicator(Modifier.height(20.dp))
                    else OutlinedButton(onClick = { vm.computePlan() }) { Text("Rescan") }
                }
                plan?.let { p ->
                    if (p.neededBytes <= 0) {
                        Text("Nothing needs to move.")
                    } else {
                        val v = p.items.count { it.type.name == "VIDEO" }
                        val i = p.items.count { it.type.name == "IMAGE" }
                        val a = p.items.count { it.type.name == "AUDIO" }
                        Text("Will move ${p.items.size} files (${formatBytes(p.plannedBytes)}): $v videos, $i photos, $a audio")
                        if (p.plannedBytes < p.neededBytes) {
                            Text(
                                "Only ${formatBytes(p.candidatesBytes)} of media is eligible — not enough to reach the target. " +
                                    "Try lowering \"Keep recent days\" or enabling more types.",
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
                if (running) {
                    val p = work?.progress
                    val done = p?.getInt(OffloadWorker.KEY_DONE, 0) ?: 0
                    val total = p?.getInt(OffloadWorker.KEY_TOTAL, 0) ?: 0
                    val cur = p?.getString(OffloadWorker.KEY_CURRENT)
                    val bd = p?.getLong(OffloadWorker.KEY_BYTES_DONE, 0) ?: 0
                    val bt = p?.getLong(OffloadWorker.KEY_BYTES_TOTAL, 0) ?: 0
                    if (work?.state == WorkInfo.State.ENQUEUED) Text("Waiting for network…")
                    else Text("Working: $done/$total  •  ${formatBytes(bd)} / ${formatBytes(bt)}")
                    cur?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                    LinearProgressIndicator(
                        progress = { if (bt > 0) bd.toFloat() / bt else 0f },
                        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                    )
                    OutlinedButton(onClick = { vm.cancelOffload() }) { Text("Stop") }
                } else {
                    Button(
                        onClick = { vm.freeUpNow() },
                        enabled = signedIn && (plan?.items?.isNotEmpty() == true),
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Free up space now") }
                }
            }
        }

        if (pending.isNotEmpty()) {
            Card(
                Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer),
            ) {
                Column(Modifier.padding(16.dp)) {
                    Text("Backed up — waiting for delete", style = MaterialTheme.typography.titleMedium)
                    Text("${pending.size} files (${formatBytes(pending.sumOf { it.size })}) are safely in Drive. Confirm to remove them from the phone.")
                    Spacer(Modifier.height(8.dp))
                    Button(onClick = onConfirmDeletes) { Text("Delete from phone") }
                }
            }
        }

        lastResult?.let {
            Text("Last run: $it", style = MaterialTheme.typography.bodySmall)
        }
    }
}
