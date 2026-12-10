package com.monsoonmesh.ui.screens

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.monsoonmesh.media.MediaCaptureHelper
import com.monsoonmesh.protocol.PacketCodec.MessageType
import com.monsoonmesh.ui.MeshUiState
import com.monsoonmesh.ui.theme.MonsoonAmber
import com.monsoonmesh.ui.theme.MonsoonCyan
import com.monsoonmesh.ui.theme.MonsoonSafeGreen
import com.monsoonmesh.ui.theme.MonsoonSosRed
import kotlin.math.roundToInt

@Composable
fun SosScreen(
    state: MeshUiState,
    onSendAlert: (MessageType, Int, Int, Boolean, Boolean, String) -> Unit,
    onAttachPhoto: (ByteArray) -> Unit,
    onVoiceRecordState: (Boolean, ByteArray?) -> Unit,
    onClearAttachments: () -> Unit,
    onToggleStrobe: () -> Unit,
    onToggleSiren: () -> Unit,
    onSimulatePeerPin: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val voiceRecorder = remember { MediaCaptureHelper.VoiceSosRecorder(context.applicationContext) }
    DisposableEffect(Unit) {
        onDispose { voiceRecorder.cancel() }
    }

    val cameraLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.TakePicturePreview()
    ) { bitmap ->
        if (bitmap != null) {
            onAttachPhoto(MediaCaptureHelper.compressBitmapToJpegBytes(bitmap))
        }
    }

    val micPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted && voiceRecorder.startRecording()) {
            onVoiceRecordState(true, null)
        }
    }

    var selectedType by remember { mutableStateOf(MessageType.SOS_CRITICAL) }
    var waterDepth by remember { mutableFloatStateOf(175f) }
    var peopleCount by remember { mutableIntStateOf(3) }
    var needsMedical by remember { mutableStateOf(false) }
    var attachBulk by remember { mutableStateOf(true) }
    var note by remember { mutableStateOf("Trapped above ground floor, flood rising") }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = if (state.gatewayOnline) "GATEWAY ONLINE" else "CELL TOWERS DOWN - P2P MESH ACTIVE",
                    style = MaterialTheme.typography.labelLarge,
                    color = if (state.gatewayOnline) MonsoonSafeGreen else MonsoonCyan,
                    fontWeight = FontWeight.Bold
                )
                Text(text = state.lastStatusBanner, style = MaterialTheme.typography.bodyMedium)
                Text(
                    text = if (state.geoFix.isLiveFix) {
                        "GPS LIVE (${state.geoFix.provider}): %.5f, %.5f (±%.0fm)".format(
                            state.geoFix.lat,
                            state.geoFix.lon,
                            state.geoFix.accuracyM
                        )
                    } else {
                        "GPS acquiring fix (fallback: %.4f, %.4f)".format(state.geoFix.lat, state.geoFix.lon)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (state.geoFix.isLiveFix) MonsoonSafeGreen else MonsoonAmber
                )
                Text(
                    text = "ECDSA P-256 ID: ${state.identityTagHex} · Tier: ${state.policy.tier} · Battery ${state.batteryPct}%",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            OutlinedButton(
                onClick = onToggleStrobe,
                modifier = Modifier.weight(1f)
            ) {
                Text(if (state.strobeActive) "Stop SOS Strobe" else "SOS Morse Strobe")
            }
            OutlinedButton(
                onClick = onToggleSiren,
                modifier = Modifier.weight(1f)
            ) {
                Text(if (state.sirenActive) "Stop Siren" else "Rescue Siren")
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            listOf(
                MessageType.SOS_CRITICAL to "SOS Critical",
                MessageType.MEDICAL_URGENT to "Medical",
                MessageType.FLOOD_ALERT to "Flood Depth"
            ).forEach { (type, label) ->
                FilterChip(
                    selected = selectedType == type,
                    onClick = { selectedType = type },
                    label = { Text(label) }
                )
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Water Depth: ${waterDepth.roundToInt()} cm", fontWeight = FontWeight.SemiBold)
                Slider(
                    value = waterDepth,
                    onValueChange = { waterDepth = it },
                    valueRange = 0f..350f
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("People Trapped: $peopleCount", fontWeight = FontWeight.SemiBold)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { if (peopleCount > 0) peopleCount-- }) { Text("-") }
                        OutlinedButton(onClick = { if (peopleCount < 15) peopleCount++ }) { Text("+") }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Urgent Medical Aid Needed")
                    Switch(checked = needsMedical, onCheckedChange = { needsMedical = it })
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Signed Wi-Fi Direct Bulk Bundle")
                    Switch(checked = attachBulk, onCheckedChange = { attachBulk = it })
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(
                        onClick = { cameraLauncher.launch(null) },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            if (state.attachedPhotoBytes != null) {
                                "Photo (${state.attachedPhotoBytes.size / 1024}KB)"
                            } else {
                                "Flood Photo"
                            }
                        )
                    }
                    OutlinedButton(
                        onClick = {
                            if (state.isRecordingVoice) {
                                val bytes = voiceRecorder.stopAndReadBytes()
                                onVoiceRecordState(false, bytes)
                            } else {
                                val hasMic = ContextCompat.checkSelfPermission(
                                    context,
                                    Manifest.permission.RECORD_AUDIO
                                ) == PackageManager.PERMISSION_GRANTED
                                if (hasMic) {
                                    if (voiceRecorder.startRecording()) {
                                        onVoiceRecordState(true, null)
                                    }
                                } else {
                                    micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                }
                            }
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            when {
                                state.isRecordingVoice -> "Stop Rec"
                                state.attachedVoiceBytes != null -> "Voice (${state.attachedVoiceBytes.size / 1024}KB)"
                                else -> "Voice SOS"
                            }
                        )
                    }
                }

                if (state.attachedPhotoBytes != null || state.attachedVoiceBytes != null) {
                    TextButton(onClick = onClearAttachments) {
                        Text("Clear attached media")
                    }
                }

                OutlinedTextField(
                    value = note,
                    onValueChange = { note = it },
                    label = { Text("Situation Note (ECDSA-signed in Wi-Fi Direct bundle)") },
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }

        Button(
            onClick = {
                onSendAlert(
                    selectedType,
                    waterDepth.roundToInt(),
                    peopleCount,
                    needsMedical,
                    attachBulk,
                    note
                )
            },
            colors = ButtonDefaults.buttonColors(containerColor = MonsoonSosRed),
            modifier = Modifier
                .fillMaxWidth()
                .height(58.dp)
        ) {
            Text(
                text = "SIGN & BROADCAST ${selectedType.name}",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
        }

        if (state.demoMode) {
            OutlinedButton(
                onClick = onSimulatePeerPin,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Simulate Incoming Neighbor Flood Alert (BLE RX)")
            }
        }

        Spacer(modifier = Modifier.height(12.dp))
    }
}
