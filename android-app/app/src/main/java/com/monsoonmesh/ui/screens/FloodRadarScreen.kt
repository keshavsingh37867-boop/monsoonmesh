package com.monsoonmesh.ui.screens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.monsoonmesh.ui.MeshUiState
import com.monsoonmesh.ui.theme.MonsoonAmber
import com.monsoonmesh.ui.theme.MonsoonCyan
import com.monsoonmesh.ui.theme.MonsoonSafeGreen
import com.monsoonmesh.ui.theme.MonsoonSosRed
import kotlin.math.cos
import kotlin.math.sin

/**
 * Fully offline tactical peer & flood-hazard radar rendered with Jetpack Compose Canvas.
 */
@Composable
fun FloodRadarScreen(
    state: MeshUiState,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = "Offline Mesh & Haversine Radar",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = "Anchor: %.5f, %.5f (%s)".format(
                state.geoFix.lat,
                state.geoFix.lon,
                if (state.geoFix.isLiveFix) state.geoFix.provider else "fallback"
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Card(modifier = Modifier.fillMaxWidth()) {
            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(1.25f)
                    .padding(12.dp)
            ) {
                val center = Offset(size.width / 2f, size.height / 2f)
                val maxR = size.minDimension * 0.45f

                // Range rings (50m, 100m, 150m)
                listOf(0.35f, 0.7f, 1.0f).forEach { factor ->
                    drawCircle(
                        color = MonsoonCyan.copy(alpha = 0.25f),
                        radius = maxR * factor,
                        center = center,
                        style = Stroke(width = 2f)
                    )
                }

                // Local node center
                drawCircle(color = MonsoonSosRed, radius = 11f, center = center)

                // Nearby discovered peers
                state.peers.forEach { peer ->
                    val rad = Math.toRadians(peer.bearingDeg.toDouble())
                    val normDist = (peer.distanceM / 150f).coerceIn(0.15f, 0.95f)
                    val px = center.x + (cos(rad) * maxR * normDist).toFloat()
                    val py = center.y + (sin(rad) * maxR * normDist).toFloat()

                    val dotColor = when (peer.role) {
                        "GATEWAY" -> MonsoonSafeGreen
                        "BOAT" -> MonsoonAmber
                        else -> MonsoonCyan
                    }
                    if (peer.wifiDirectReady) {
                        drawLine(
                            color = MonsoonSafeGreen.copy(alpha = 0.35f),
                            start = center,
                            end = Offset(px, py),
                            strokeWidth = 3f
                        )
                    }
                    drawCircle(color = dotColor, radius = 12f, center = Offset(px, py))
                }
            }
        }

        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(state.peers) { peer ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column {
                            Text("${peer.label} (${peer.role})", fontWeight = FontWeight.SemiBold)
                            Text(
                                "${peer.distanceM.toInt()}m · ${peer.bearingDeg.toInt()}° · ${peer.rssiDbm} dBm",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Text(
                            text = if (peer.wifiDirectReady) "Wi-Fi P2P Ready" else "BLE Relay",
                            color = if (peer.wifiDirectReady) Color(0xFF4ADE80) else MonsoonCyan,
                            style = MaterialTheme.typography.labelMedium
                        )
                    }
                }
            }
        }
    }
}
