package com.monsoonmesh.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.monsoonmesh.protocol.PacketCodec
import com.monsoonmesh.ui.MeshUiState
import com.monsoonmesh.ui.theme.MonsoonCyan

@Composable
fun MeshConsoleScreen(
    state: MeshUiState,
    onToggleDemoMode: (Boolean) -> Unit,
    onSetDemoBattery: (Int) -> Unit,
    onGatewayUrlChange: (String) -> Unit,
    onSyncGatewayNow: () -> Unit,
    modifier: Modifier = Modifier
) {
    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text("Single-Phone Demo Mode", fontWeight = FontWeight.Bold)
                            Text(
                                "Simulates multi-hop BLE + Wi-Fi Direct ACK locally",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(checked = state.demoMode, onCheckedChange = onToggleDemoMode)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { onSetDemoBattery(80) }) { Text("80% Bat") }
                        OutlinedButton(onClick = { onSetDemoBattery(35) }) { Text("35% Bat") }
                        OutlinedButton(onClick = { onSetDemoBattery(14) }) { Text("14% Survival") }
                    }
                }
            }
        }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Rescue HQ Gateway Bridge", fontWeight = FontWeight.Bold)
                    OutlinedTextField(
                        value = state.gatewayUrl,
                        onValueChange = onGatewayUrlChange,
                        label = { Text("Dashboard Base URL") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { onGatewayUrlChange("http://127.0.0.1:8787") }) {
                            Text("ADB USB")
                        }
                        OutlinedButton(onClick = { onGatewayUrlChange("http://10.0.2.2:8787") }) {
                            Text("Emulator")
                        }
                        Button(onClick = onSyncGatewayNow) {
                            Text("Sync HQ")
                        }
                    }
                }
            }
        }

        item {
            Text(
                text = "DTN Priority Queue (${state.queue.size})",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
        }

        items(state.queue) { item ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        "${item.beacon.type} · P${item.beacon.priority} · Hop ${item.beacon.hopCount}/${item.beacon.maxHops}",
                        fontWeight = FontWeight.SemiBold,
                        color = MonsoonCyan
                    )
                    Text(
                        "ID ${item.beacon.messageIdHex()} · Depth ${item.beacon.waterDepthCm}cm · Bulk=${item.hasLocalBulkPayload} · SigVerified=${item.bulkPayload?.signatureVerified == true}",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        text = PacketCodec.toHex(item.beaconBytes),
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.labelSmall
                    )
                }
            }
        }

        item {
            Text(
                text = "Radio Telemetry Log",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
        }

        items(state.logs) { line ->
            Text(
                text = "• $line",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
