package com.monsoonmesh.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.monsoonmesh.location.GeoFix
import com.monsoonmesh.location.LocationHelper
import com.monsoonmesh.media.DistressSignalHelper
import com.monsoonmesh.network.GatewaySyncClient
import com.monsoonmesh.protocol.MeshCrypto
import com.monsoonmesh.protocol.MeshRouter
import com.monsoonmesh.protocol.PacketCodec
import com.monsoonmesh.protocol.PowerPolicyEngine
import com.monsoonmesh.service.MeshForegroundService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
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
    val gatewayUrl: String = "http://127.0.0.1:8787",
    val batteryPct: Int = 68,
    val identityTagHex: String = "0x0000",
    val geoFix: GeoFix = GeoFix(),
    val strobeActive: Boolean = false,
    val sirenActive: Boolean = false,
    val attachedPhotoBytes: ByteArray? = null,
    val attachedVoiceBytes: ByteArray? = null,
    val isRecordingVoice: Boolean = false,
    val policy: PowerPolicyEngine.RadioPolicy = PowerPolicyEngine.evaluate(68, false, false),
    val queue: List<MeshRouter.QueuedEntry> = emptyList(),
    val peers: List<RadarPeer> = emptyList(),
    val logs: List<String> = emptyList(),
    val lastStatusBanner: String = "Offline P2P BLE + Wi-Fi Direct Standby"
)

class MeshViewModel(application: Application) : AndroidViewModel(application) {
    private val demoIdentity = MeshCrypto.generateSoftwareIdentity()
    private val demoRouter = MeshRouter(localIdentity = demoIdentity)
    private val distressHelper = DistressSignalHelper(application)
    private val localLocationHelper = LocationHelper(application)
    private var boundService: MeshForegroundService? = null

    private val _uiState = MutableStateFlow(
        MeshUiState(
            identityTagHex = "0x%04X".format(demoIdentity.senderTag),
            peers = defaultDemoPeers(GeoFix()),
            logs = listOf(
                "ECDSA P-256 Identity 0x%04X ready; BLE 0xFD7A active".format(demoIdentity.senderTag)
            )
        )
    )
    val uiState: StateFlow<MeshUiState> = _uiState.asStateFlow()

    init {
        localLocationHelper.start()
        viewModelScope.launch {
            localLocationHelper.currentFix.collect { fix ->
                if (_uiState.value.demoMode) {
                    _uiState.update { it.copy(geoFix = fix, peers = defaultDemoPeers(fix)) }
                }
            }
        }
    }

    fun attachService(service: MeshForegroundService) {
        boundService = service
        viewModelScope.launch {
            combine(
                service.policy,
                service.currentFix,
                service.discoveredPeers,
                service.gatewayOnline,
                service.gatewayUrl
            ) { policy, fix, peers, online, url ->
                arrayOf(policy, fix, peers, online, url)
            }.collect { values ->
                if (!_uiState.value.demoMode) {
                    val policy = values[0] as PowerPolicyEngine.RadioPolicy
                    val fix = values[1] as GeoFix
                    @Suppress("UNCHECKED_CAST")
                    val rawPeers = values[2] as List<MeshForegroundService.DiscoveredBlePeer>
                    val online = values[3] as Boolean
                    val url = values[4] as String

                    val mappedPeers = rawPeers.map { peer ->
                        RadarPeer(
                            id = "0x%04X".format(peer.senderTag),
                            label = "Node 0x%04X (${peer.address.takeLast(5)})".format(peer.senderTag),
                            role = if (peer.waterDepthCm > 0) "CITIZEN" else "VOLUNTEER",
                            distanceM = LocationHelper.distanceMeters(fix.lat, fix.lon, peer.lat, peer.lon)
                                .coerceIn(3f, 250f),
                            bearingDeg = LocationHelper.bearingDegrees(fix.lat, fix.lon, peer.lat, peer.lon),
                            rssiDbm = peer.rssiDbm,
                            wifiDirectReady = peer.wifiDirectReady
                        )
                    }

                    _uiState.update {
                        it.copy(
                            identityTagHex = "0x%04X".format(service.router.localSenderTag),
                            policy = policy,
                            geoFix = fix,
                            peers = if (mappedPeers.isNotEmpty()) mappedPeers else it.peers,
                            queue = service.router.snapshotQueue(),
                            gatewayOnline = online,
                            gatewayUrl = url,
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
                peers = if (enabled) defaultDemoPeers(state.geoFix) else state.peers,
                queue = activeRouter.snapshotQueue(),
                lastStatusBanner = if (enabled) "Hackathon Single-Phone Demo Mode" else "Live Hardware Radio Mode"
            )
        }
    }

    fun updateGatewayUrl(url: String) {
        _uiState.update { it.copy(gatewayUrl = url) }
        boundService?.setGatewayUrl(url)
    }

    fun syncToGatewayNow() {
        val state = _uiState.value
        if (!state.demoMode && boundService != null) {
            boundService?.triggerManualGatewaySync()
            return
        }
        val items = demoRouter.snapshotQueue().filter {
            it.beacon.type != PacketCodec.MessageType.GATEWAY_ACK
        }
        if (items.isEmpty()) {
            _uiState.update { it.copy(logs = listOf("No pending alerts in queue to sync to HQ") + it.logs) }
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            for (item in items) {
                val res = GatewaySyncClient.uploadPacket(state.gatewayUrl, item, demoIdentity)
                if (res.success && res.ackBeaconBytes != null) {
                    demoRouter.onBleBeaconReceived(res.ackBeaconBytes, state.policy)
                    _uiState.update {
                        it.copy(
                            queue = demoRouter.snapshotQueue(),
                            lastStatusBanner = "Uploaded to Live Rescue HQ Dashboard!",
                            logs = listOf("HTTP Bridge uploaded ${item.beacon.messageIdHex()} (sig=${res.signatureVerified}) -> ACK received") + it.logs
                        )
                    }
                } else {
                    _uiState.update {
                        it.copy(logs = listOf("HQ Bridge failed (${res.error}); check URL ${state.gatewayUrl}") + it.logs)
                    }
                }
            }
        }
    }

    fun toggleSosStrobe() {
        if (distressHelper.isStrobeActive()) {
            distressHelper.stopSosStrobe()
            _uiState.update {
                it.copy(strobeActive = false, logs = listOf("SOS Morse flashlight strobe stopped") + it.logs)
            }
        } else {
            distressHelper.startSosStrobe(viewModelScope)
            _uiState.update {
                it.copy(strobeActive = true, logs = listOf("SOS Morse flashlight strobe (... --- ...) active") + it.logs)
            }
        }
    }

    fun toggleRescueSiren() {
        if (distressHelper.isSirenActive()) {
            distressHelper.stopRescueSiren()
            _uiState.update {
                it.copy(sirenActive = false, logs = listOf("Acoustic rescue whistle siren stopped") + it.logs)
            }
        } else {
            distressHelper.startRescueSiren(viewModelScope)
            _uiState.update {
                it.copy(sirenActive = true, logs = listOf("2.8-3.2 kHz acoustic rescue whistle siren active") + it.logs)
            }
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
        val fix = state.geoFix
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
                lat = fix.lat,
                lon = fix.lon,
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
            lat = fix.lat,
            lon = fix.lon,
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
                    "ECDSA-signed ${bulkKind.name} (${bulkBytes?.size ?: 0}B) @ %.4f,%.4f + BLE 24B TX [${hex.take(16)}...]".format(
                        fix.lat,
                        fix.lon
                    )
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
            // Attempt real HTTP sync to Rescue HQ if reachable, otherwise run local simulated Gateway ACK
            val syncAttempt = kotlinx.coroutines.withContext(Dispatchers.IO) {
                GatewaySyncClient.uploadPacket(state.gatewayUrl, entry, demoIdentity)
            }
            if (syncAttempt.success && syncAttempt.ackBeaconBytes != null) {
                demoRouter.onBleBeaconReceived(syncAttempt.ackBeaconBytes, policy)
                _uiState.update {
                    it.copy(
                        queue = demoRouter.snapshotQueue(),
                        lastStatusBanner = "Live Rescue HQ received SOS & issued GATEWAY_ACK!",
                        logs = listOf("HTTP Bridge -> Live Rescue HQ Dashboard verified & ACKed ${entry.beacon.messageIdHex()}") + it.logs
                    )
                }
                return@launch
            }

            delay(2200)
            val ackEntry = demoRouter.markUploadedAndCreateAck(
                targetMessageId = entry.beacon.messageId,
                lat = fix.lat + 0.005,
                lon = fix.lon + 0.006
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
        val fix = _uiState.value.geoFix
        val peerIdentity = MeshCrypto.generateSoftwareIdentity()
        val incomingBytes = PacketCodec.encodeBeacon(
            PacketCodec.BeaconPacket(
                type = PacketCodec.MessageType.FLOOD_ALERT,
                flags = PacketCodec.Flags.HAS_BULK_WIFI or PacketCodec.Flags.ACK_REQUESTED,
                messageId = (System.nanoTime() and 0xFFFFFFFFL),
                senderTag = peerIdentity.senderTag,
                hopCount = 1,
                maxHops = 10,
                lat = fix.lat + 0.0008,
                lon = fix.lon + 0.0009,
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

    private fun defaultDemoPeers(fix: GeoFix): List<RadarPeer> {
        val targets = listOf(
            Triple("V-01", "Volunteer Priya", "VOLUNTEER") to Pair(fix.lat + 0.00032, fix.lon + 0.00028),
            Triple("B-01", "NDRF Boat-04", "BOAT") to Pair(fix.lat - 0.00045, fix.lon + 0.00058),
            Triple("C-07", "Sector-2 Relay", "CITIZEN") to Pair(fix.lat - 0.00012, fix.lon - 0.00052),
            Triple("G-HQ", "Hillside Shelter", "GATEWAY") to Pair(fix.lat + 0.00022, fix.lon + 0.00105)
        )
        return targets.mapIndexed { idx, (meta, coords) ->
            RadarPeer(
                id = meta.first,
                label = meta.second,
                role = meta.third,
                distanceM = LocationHelper.distanceMeters(fix.lat, fix.lon, coords.first, coords.second),
                bearingDeg = LocationHelper.bearingDegrees(fix.lat, fix.lon, coords.first, coords.second),
                rssiDbm = -61 - idx * 7,
                wifiDirectReady = meta.third != "CITIZEN"
            )
        }
    }

    override fun onCleared() {
        localLocationHelper.stop()
        distressHelper.stopAll()
        super.onCleared()
    }
}
