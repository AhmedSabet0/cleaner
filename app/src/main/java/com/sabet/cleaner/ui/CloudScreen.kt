package com.sabet.cleaner.ui

import android.content.Intent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.runtime.toMutableStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.work.WorkInfo
import com.sabet.cleaner.OpenActivity
import com.sabet.cleaner.data.MediaType
import com.sabet.cleaner.data.Status
import com.sabet.cleaner.data.formatBytes
import com.sabet.cleaner.work.OffloadWorker
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun CloudScreen(vm: MainViewModel, modifier: Modifier = Modifier) {
    val cloud by vm.cloud.collectAsState()
    val restore by vm.restoreWork.collectAsState()
    var filter by remember { mutableStateOf<MediaType?>(null) }
    var query by remember { mutableStateOf("") }
    val selected: SnapshotStateList<Long> = remember { emptyList<Long>().toMutableStateList() }
    val df = remember { SimpleDateFormat("yyyy-MM-dd", Locale.US) }
    val context = LocalContext.current

    val visible = cloud
        .filter { it.status == Status.OFFLOADED || it.status == Status.RESTORE_QUEUED || it.status == Status.RESTORED }
        .filter { filter == null || it.type == filter }
        .filter { query.isBlank() || it.name.contains(query, true) || it.relativePath.contains(query, true) }

    Column(modifier.fillMaxSize().padding(horizontal = 12.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) {
            FilterChip(selected = filter == null, onClick = { filter = null }, label = { Text("All") })
            FilterChip(selected = filter == MediaType.VIDEO, onClick = { filter = MediaType.VIDEO }, label = { Text("Videos") })
            FilterChip(selected = filter == MediaType.IMAGE, onClick = { filter = MediaType.IMAGE }, label = { Text("Photos") })
            FilterChip(selected = filter == MediaType.AUDIO, onClick = { filter = MediaType.AUDIO }, label = { Text("Audio") })
        }
        OutlinedTextField(
            value = query, onValueChange = { query = it },
            label = { Text("Search name or folder") }, singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        val restoring = restore?.state == WorkInfo.State.RUNNING || restore?.state == WorkInfo.State.ENQUEUED
        if (restoring) {
            val p = restore?.progress
            val bd = p?.getLong(OffloadWorker.KEY_BYTES_DONE, 0) ?: 0
            val bt = p?.getLong(OffloadWorker.KEY_BYTES_TOTAL, 0) ?: 0
            Text("Restoring… ${p?.getString(OffloadWorker.KEY_CURRENT) ?: ""}", modifier = Modifier.padding(top = 8.dp))
            LinearProgressIndicator(
                progress = { if (bt > 0) bd.toFloat() / bt else 0f },
                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
            )
            TextButton(onClick = { vm.cancelRestore() }) { Text("Stop restore") }
        }

        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 8.dp)) {
            val restorable = visible.filter { it.status == Status.OFFLOADED }
            Text(
                "${visible.size} items • ${formatBytes(visible.sumOf { it.size })}",
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodySmall,
            )
            if (selected.isEmpty()) {
                OutlinedButton(onClick = { selected.addAll(restorable.map { it.id }) }, enabled = restorable.isNotEmpty()) {
                    Text("Select all")
                }
            } else {
                TextButton(onClick = { selected.clear() }) { Text("Clear") }
                Button(onClick = { vm.restore(selected.toList()); selected.clear() }) {
                    Text("Restore ${selected.size}")
                }
            }
        }

        if (visible.isEmpty()) {
            Text(
                "Nothing here yet. Files you move to Drive show up here, and you can bring them back any time.\n\n" +
                    "Reinstalled the app? Use \"Sync list from Drive\" in Settings.",
                modifier = Modifier.padding(16.dp),
            )
        }

        LazyColumn(Modifier.fillMaxSize()) {
            items(visible, key = { it.id }) { item ->
                val canRestore = item.status == Status.OFFLOADED
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = canRestore) {
                            if (item.id in selected) selected.remove(item.id) else selected.add(item.id)
                        }
                        .padding(vertical = 6.dp),
                ) {
                    Checkbox(
                        checked = item.id in selected,
                        enabled = canRestore,
                        onCheckedChange = { c -> if (c) selected.add(item.id) else selected.remove(item.id) },
                    )
                    Column(Modifier.weight(1f)) {
                        Text(item.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            "${formatBytes(item.size)} • ${df.format(Date(item.dateMs))} • ${item.relativePath}",
                            style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (item.status == Status.RESTORE_QUEUED) {
                        Text("Queued", style = MaterialTheme.typography.labelSmall)
                    } else {
                        // Downloads (if needed) and opens the file.
                        TextButton(onClick = {
                            context.startActivity(
                                Intent(context, OpenActivity::class.java)
                                    .putExtra(OpenActivity.EXTRA_ITEM_ID, item.id)
                            )
                        }) { Text("Open") }
                        TextButton(onClick = {
                            context.startActivity(
                                Intent(context, OpenActivity::class.java)
                                    .putExtra(OpenActivity.EXTRA_ITEM_ID, item.id)
                                    .putExtra(OpenActivity.EXTRA_SHARE, true)
                            )
                        }) { Text("Share") }
                        if (item.status == Status.OFFLOADED) {
                            TextButton(onClick = { vm.restore(listOf(item.id)) }) { Text("Restore") }
                        } else {
                            Text("On phone", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
                HorizontalDivider()
            }
        }
    }
}
