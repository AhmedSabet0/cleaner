package com.sabet.cleaner.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.sabet.cleaner.data.GB
import com.sabet.cleaner.data.Order

@Composable
fun SettingsScreen(vm: MainViewModel, onSignIn: () -> Unit, modifier: Modifier = Modifier) {
    val s by vm.settings.collectAsState()
    val storage by vm.storage.collectAsState()
    val maxGb = (storage.totalBytes / GB).toInt().coerceAtLeast(16)

    var target by remember(s.targetUsedGb) { mutableFloatStateOf(s.targetUsedGb.toFloat()) }
    var keepDays by remember(s.keepRecentDays) { mutableFloatStateOf(s.keepRecentDays.toFloat()) }

    Column(
        modifier.verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("Target used space: ${target.toInt()} GB of $maxGb GB", style = MaterialTheme.typography.titleMedium)
        Slider(
            value = target,
            onValueChange = { target = it },
            onValueChangeFinished = { vm.updateSettings { targetUsedGb = target.toInt() }; vm.computePlan() },
            valueRange = 8f..maxGb.toFloat(),
        )

        Text("Keep files from the last ${keepDays.toInt()} days on the phone", style = MaterialTheme.typography.titleMedium)
        Slider(
            value = keepDays,
            onValueChange = { keepDays = it },
            onValueChangeFinished = { vm.updateSettings { keepRecentDays = keepDays.toInt() }; vm.computePlan() },
            valueRange = 0f..365f,
        )

        HorizontalDivider()
        Text("What to move", style = MaterialTheme.typography.titleMedium)
        SwitchRow("Videos", s.includeVideos) { v -> vm.updateSettings { includeVideos = v }; vm.computePlan() }
        SwitchRow("Photos", s.includeImages) { v -> vm.updateSettings { includeImages = v }; vm.computePlan() }
        SwitchRow("Audio (voice notes, music, recordings)", s.includeAudio) { v -> vm.updateSettings { includeAudio = v }; vm.computePlan() }
        SwitchRow("Keep favorites on the phone", s.skipFavorites) { v -> vm.updateSettings { skipFavorites = v }; vm.computePlan() }

        Text("Move first", style = MaterialTheme.typography.titleMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = s.order == Order.OLDEST_FIRST,
                onClick = { vm.updateSettings { order = Order.OLDEST_FIRST }; vm.computePlan() },
                label = { Text("Oldest files") },
            )
            FilterChip(
                selected = s.order == Order.LARGEST_FIRST,
                onClick = { vm.updateSettings { order = Order.LARGEST_FIRST }; vm.computePlan() },
                label = { Text("Largest files") },
            )
        }

        HorizontalDivider()
        Text("When to run", style = MaterialTheme.typography.titleMedium)
        SwitchRow("Wi-Fi only", s.wifiOnly) { v -> vm.updateSettings { wifiOnly = v } }
        SwitchRow("Run automatically every day", s.autoDaily) { v -> vm.updateSettings { autoDaily = v } }
        SwitchRow("Automatic run only while charging", s.chargingOnly) { v -> vm.updateSettings { chargingOnly = v } }

        HorizontalDivider()
        Text("Google Drive", style = MaterialTheme.typography.titleMedium)
        Text("Files go to \"Cleaner Backup/Videos|Images|Audio\" in your Drive.", style = MaterialTheme.typography.bodySmall)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onSignIn) { Text("Sign in / switch") }
            OutlinedButton(onClick = { vm.syncFromDrive() }) { Text("Sync list from Drive") }
        }
    }
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Text(label, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}
