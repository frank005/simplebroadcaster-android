package io.agora.examples.simplebroadcaster

import android.Manifest
import android.os.Bundle
import android.view.SurfaceView
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.math.abs

/** Shows whole seconds without a trailing .0 (e.g. 1.0 → "1"); keeps decimals like 1.5. */
private fun formatDoubleField(d: Double, emptyWhenZero: Boolean = false): String {
    if (emptyWhenZero && d == 0.0) return ""
    if (abs(d - d.toLong().toDouble()) < 1e-9) return d.toLong().toString()
    return d.toString()
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            SimpleBroadcasterTheme {
                BroadcasterApp()
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BroadcasterApp() {
    val context = LocalContext.current
    val broadcaster = remember { AgoraBroadcaster(context.applicationContext) }
    val uiState by broadcaster.uiState.collectAsStateWithLifecycle()
    var config by remember { mutableStateOf(TestConfiguration()) }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        if (grants.values.all { it }) {
            broadcaster.startTest(config)
        }
    }

    fun requestPermissionsAndStart() {
        val needed = requiredPermissions(config).filter { perm ->
            ContextCompat.checkSelfPermission(context, perm) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED
        }
        if (needed.isEmpty()) {
            broadcaster.startTest(config)
        } else {
            permissionLauncher.launch(needed.toTypedArray())
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(title = { Text("Simple Broadcaster") })
        }
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            SectionTitle("Connection")
            OutlinedTextField(
                value = config.appId,
                onValueChange = { config = config.copy(appId = it) },
                label = { Text("App ID") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )
            OutlinedTextField(
                value = config.token,
                onValueChange = { config = config.copy(token = it) },
                label = { Text("Token (optional)") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )
            OutlinedTextField(
                value = config.channelName,
                onValueChange = { config = config.copy(channelName = it) },
                label = { Text("Channel name") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("String user account (web-style)")
                Switch(
                    checked = config.useStringUid,
                    onCheckedChange = { config = config.copy(useStringUid = it) }
                )
            }
            if (config.useStringUid) {
                OutlinedTextField(
                    value = config.stringUidPrefix,
                    onValueChange = { config = config.copy(stringUidPrefix = it) },
                    label = { Text("Account prefix") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true
                )
                Text(
                    "Hosts: ${config.sanitizedStringUidPrefix()}-0 …; audiences: ${config.sanitizedStringUidPrefix()}-${config.hostsCount}+",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                OutlinedTextField(
                    value = config.uidStart.toString(),
                    onValueChange = { v ->
                        config = config.copy(uidStart = v.toIntOrNull() ?: 0)
                    },
                    label = { Text("UID start (0 = auto from 100000)") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true
                )
            }

            SectionTitle("Clients (same channel)")
            StepperRow(
                label = "Hosts",
                value = config.hostsCount,
                range = 0..32,
                onChange = { config = config.copy(hostsCount = it) }
            )
            StepperRow(
                label = "Audiences",
                value = config.audiencesCount,
                range = 0..32,
                onChange = { config = config.copy(audiencesCount = it) }
            )

            SectionTitle("Audience streaming")
            EnumDropdown(
                label = "Audience type",
                value = config.audienceType,
                options = AudienceType.entries,
                labelOf = { it.displayName },
                onSelect = { config = config.copy(audienceType = it) }
            )

            SectionTitle("Publish (hosts)")
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Publish audio")
                Switch(
                    checked = config.publishAudio,
                    onCheckedChange = { config = config.copy(publishAudio = it) }
                )
            }
            if (config.publishAudio && config.hostsCount > 0) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Synthetic tone (no mic)")
                    Switch(
                        checked = config.useSyntheticAudio,
                        onCheckedChange = { config = config.copy(useSyntheticAudio = it) }
                    )
                }
            }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Publish camera")
                Switch(
                    checked = config.publishCamera,
                    onCheckedChange = { config = config.copy(publishCamera = it) }
                )
            }
            if (config.hostsCount >= 1 && config.publishCamera) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("One camera for every host")
                    Switch(
                        checked = config.replicateCameraToAllHostsViaCustomVideo,
                        onCheckedChange = {
                            config = config.copy(replicateCameraToAllHostsViaCustomVideo = it)
                        }
                    )
                }
                Text(
                    "Default: on. Resolution and frame rate below apply to the encoder and shared capture.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (config.hostsCount > 0 && config.publishCamera) {
                EnumDropdown(
                    label = "Resolution",
                    value = config.videoResolution,
                    options = VideoResolutionPreset.entries,
                    labelOf = { it.displayName },
                    onSelect = { config = config.copy(videoResolution = it) }
                )
                EnumDropdown(
                    label = "Frame rate",
                    value = config.videoFrameRate,
                    options = VideoFrameRateOption.entries,
                    labelOf = { it.displayName },
                    onSelect = { config = config.copy(videoFrameRate = it) }
                )
            }

            SectionTitle("Host cycling")
            Text(
                "Empty publish duration = no cycling. Works with numeric UID or string user accounts.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            OutlinedTextField(
                value = formatDoubleField(config.hostPublishDurationSec, emptyWhenZero = true),
                onValueChange = { v ->
                    config = config.copy(
                        hostPublishDurationSec = v.toDoubleOrNull() ?: 0.0
                    )
                },
                label = { Text("Publish duration before leave (s), empty = off") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )
            OutlinedTextField(
                value = formatDoubleField(config.hostRejoinIntervalSec),
                onValueChange = { v ->
                    config = config.copy(hostRejoinIntervalSec = v.toDoubleOrNull() ?: 0.0)
                },
                label = { Text("Rejoin gap after leave (s)") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )
            OutlinedTextField(
                value = formatDoubleField(config.hostStaggerOffsetSec),
                onValueChange = { v ->
                    config = config.copy(hostStaggerOffsetSec = v.toDoubleOrNull() ?: 0.0)
                },
                label = { Text("Stagger offset (host N waits N × s)") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Randomize timing (min/max)")
                Switch(
                    checked = config.hostRandomTiming,
                    onCheckedChange = { config = config.copy(hostRandomTiming = it) }
                )
            }
            if (config.hostRandomTiming) {
                OutlinedTextField(
                    value = formatDoubleField(config.hostPublishMaxSec, emptyWhenZero = true),
                    onValueChange = { v ->
                        config = config.copy(hostPublishMaxSec = v.toDoubleOrNull() ?: 0.0)
                    },
                    label = { Text("Publish duration max (s)") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true
                )
                OutlinedTextField(
                    value = formatDoubleField(config.hostRejoinMaxSec, emptyWhenZero = true),
                    onValueChange = { v ->
                        config = config.copy(hostRejoinMaxSec = v.toDoubleOrNull() ?: 0.0)
                    },
                    label = { Text("Rejoin gap max (s)") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true
                )
            }

            SectionTitle("Audience join interval")
            OutlinedTextField(
                value = formatDoubleField(config.audienceJoinIntervalSec, emptyWhenZero = true),
                onValueChange = { v ->
                    config = config.copy(audienceJoinIntervalSec = v.toDoubleOrNull() ?: 0.0)
                },
                label = { Text("Seconds between audience joins (0 = all at once)") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )
            Text(
                "Ignored for string user accounts (all join at once).",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            SectionTitle("Geofence (engine union)")
            OutlinedTextField(
                value = config.geoRegionsCsv,
                onValueChange = { config = config.copy(geoRegionsCsv = it) },
                label = { Text("Regions (comma-separated)") },
                placeholder = { Text("e.g. GLOBAL,NORTH_AMERICA or US,EUROPE") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )
            Text(
                "Same keys as the web app. Native applies a bitmask at engine init (not per-audience round robin).",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            SectionTitle("Audio options")
            EnumDropdown(
                label = "Audio profile",
                value = config.audioProfile,
                options = AudioProfileOption.entries,
                labelOf = { it.displayName },
                onSelect = { config = config.copy(audioProfile = it) }
            )
            EnumDropdown(
                label = "Audio scenario",
                value = config.audioScenario,
                options = AudioScenarioOption.entries,
                labelOf = { it.displayName },
                onSelect = { config = config.copy(audioScenario = it) }
            )

            SectionTitle("Test duration")
            OutlinedTextField(
                value = config.testDurationSeconds.toString(),
                onValueChange = { v ->
                    config = config.copy(testDurationSeconds = v.toIntOrNull() ?: 60)
                },
                label = { Text("Duration (seconds)") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )

            SectionTitle("Controls")
            Button(
                onClick = { requestPermissionsAndStart() },
                enabled = !uiState.isRunning && !uiState.isStarting,
                modifier = Modifier.fillMaxWidth()
            ) {
                if (uiState.isStarting) {
                    CircularProgressIndicator(
                        Modifier
                            .height(20.dp)
                            .padding(end = 8.dp),
                        strokeWidth = 2.dp
                    )
                    Text("Starting…")
                } else {
                    Text("Start test")
                }
            }
            Button(
                onClick = { broadcaster.stopTest() },
                enabled = uiState.isRunning && !uiState.isStarting,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Stop test")
            }

            SectionTitle("Status")
            Text("State: ${uiState.statusText}")
            Text("Time remaining: ${uiState.timeRemaining}s")

            SectionTitle("Logs")
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    if (uiState.logs.isEmpty()) {
                        Text(
                            "No logs yet",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        uiState.logs.forEach { line ->
                            Text(
                                line,
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier.padding(vertical = 2.dp)
                            )
                        }
                    }
                }
            }

            if (uiState.isRunning) {
                SectionTitle("Remote video")
                Text(
                    "Incoming video from publishers in the channel.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (uiState.remoteVideoUids.isEmpty()) {
                    Text(
                        "Waiting for remote video…",
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                uiState.remoteVideoUids.forEach { uid ->
                    key(uid, uiState.videoBindingEpoch) {
                        Text(
                            "Remote uid $uid",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        RemoteVideoTile(
                            uid = uid,
                            broadcaster = broadcaster
                        )
                        Spacer(Modifier.height(8.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleMedium,
        modifier = Modifier.padding(top = 8.dp)
    )
}

@Composable
private fun StepperRow(
    label: String,
    value: Int,
    range: IntRange,
    onChange: (Int) -> Unit
) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label)
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(
                onClick = { onChange((value - 1).coerceIn(range)) },
                enabled = value > range.first
            ) {
                Icon(Icons.Default.Remove, contentDescription = "Decrease")
            }
            Text("$value")
            IconButton(
                onClick = { onChange((value + 1).coerceIn(range)) },
                enabled = value < range.last
            ) {
                Icon(Icons.Default.Add, contentDescription = "Increase")
            }
        }
    }
}

@Composable
private fun <T> EnumDropdown(
    label: String,
    value: T,
    options: List<T>,
    labelOf: (T) -> String,
    onSelect: (T) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth()) {
        Text(label, style = MaterialTheme.typography.labelMedium)
        Box {
            OutlinedButton(
                onClick = { expanded = true },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(labelOf(value), modifier = Modifier.weight(1f))
            }
            DropdownMenu(
                expanded = expanded,
                onDismissRequest = { expanded = false }
            ) {
                options.forEach { option ->
                    DropdownMenuItem(
                        text = { Text(labelOf(option)) },
                        onClick = {
                            onSelect(option)
                            expanded = false
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun RemoteVideoTile(uid: Int, broadcaster: AgoraBroadcaster) {
    AndroidView(
        factory = { ctx ->
            SurfaceView(ctx).also { broadcaster.setupRemoteVideo(uid, it) }
        },
        update = { view -> broadcaster.setupRemoteVideo(uid, view) },
        modifier = Modifier
            .fillMaxWidth()
            .height(200.dp),
        onRelease = { view -> broadcaster.removeRemoteVideo(uid, view) }
    )
}

private fun requiredPermissions(config: TestConfiguration): List<String> {
    val out = ArrayList<String>()
    if (config.publishCamera) {
        out.add(Manifest.permission.CAMERA)
    }
    if (config.publishAudio && !config.useSyntheticAudio) {
        out.add(Manifest.permission.RECORD_AUDIO)
    }
    return out
}
