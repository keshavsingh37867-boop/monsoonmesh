package com.monsoonmesh.protocol

import com.monsoonmesh.protocol.PacketCodec.BeaconPacket
import com.monsoonmesh.protocol.PacketCodec.BundleItem
import com.monsoonmesh.protocol.PacketCodec.Flags
import com.monsoonmesh.protocol.PacketCodec.MessageType
import java.util.concurrent.ConcurrentHashMap

/**
 * Pure-Kotlin Priority Delay-Tolerant Store-Carry-Forward (DTN) Mesh Router.
 * Coordinates incoming 24-byte BLE beacons, ECDSA P-256 signed Wi-Fi Direct bulk escalation,
 * Gateway uplink suppression, and ACK tombstone propagation.
 */
class MeshRouter(
    val localIdentity: MeshCrypto.Identity = MeshCrypto.generateSoftwareIdentity(),
    private val dedupCache: DeduplicationCache = DeduplicationCache()
) {
    val localSenderTag: Int get() = localIdentity.senderTag

    data class QueuedEntry(
        val beacon: BeaconPacket,
        val beaconBytes: ByteArray,
        val hasLocalBulkPayload: Boolean,
        val bulkPayload: BundleItem? = null,
        val receivedAtMs: Long,
        val uploadedToGateway: Boolean = false
    )

    data class IngestDecision(
        val accepted: Boolean,
        val suppressedByCache: Boolean = false,
        val shouldTriggerWifiDirectPull: Boolean = false,
        val wifiGroupCode: Int = 0,
        val wifiTcpPort: Int = PacketCodec.DEFAULT_WIFI_TCP_PORT,
        val clearedLocalSosByAck: Boolean = false,
        val needsGatewayUpload: Boolean = false,
        val decoded: BeaconPacket? = null
    )

    data class WifiBundleIngestResult(
        val storedIds: List<Long>,
        val verifiedCount: Int,
        val rejectedReason: String? = null
    )

    private val queue = ConcurrentHashMap<Long, QueuedEntry>()
    private val localOriginatedIds = ConcurrentHashMap.newKeySet<Long>()

    @Volatile
    var hasGatewayUplink: Boolean = false

    fun originateAlert(
        type: MessageType,
        lat: Double,
        lon: Double,
        waterDepthCm: Int,
        peopleCount: Int,
        batteryPct: Int,
        needsMedical: Boolean = false,
        bulkPayloadBytes: ByteArray? = null,
        bulkKind: PacketCodec.BundlePayloadKind = PacketCodec.BundlePayloadKind.TEXT_JSON,
        messageId: Long = (System.nanoTime() xor (localSenderTag.toLong() shl 16)) and 0xFFFFFFFFL,
        wifiGroupCode: Int = (0x4D00 or (localSenderTag and 0xFF)),
        nowMs: Long = System.currentTimeMillis()
    ): QueuedEntry {
        var flags = Flags.ACK_REQUESTED
        if (bulkPayloadBytes != null) flags = flags or Flags.HAS_BULK_WIFI
        if (needsMedical || type == MessageType.MEDICAL_URGENT) flags = flags or Flags.NEEDS_MEDICAL
        if (hasGatewayUplink) flags = flags or Flags.IS_GATEWAY

        val packet = BeaconPacket(
            type = type,
            priority = type.defaultPriority,
            flags = flags,
            messageId = messageId,
            senderTag = localSenderTag and 0xFFFF,
            hopCount = 0,
            maxHops = 12,
            lat = lat,
            lon = lon,
            waterDepthCm = waterDepthCm,
            batteryPct = batteryPct,
            peopleCount = peopleCount,
            wifiGroupCode = wifiGroupCode,
            wifiTcpPort = PacketCodec.DEFAULT_WIFI_TCP_PORT
        )
        val raw = PacketCodec.encodeBeacon(packet)
        val decoded = PacketCodec.decodeBeacon(raw)
        val bundleItem = bulkPayloadBytes?.let { payload ->
            val signature = MeshCrypto.signBundleItem(localIdentity, raw, bulkKind, payload)
            BundleItem(
                beacon = decoded,
                beaconBytes = raw,
                kind = bulkKind,
                payload = payload,
                publicKeyDer = localIdentity.publicKeyDer,
                signatureDer = signature,
                signatureVerified = true
            )
        }
        val entry = QueuedEntry(
            beacon = decoded,
            beaconBytes = raw,
            hasLocalBulkPayload = bundleItem != null,
            bulkPayload = bundleItem,
            receivedAtMs = nowMs
        )
        dedupCache.markSeen(messageId, nowMs)
        localOriginatedIds.add(messageId)
        queue[messageId] = entry
        return entry
    }

    /**
     * Process an incoming 24-byte BLE advertisement packet from a nearby peer.
     */
    fun onBleBeaconReceived(
        rawBytes: ByteArray,
        policy: PowerPolicyEngine.RadioPolicy,
        nowMs: Long = System.currentTimeMillis()
    ): IngestDecision {
        val decoded = runCatching { PacketCodec.decodeBeacon(rawBytes) }.getOrNull()
            ?: return IngestDecision(accepted = false)

        val msgId = decoded.messageId
        val alreadySeen = dedupCache.hasSeen(msgId, nowMs)
        val alreadyAcked = decoded.type != MessageType.GATEWAY_ACK && dedupCache.isAcked(msgId, nowMs)

        val existing = queue[msgId]
        val needsBulkPull = decoded.hasBulkWifi &&
            (existing?.hasLocalBulkPayload != true) &&
            policy.allowWifiDirectHandoff &&
            (!alreadyAcked || hasGatewayUplink)

        if (alreadyAcked && !needsBulkPull) {
            return IngestDecision(accepted = false, suppressedByCache = true, decoded = decoded)
        }
        if (alreadySeen && !needsBulkPull) {
            return IngestDecision(accepted = false, suppressedByCache = true, decoded = decoded)
        }

        var clearedLocalSos = false
        if (!alreadySeen) {
            dedupCache.markSeen(msgId, nowMs)
            if (decoded.type == MessageType.GATEWAY_ACK) {
                val targetId = decoded.ackTargetMessageId
                dedupCache.markAcked(targetId, nowMs)
                queue.remove(targetId)
                if (localOriginatedIds.remove(targetId)) {
                    clearedLocalSos = true
                }
            }

            if (decoded.hopCount < decoded.maxHops) {
                val forwardedBytes = PacketCodec.withIncrementedHop(
                    rawBytes,
                    clearBulkFlag = (existing?.hasLocalBulkPayload != true)
                )
                if (forwardedBytes != null) {
                    val forwardedBeacon = PacketCodec.decodeBeacon(forwardedBytes)
                    queue[msgId] = QueuedEntry(
                        beacon = forwardedBeacon,
                        beaconBytes = forwardedBytes,
                        hasLocalBulkPayload = false,
                        bulkPayload = null,
                        receivedAtMs = nowMs
                    )
                }
            }
        }

        return IngestDecision(
            accepted = !alreadySeen,
            shouldTriggerWifiDirectPull = needsBulkPull,
            wifiGroupCode = decoded.wifiGroupCode,
            wifiTcpPort = decoded.wifiTcpPort,
            clearedLocalSosByAck = clearedLocalSos,
            needsGatewayUpload = hasGatewayUplink && decoded.type != MessageType.GATEWAY_ACK,
            decoded = decoded
        )
    }

    /**
     * Verify ECDSA P-256 signatures and ingest bulk bundle items received over Wi-Fi Direct.
     */
    fun onWifiBundleReceived(
        bundleBytes: ByteArray,
        requireSignature: Boolean = true,
        nowMs: Long = System.currentTimeMillis()
    ): WifiBundleIngestResult {
        val items = runCatching {
            PacketCodec.decodeWifiBundle(bundleBytes, requireSignature = requireSignature)
        }.getOrElse { err ->
            return WifiBundleIngestResult(
                storedIds = emptyList(),
                verifiedCount = 0,
                rejectedReason = err.message ?: "Signature verification failed"
            )
        }

        val storedIds = mutableListOf<Long>()
        var verifiedCount = 0
        for (item in items) {
            val id = item.beacon.messageId
            if (dedupCache.isAcked(id, nowMs) && !hasGatewayUplink) continue
            dedupCache.markSeen(id, nowMs)
            if (item.signatureVerified) verifiedCount++
            val updatedBeacon = item.beacon.copy(
                hopCount = (item.beacon.hopCount + 1).coerceAtMost(item.beacon.maxHops),
                flags = item.beacon.flags or Flags.HAS_BULK_WIFI
            )
            val updatedBytes = PacketCodec.encodeBeacon(updatedBeacon)
            queue[id] = QueuedEntry(
                beacon = updatedBeacon,
                beaconBytes = updatedBytes,
                hasLocalBulkPayload = true,
                bulkPayload = item,
                receivedAtMs = nowMs
            )
            storedIds.add(id)
        }
        return WifiBundleIngestResult(storedIds = storedIds, verifiedCount = verifiedCount)
    }

    fun selectOutgoingBeacons(limit: Int): List<QueuedEntry> =
        queue.values
            .asSequence()
            .filter { it.beacon.hopCount < it.beacon.maxHops }
            .sortedWith(
                compareByDescending<QueuedEntry> { it.beacon.priority }
                    .thenBy { it.beacon.hopCount }
                    .thenBy { it.receivedAtMs }
            )
            .take(limit)
            .toList()

    fun exportBulkBundleBytes(): ByteArray? {
        val items = queue.values.mapNotNull { it.bulkPayload }
        if (items.isEmpty()) return null
        return PacketCodec.encodeWifiBundle(items, localIdentity)
    }

    fun markUploadedAndCreateAck(
        targetMessageId: Long,
        lat: Double,
        lon: Double,
        nowMs: Long = System.currentTimeMillis()
    ): QueuedEntry {
        dedupCache.markAcked(targetMessageId, nowMs)
        queue.remove(targetMessageId)

        val ackId = (System.nanoTime() xor (targetMessageId shl 1)) and 0xFFFFFFFFL
        val ackPacket = BeaconPacket(
            type = MessageType.GATEWAY_ACK,
            priority = MessageType.GATEWAY_ACK.defaultPriority,
            flags = Flags.IS_GATEWAY,
            messageId = ackId,
            senderTag = localSenderTag and 0xFFFF,
            hopCount = 0,
            maxHops = 14,
            lat = lat,
            lon = lon,
            waterDepthCm = 0,
            batteryPct = 100,
            peopleCount = 0,
            ackTargetMessageId = targetMessageId
        )
        val raw = PacketCodec.encodeBeacon(ackPacket)
        val entry = QueuedEntry(
            beacon = PacketCodec.decodeBeacon(raw),
            beaconBytes = raw,
            hasLocalBulkPayload = false,
            receivedAtMs = nowMs,
            uploadedToGateway = true
        )
        dedupCache.markSeen(ackId, nowMs)
        queue[ackId] = entry
        return entry
    }

    fun hasActiveLocalSos(): Boolean = localOriginatedIds.isNotEmpty()

    fun hasCriticalQueue(): Boolean = queue.values.any {
        it.beacon.type == MessageType.SOS_CRITICAL ||
            it.beacon.type == MessageType.MEDICAL_URGENT ||
            it.beacon.type == MessageType.GATEWAY_ACK
    }

    fun snapshotQueue(): List<QueuedEntry> =
        queue.values.sortedByDescending { it.beacon.priority }

    fun restorePersistedEntries(entries: List<QueuedEntry>) {
        for (e in entries) {
            queue[e.beacon.messageId] = e
            dedupCache.markSeen(e.beacon.messageId, e.receivedAtMs)
        }
    }
}
