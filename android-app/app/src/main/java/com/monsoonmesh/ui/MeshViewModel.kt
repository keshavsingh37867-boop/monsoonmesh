package com.monsoonmesh.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.monsoonmesh.protocol.MeshCrypto
import com.monsoonmesh.protocol.MeshRouter
import com.monsoonmesh.protocol.PacketCodec
import com.monsoonmesh.protocol.PowerPolicyEngine
import com.monsoonmesh.service.MeshForegroundService
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class RadarPeer(
    val id: String,
    val label: String,
    val role: String,
    val distanceM: Float,
    val bearingDeg: Float,
    val rssiDbm: Int,
    val wifiDirectReady: Boolean
)

data class MeshUiState(
    val demoMode: Boolean = true,
    val gatewayOnline: Boolean = false,
    val batteryPct: Int = 68,
    val identityTagHex: String = "0x0000",
    val attachedPhotoBytes: ByteArray? = null,
    val attachedVoiceBytes: ByteArray? = null,
    val isRecordingVoice: Boolean = false,
    val policy: PowerPolicyEngine.RadioPolicy = PowerPolicyEngine.evaluate(68, false, false),
    val queue: List<MeshRouter.QueuedEntry> = emptyList(),
    val peers: List<RadarPeer> = emptyList(),
    val logs: List<String> = emptyList(),
    val lastStatusBanner: String = "Offline P2P BLE + Wi-Fi Direct Standby"
)

class MeshViewModel : ViewModel() {
    private val demoIdentity = MeshCrypto.generateSoftwareIdentity()
    private val demoRouter = MeshRouter(localIdentity = demoIdentity)
    private var boundService: MeshForegroundService? = null

    private val _uiState = MutableStateFlow(
        MeshUiState(
            identityTagHex = "0x%04X".format(demoIdentity.senderTag),
            peers = defaultDemoPeers(),
            logs = listOf(
                "ECDSA P-256 Identity 0x%04X ready; BLE 0xFD7A active".format(demoIdentity.senderTag)
            )
        )
    )
    val uiState: StateFlow<MeshUiState> = _uiState.asStateFlow()

    fun attachService(service: MeshForegroundService) {
        boundService = service
        viewModelScope.launch {
            service.policy.collect { p ->
                if (!_uiState.value.demoMode) {
                    _uiState.update {
                        it.copy(
                            identityTagHex = "0x%04X".format(service.router.localSenderTag),
                            policy = p,
                            queue = service.router.snapshotQueue(),
                            gatewayOnline = service.gatewayOnline.value,
                            logs = service.logs.value
                        )
                    }
                }
            }
        }
    }

    fun toggleDemoMode(enabled: Boolean) {
        _uiState.update { state ->
            val activeRouter = if (enabled) demoRouter else boundService?.router ?: demoRouter
            state.copy(
                demoMode = enabled,
                identityTagHex = "0x%04X".format(activeRouter.localSenderTag),
                queue = activeRouter.snapshotQueue(),
                lastStatusBanner = if (enabled) "Hackathon Single-Phone Demo Mode" else "Live Hardware Radio Mode"
            )
        }
    }

    fun attachCapturedPhoto(jpegBytes: ByteArray) {
        _uiState.update {
            it.copy(
                attachedPhotoBytes = jpegBytes,
                logs = listOf("Captured & compressed flood photo (${jpegBytes.size / 1024} KB JPEG)") + it.logs
            )
        }
    }

    fun setVoiceRecordingState(recording: Boolean, audioBytes: ByteArray? = null) {
        _uiState.update { state ->
            val nextLogs = if (audioBytes != null) {
                listOf("Recorded Voice SOS clip (${audioBytes.size / 1024} KB AAC)") + state.logs
            } else {
                state.logs
            }
            state.copy(
                isRecordingVoice = recording,
                attachedVoiceBytes = audioBytes ?: state.attachedVoiceBytes,
                logs = nextLogs
            )
        }
    }

    fun clearAttachments() {
        _uiState.update { it.copy(attachedPhotoBytes = null, attachedVoiceBytes = null) }
    }

    fun setDemoBatteryPct(pct: Int) {
        val clamped = pct.coerceIn(5, 100)
        val policy = PowerPolicyEngine.evaluate(
            batteryPct = clamped,
            hasActiveLocalSos = demoRouter.hasActiveLocalSos(),
            hasCriticalQueue = demoRouter.hasCriticalQueue()
        )
        _uiState.update {
            it.copy(
                batteryPct = clamped,
                policy = policy,
                logs = listOf("Battery $clamped% -> Policy ${policy.tier} (${policy.scanWindowMs}ms/${policy.sleepWindowMs}ms)") + it.logs
            )
        }
    }

    fun sendEmergencyAlert(
        type: PacketCodec.MessageType,
        waterDepthCm: Int,
        peopleCount: Int,
        needsMedical: Boolean,
        attachBulkMedia: Boolean,
        note: String
    ) {
        val state = _uiState.value
        val (bulkBytes, bulkKind) = when {
            !attachBulkMedia -> null to PacketCodec.BundlePayloadKind.TEXT_JSON
            state.attachedPhotoBytes != null ->
                state.attachedPhotoBytes to PacketCodec.BundlePayloadKind.FLOOD_PHOTO_WEBP
            state.attachedVoiceBytes != null ->
                state.attachedVoiceBytes to PacketCodec.BundlePayloadKind.VOICE_OPUS
            else ->
                note.toByteArray(Charsets.UTF_8) to PacketCodec.BundlePayloadKind.TEXT_JSON
        }

        if (!state.demoMode && boundService != null) {
            val entry = boundService!!.submitLocalAlert(
                type = type,
                lat = 19.0760,
                lon = 72.8777,
                waterDepthCm = waterDepthCm,
                peopleCount = peopleCount,
                needsMedical = needsMedical,
                bulkPayloadBytes = bulkBytes,
                bulkKind = bulkKind
            )
            _uiState.update {
                it.copy(
                    queue = boundService!!.router.snapshotQueue(),
                    attachedPhotoBytes = null,
                    attachedVoiceBytes = null,
                    lastStatusBanner = "Signed & Broadcast ${type.name} (${entry.beacon.messageIdHex()})"
                )
            }
            return
        }

        val entry = demoRouter.originateAlert(
            type = type,
            lat = 19.0760,
            lon = 72.8777,
            waterDepthCm = waterDepthCm,
            peopleCount = peopleCount,
            batteryPct = state.batteryPct,
            needsMedical = needsMedical,
            bulkPayloadBytes = bulkBytes,
            bulkKind = bulkKind
        )
        val policy = PowerPolicyEngine.evaluate(
            batteryPct = state.batteryPct,
            hasActiveLocalSos = demoRouter.hasActiveLocalSos(),
            hasCriticalQueue = demoRouter.hasCriticalQueue()
        )
        val hex = PacketCodec.toHex(entry.beaconBytes)
        _uiState.update {
            it.copy(
                policy = policy,
                queue = demoRouter.snapshotQueue(),
                attachedPhotoBytes = null,
                attachedVoiceBytes = null,
                lastStatusBanner = "Signed SOS Burst Active: ${entry.beacon.messageIdHex()}",
                logs = listOf(
                    "ECDSA-signed ${bulkKind.name} (${bulkBytes?.size ?: 0}B) + BLE 24B TX [${hex.take(16)}...]"
                ) + it.logs
            )
        }

        viewModelScope.launch {
            delay(1600)
            if (bulkBytes != null) {
                val bundleBytes = demoRouter.exportBulkBundleBytes()
                val verified = bundleBytes?.let { PacketCodec.decodeWifiBundle(it, requireSignature = true) }
                _uiState.update {
                    it.copy(
                        logs = listOf(
                            "BLE HAS_BULK_WIFI woke Wi-Fi Direct -> Boat-01 verified ECDSA (${verified?.size ?: 0} item) & tore down"
                        ) + it.logs
                    )
                }
            }
            delay(2200)
            val ackEntry = demoRouter.markUploadedAndCreateAck(
                targetMessageId = entry.beacon.messageId,
                lat = 19.0820,
                lon = 72.8890
            )
            val ackDecision = demoRouter.onBleBeaconReceived(ackEntry.beaconBytes, policy)
            _uiState.update {
                it.copy(
                    queue = demoRouter.snapshotQueue(),
                    lastStatusBanner = "Gateway ACK received! Rescue HQ notified.",
                    logs = listOf(
                        "GATEWAY_ACK ${ackEntry.beacon.messageIdHex()} suppressed redundant relays (cleared=${ackDecision.clearedLocalSosByAck})"
                    ) + it.logs
                )
            }
        }
    }

    fun simulateIncomingFloodPin() {
        val peerIdentity = MeshCrypto.generateSoftwareIdentity()
        val incomingBytes = PacketCodec.encodeBeacon(
            PacketCodec.BeaconPacket(
                type = PacketCodec.MessageType.FLOOD_ALERT,
                flags = PacketCodec.Flags.HAS_BULK_WIFI or PacketCodec.Flags.ACK_REQUESTED,
                messageId = (System.nanoTime() and 0xFFFFFFFFL),
                senderTag = peerIdentity.senderTag,
                hopCount = 1,
                maxHops = 10,
                lat = 19.0772,
                lon = 72.8789,
                waterDepthCm = 215,
                batteryPct = 42,
                peopleCount = 0,
                wifiGroupCode = 0x4D12
            )
        )
        val decision = demoRouter.onBleBeaconReceived(incomingBytes, _uiState.value.policy)
        _uiState.update {
            it.copy(
                queue = demoRouter.snapshotQueue(),
                logs = listOf(
                    "BLE RX Flood Alert (215 cm, tag=0x%04X) -> accepted=${decision.accepted}".format(peerIdentity.senderTag)
                ) + it.logs
            )
        }
    }

    private fun defaultDemoPeers(): List<RadarPeer> = listOf(
        RadarPeer("V-01", "Volunteer Priya", "VOLUNTEER", 38f, 40f, -61, true),
        RadarPeer("B-01", "NDRF Boat-04", "BOAT", 72f, 125f, -74, true),
        RadarPeer("C-07", "Sector-2 Relay", "CITIZEN", 55f, 265f, -69, false),
        RadarPeer("G-HQ", "Hillside Shelter", "GATEWAY", 118f, 82f, -84, true)
    )
}
