package com.monsoonmesh.protocol

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import kotlin.math.roundToInt

/**
 * Compact 24-byte BLE Advertising Wire Codec and Wi-Fi Direct MMBD Bundle Codec.
 * Byte-for-byte compatible with `protocol-spec/wire-vectors.json` and `simulator/src/packetCodec.mjs`.
 */
object PacketCodec {
    const val PROTOCOL_VERSION = 1
    const val BUNDLE_VERSION_LEGACY = 1
    const val BUNDLE_VERSION_SIGNED = 2
    const val BLE_PACKET_BYTES = 24
    const val SERVICE_UUID_16 = 0xFD7A
    const val DEFAULT_WIFI_TCP_PORT = 8988
    private const val MAX_INT24 = 8388607.0

    enum class MessageType(val code: Int, val defaultPriority: Int) {
        SOS_CRITICAL(0, 15),
        MEDICAL_URGENT(1, 12),
        FLOOD_ALERT(2, 9),
        RESCUE_BEACON(3, 6),
        GATEWAY_ACK(4, 8),
        HEARTBEAT(5, 1);

        companion object {
            fun fromCode(code: Int): MessageType =
                entries.firstOrNull { it.code == code }
                    ?: throw IllegalArgumentException("Unknown message type code: $code")
        }
    }

    object Flags {
        const val HAS_BULK_WIFI = 0x01
        const val IS_GATEWAY = 0x02
        const val NEEDS_MEDICAL = 0x04
        const val ACK_REQUESTED = 0x08
    }

    enum class BundlePayloadKind(val code: Int) {
        TEXT_JSON(0),
        VOICE_OPUS(1),
        FLOOD_PHOTO_WEBP(2),
        ACK_BATCH(3);

        companion object {
            fun fromCode(code: Int): BundlePayloadKind =
                entries.firstOrNull { it.code == code } ?: TEXT_JSON
        }
    }

    data class BeaconPacket(
        val version: Int = PROTOCOL_VERSION,
        val type: MessageType,
        val priority: Int = type.defaultPriority,
        val flags: Int = 0,
        val messageId: Long,
        val senderTag: Int,
        val hopCount: Int = 0,
        val maxHops: Int = 10,
        val lat: Double,
        val lon: Double,
        val waterDepthCm: Int = 0,
        val batteryPct: Int = 100,
        val peopleCount: Int = 0,
        val wifiGroupCode: Int = 0,
        val wifiTcpPort: Int = DEFAULT_WIFI_TCP_PORT,
        val ackTargetMessageId: Long = 0L,
        val aux32: Long = 0L,
        val crc16: Int = 0,
    ) {
        val hasBulkWifi: Boolean get() = (flags and Flags.HAS_BULK_WIFI) != 0
        val isGateway: Boolean get() = (flags and Flags.IS_GATEWAY) != 0
        val needsMedical: Boolean get() = (flags and Flags.NEEDS_MEDICAL) != 0
        val ackRequested: Boolean get() = (flags and Flags.ACK_REQUESTED) != 0

        fun messageIdHex(): String = "0x%08x".format(messageId and 0xFFFFFFFFL)
    }

    data class BundleItem(
        val beacon: BeaconPacket,
        val beaconBytes: ByteArray,
        val kind: BundlePayloadKind,
        val payload: ByteArray,
        val publicKeyDer: ByteArray? = null,
        val signatureDer: ByteArray? = null,
        val signatureVerified: Boolean = false
    )

    fun crc16Ccitt(bytes: ByteArray, length: Int = bytes.size): Int {
        var crc = 0xFFFF
        for (i in 0 until length) {
            crc = crc xor ((bytes[i].toInt() and 0xFF) shl 8)
            repeat(8) {
                crc = if ((crc and 0x8000) != 0) {
                    ((crc shl 1) xor 0x1021) and 0xFFFF
                } else {
                    (crc shl 1) and 0xFFFF
                }
            }
        }
        return crc and 0xFFFF
    }

    fun crc32Iso(bytes: ByteArray): Long {
        val crc = CRC32()
        crc.update(bytes)
        return crc.value and 0xFFFFFFFFL
    }

    fun quantizeLat(lat: Double): Int {
        val clamped = lat.coerceIn(-90.0, 90.0)
        return ((clamped / 90.0) * MAX_INT24).roundToInt().coerceIn(-8388607, 8388607)
    }

    fun dequantizeLat(q: Int): Double = (q.toDouble() / MAX_INT24) * 90.0

    fun quantizeLon(lon: Double): Int {
        val clamped = lon.coerceIn(-180.0, 180.0)
        return ((clamped / 180.0) * MAX_INT24).roundToInt().coerceIn(-8388607, 8388607)
    }

    fun dequantizeLon(q: Int): Double = (q.toDouble() / MAX_INT24) * 180.0

    fun encodeBeacon(pkt: BeaconPacket): ByteArray {
        val out = ByteArray(BLE_PACKET_BYTES)
        val priority = pkt.priority.coerceIn(0, 15)
        val flags = pkt.flags and 0x0F
        val hopCount = pkt.hopCount.coerceIn(0, 15)
        val maxHops = pkt.maxHops.coerceIn(1, 15)
        val latQ = quantizeLat(pkt.lat)
        val lonQ = quantizeLon(pkt.lon)
        val depth = pkt.waterDepthCm.coerceIn(0, 65535)
        val batteryBucket = ((pkt.batteryPct.coerceIn(0, 100) / 100.0) * 15.0).roundToInt().coerceIn(0, 15)
        val people = pkt.peopleCount.coerceIn(0, 15)

        val aux32: Long = when {
            pkt.type == MessageType.GATEWAY_ACK -> pkt.ackTargetMessageId and 0xFFFFFFFFL
            (flags and Flags.HAS_BULK_WIFI) != 0 ->
                (((pkt.wifiGroupCode and 0xFFFF).toLong() shl 16) or
                    (pkt.wifiTcpPort and 0xFFFF).toLong()) and 0xFFFFFFFFL
            else -> pkt.aux32 and 0xFFFFFFFFL
        }

        out[0] = (((PROTOCOL_VERSION and 0x0F) shl 4) or (pkt.type.code and 0x0F)).toByte()
        out[1] = (((priority and 0x0F) shl 4) or flags).toByte()
        writeUInt32BE(out, 2, pkt.messageId)
        writeUInt16BE(out, 6, pkt.senderTag)
        out[8] = (((maxHops and 0x0F) shl 4) or (hopCount and 0x0F)).toByte()
        writeInt24BE(out, 9, latQ)
        writeInt24BE(out, 12, lonQ)
        writeUInt16BE(out, 15, depth)
        out[17] = (((batteryBucket and 0x0F) shl 4) or (people and 0x0F)).toByte()
        writeUInt32BE(out, 18, aux32)

        val crc = crc16Ccitt(out, 22)
        writeUInt16BE(out, 22, crc)
        return out
    }

    fun decodeBeacon(bytes: ByteArray): BeaconPacket {
        require(bytes.size == BLE_PACKET_BYTES) {
            "Expected $BLE_PACKET_BYTES-byte BLE beacon, got ${bytes.size}"
        }
        val expectedCrc = crc16Ccitt(bytes, 22)
        val actualCrc = readUInt16BE(bytes, 22)
        require(expectedCrc == actualCrc) {
            "CRC-16 mismatch: expected 0x%04x, got 0x%04x".format(expectedCrc, actualCrc)
        }

        val verAndType = bytes[0].toInt() and 0xFF
        val version = (verAndType ushr 4) and 0x0F
        require(version == PROTOCOL_VERSION) { "Unsupported protocol version: $version" }
        val type = MessageType.fromCode(verAndType and 0x0F)

        val flagsByte = bytes[1].toInt() and 0xFF
        val priority = (flagsByte ushr 4) and 0x0F
        val flags = flagsByte and 0x0F

        val messageId = readUInt32BE(bytes, 2)
        val senderTag = readUInt16BE(bytes, 6)
        val hopByte = bytes[8].toInt() and 0xFF
        val maxHops = (hopByte ushr 4) and 0x0F
        val hopCount = hopByte and 0x0F
        val lat = dequantizeLat(readInt24BE(bytes, 9))
        val lon = dequantizeLon(readInt24BE(bytes, 12))
        val waterDepthCm = readUInt16BE(bytes, 15)
        val batPeople = bytes[17].toInt() and 0xFF
        val batteryBucket = (batPeople ushr 4) and 0x0F
        val batteryPct = ((batteryBucket / 15.0) * 100.0).roundToInt()
        val peopleCount = batPeople and 0x0F
        val aux32 = readUInt32BE(bytes, 18)

        val hasBulk = (flags and Flags.HAS_BULK_WIFI) != 0
        return BeaconPacket(
            version = version,
            type = type,
            priority = priority,
            flags = flags,
            messageId = messageId,
            senderTag = senderTag,
            hopCount = hopCount,
            maxHops = maxHops,
            lat = lat,
            lon = lon,
            waterDepthCm = waterDepthCm,
            batteryPct = batteryPct,
            peopleCount = peopleCount,
            wifiGroupCode = if (hasBulk && type != MessageType.GATEWAY_ACK) ((aux32 ushr 16) and 0xFFFF).toInt() else 0,
            wifiTcpPort = if (hasBulk && type != MessageType.GATEWAY_ACK) (aux32 and 0xFFFF).toInt() else DEFAULT_WIFI_TCP_PORT,
            ackTargetMessageId = if (type == MessageType.GATEWAY_ACK) aux32 else 0L,
            aux32 = aux32,
            crc16 = actualCrc,
        )
    }

    fun withIncrementedHop(bytes: ByteArray, clearBulkFlag: Boolean = false): ByteArray? {
        val pkt = decodeBeacon(bytes)
        if (pkt.hopCount >= pkt.maxHops) return null
        val updatedFlags = if (clearBulkFlag) pkt.flags and Flags.HAS_BULK_WIFI.inv() else pkt.flags
        return encodeBeacon(
            pkt.copy(
                hopCount = pkt.hopCount + 1,
                flags = updatedFlags,
            )
        )
    }

    fun encodeWifiBundle(items: List<BundleItem>, identity: MeshCrypto.Identity? = null): ByteArray {
        val signedMode = identity != null || items.any { it.publicKeyDer != null && it.signatureDer != null }
        val bundleVersion = if (signedMode) BUNDLE_VERSION_SIGNED else BUNDLE_VERSION_LEGACY

        val prepared = items.map { item ->
            require(item.beaconBytes.size == BLE_PACKET_BYTES)
            if (!signedMode) {
                item
            } else {
                val pub = item.publicKeyDer ?: identity!!.publicKeyDer
                val sig = item.signatureDer ?: MeshCrypto.signBundleItem(
                    identity!!,
                    item.beaconBytes,
                    item.kind,
                    item.payload
                )
                item.copy(publicKeyDer = pub, signatureDer = sig, signatureVerified = true)
            }
        }

        val totalSize = 8 + prepared.sumOf { item ->
            if (signedMode) {
                24 + 1 + 2 + item.publicKeyDer!!.size + 2 + item.signatureDer!!.size + 4 + item.payload.size + 4
            } else {
                24 + 1 + 4 + item.payload.size + 4
            }
        }
        val buf = ByteBuffer.allocate(totalSize).order(ByteOrder.BIG_ENDIAN)
        buf.put('M'.code.toByte())
        buf.put('M'.code.toByte())
        buf.put('B'.code.toByte())
        buf.put('D'.code.toByte())
        buf.putShort(bundleVersion.toShort())
        buf.putShort(prepared.size.toShort())

        for (item in prepared) {
            buf.put(item.beaconBytes)
            buf.put(item.kind.code.toByte())
            if (signedMode) {
                val pub = item.publicKeyDer!!
                val sig = item.signatureDer!!
                buf.putShort(pub.size.toShort())
                buf.put(pub)
                buf.putShort(sig.size.toShort())
                buf.put(sig)
            }
            buf.putInt(item.payload.size)
            buf.put(item.payload)
            buf.putInt(crc32Iso(item.payload).toInt())
        }
        return buf.array()
    }

    fun decodeWifiBundle(bytes: ByteArray, requireSignature: Boolean = false): List<BundleItem> {
        require(bytes.size >= 8) { "Bundle shorter than 8 bytes" }
        require(
            bytes[0] == 'M'.code.toByte() &&
                bytes[1] == 'M'.code.toByte() &&
                bytes[2] == 'B'.code.toByte() &&
                bytes[3] == 'D'.code.toByte()
        ) { "Invalid MMBD bundle header" }

        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        buf.position(4)
        val version = buf.short.toInt() and 0xFFFF
        require(version == BUNDLE_VERSION_LEGACY || version == BUNDLE_VERSION_SIGNED) {
            "Unsupported bundle version: $version"
        }
        if (requireSignature) {
            require(version == BUNDLE_VERSION_SIGNED) { "Unsigned MMBD bundle rejected" }
        }
        val signedMode = version == BUNDLE_VERSION_SIGNED
        val count = buf.short.toInt() and 0xFFFF

        val items = ArrayList<BundleItem>(count)
        repeat(count) { idx ->
            require(buf.remaining() >= 25) { "Truncated bundle item $idx" }
            val headerBytes = ByteArray(BLE_PACKET_BYTES)
            buf.get(headerBytes)
            val beacon = decodeBeacon(headerBytes)
            val kind = BundlePayloadKind.fromCode(buf.get().toInt() and 0xFF)

            var pubKey: ByteArray? = null
            var sig: ByteArray? = null
            var sigVerified = false
            if (signedMode) {
                require(buf.remaining() >= 4) { "Truncated signature header at item $idx" }
                val pubLen = buf.short.toInt() and 0xFFFF
                require(pubLen in 1..4096 && buf.remaining() >= pubLen + 2) {
                    "Invalid public key length $pubLen at item $idx"
                }
                pubKey = ByteArray(pubLen)
                buf.get(pubKey)
                val sigLen = buf.short.toInt() and 0xFFFF
                require(sigLen in 1..4096 && buf.remaining() >= sigLen + 4) {
                    "Invalid signature length $sigLen at item $idx"
                }
                sig = ByteArray(sigLen)
                buf.get(sig)
            }

            require(buf.remaining() >= 4) { "Truncated length at item $idx" }
            val len = buf.int
            require(len >= 0 && buf.remaining() >= len + 4) { "Invalid payload length $len at item $idx" }
            val payload = ByteArray(len)
            buf.get(payload)
            val expectedCrc32 = buf.int.toLong() and 0xFFFFFFFFL
            val actualCrc32 = crc32Iso(payload)
            require(expectedCrc32 == actualCrc32) {
                "CRC-32 mismatch at bundle item $idx: expected 0x%08x got 0x%08x".format(expectedCrc32, actualCrc32)
            }

            if (signedMode) {
                val check = MeshCrypto.verifyBundleItemSignature(
                    beaconBytes = headerBytes,
                    kind = kind,
                    payload = payload,
                    publicKeyDer = pubKey,
                    signatureDer = sig
                )
                require(check.valid) {
                    "ECDSA signature verification failed at item $idx: ${check.reason}"
                }
                sigVerified = true
            }

            items.add(
                BundleItem(
                    beacon = beacon,
                    beaconBytes = headerBytes,
                    kind = kind,
                    payload = payload,
                    publicKeyDer = pubKey,
                    signatureDer = sig,
                    signatureVerified = sigVerified
                )
            )
        }
        return items
    }

    fun toHex(bytes: ByteArray): String =
        bytes.joinToString(separator = "") { "%02x".format(it.toInt() and 0xFF) }

    fun fromHex(hex: String): ByteArray {
        require(hex.length % 2 == 0) { "Hex string must have even length" }
        return ByteArray(hex.length / 2) { i ->
            hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    private fun writeUInt16BE(out: ByteArray, offset: Int, value: Int) {
        out[offset] = ((value ushr 8) and 0xFF).toByte()
        out[offset + 1] = (value and 0xFF).toByte()
    }

    private fun readUInt16BE(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 8) or (bytes[offset + 1].toInt() and 0xFF)

    private fun writeUInt32BE(out: ByteArray, offset: Int, value: Long) {
        out[offset] = ((value ushr 24) and 0xFF).toByte()
        out[offset + 1] = ((value ushr 16) and 0xFF).toByte()
        out[offset + 2] = ((value ushr 8) and 0xFF).toByte()
        out[offset + 3] = (value and 0xFF).toByte()
    }

    private fun readUInt32BE(bytes: ByteArray, offset: Int): Long =
        ((bytes[offset].toLong() and 0xFF) shl 24) or
            ((bytes[offset + 1].toLong() and 0xFF) shl 16) or
            ((bytes[offset + 2].toLong() and 0xFF) shl 8) or
            (bytes[offset + 3].toLong() and 0xFF)

    private fun writeInt24BE(out: ByteArray, offset: Int, value: Int) {
        val v = value and 0xFFFFFF
        out[offset] = ((v ushr 16) and 0xFF).toByte()
        out[offset + 1] = ((v ushr 8) and 0xFF).toByte()
        out[offset + 2] = (v and 0xFF).toByte()
    }

    private fun readInt24BE(bytes: ByteArray, offset: Int): Int {
        var raw = ((bytes[offset].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            (bytes[offset + 2].toInt() and 0xFF)
        if ((raw and 0x800000) != 0) {
            raw = raw or -0x1000000
        }
        return raw
    }
}
