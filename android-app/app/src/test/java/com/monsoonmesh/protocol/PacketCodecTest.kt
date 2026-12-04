package com.monsoonmesh.protocol

import com.monsoonmesh.protocol.PacketCodec.BeaconPacket
import com.monsoonmesh.protocol.PacketCodec.BundleItem
import com.monsoonmesh.protocol.PacketCodec.BundlePayloadKind
import com.monsoonmesh.protocol.PacketCodec.Flags
import com.monsoonmesh.protocol.PacketCodec.MessageType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class PacketCodecTest {

    @Test
    fun `wire vectors match cross-platform hex frames byte-for-byte`() {
        val sos = PacketCodec.encodeBeacon(
            BeaconPacket(
                type = MessageType.SOS_CRITICAL,
                priority = 15,
                flags = Flags.HAS_BULK_WIFI or Flags.NEEDS_MEDICAL or Flags.ACK_REQUESTED,
                messageId = 0xDEADBEEFL,
                senderTag = 0xA104,
                hopCount = 1,
                maxHops = 10,
                lat = 19.0760,
                lon = 72.8777,
                waterDepthCm = 185,
                batteryPct = 27,
                peopleCount = 4,
                wifiGroupCode = 0x4D31,
                wifiTcpPort = 8988
            )
        )
        assertEquals(24, sos.size)
        assertEquals("10fddeadbeefa104a11b215c33d2fb00b9444d31231c8405", PacketCodec.toHex(sos))

        val decodedSos = PacketCodec.decodeBeacon(sos)
        assertEquals(MessageType.SOS_CRITICAL, decodedSos.type)
        assertEquals(0xDEADBEEFL, decodedSos.messageId)
        assertEquals(0x4D31, decodedSos.wifiGroupCode)
        assertEquals(8988, decodedSos.wifiTcpPort)
        assertTrue(abs(decodedSos.lat - 19.0760) < 0.0001)
        assertTrue(abs(decodedSos.lon - 72.8777) < 0.0001)

        val negFlood = PacketCodec.encodeBeacon(
            BeaconPacket(
                type = MessageType.FLOOD_ALERT,
                priority = 9,
                flags = Flags.ACK_REQUESTED,
                messageId = 0x12345678L,
                senderTag = 0x0B7C,
                hopCount = 0,
                maxHops = 8,
                lat = -23.5505,
                lon = -46.6333,
                waterDepthCm = 240,
                batteryPct = 80,
                peopleCount = 0
            )
        )
        assertEquals("1298123456780b7c80de8187ded6ab00f0c000000000fdb8", PacketCodec.toHex(negFlood))
        val decodedNeg = PacketCodec.decodeBeacon(negFlood)
        assertTrue(abs(decodedNeg.lat - (-23.5505)) < 0.0001)
        assertTrue(abs(decodedNeg.lon - (-46.6333)) < 0.0001)

        val ack = PacketCodec.encodeBeacon(
            BeaconPacket(
                type = MessageType.GATEWAY_ACK,
                priority = 8,
                flags = Flags.IS_GATEWAY,
                messageId = 0xCAFE0001L,
                senderTag = 0x9001,
                hopCount = 2,
                maxHops = 12,
                lat = 13.0827,
                lon = 80.2707,
                waterDepthCm = 0,
                batteryPct = 100,
                peopleCount = 0,
                ackTargetMessageId = 0xDEADBEEFL
            )
        )
        assertEquals("1482cafe00019001c2129b443914d50000f0deadbeefa921", PacketCodec.toHex(ack))
        assertEquals(0xDEADBEEFL, PacketCodec.decodeBeacon(ack).ackTargetMessageId)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `corrupted crc throws IllegalArgumentException`() {
        val raw = PacketCodec.fromHex("10fddeadbeefa104a11b215c33d2fb00b9444d31231c8405")
        raw[8] = (raw[8].toInt() xor 0x01).toByte()
        PacketCodec.decodeBeacon(raw)
    }

    @Test
    fun `hop increment stops at maxHops and Wi-Fi bundle verifies CRC32`() {
        val raw = PacketCodec.encodeBeacon(
            BeaconPacket(
                type = MessageType.MEDICAL_URGENT,
                flags = Flags.HAS_BULK_WIFI,
                messageId = 0x01020304L,
                senderTag = 0x1111,
                hopCount = 2,
                maxHops = 3,
                lat = 19.07,
                lon = 72.87
            )
        )
        val hop3 = PacketCodec.withIncrementedHop(raw)!!
        assertEquals(3, PacketCodec.decodeBeacon(hop3).hopCount)
        assertNull(PacketCodec.withIncrementedHop(hop3))

        val payload = "Water level 190cm at bridge".toByteArray(Charsets.UTF_8)
        val bundle = PacketCodec.encodeWifiBundle(
            listOf(BundleItem(PacketCodec.decodeBeacon(raw), raw, BundlePayloadKind.TEXT_JSON, payload))
        )
        val decodedItems = PacketCodec.decodeWifiBundle(bundle)
        assertEquals(1, decodedItems.size)
        assertEquals("Water level 190cm at bridge", String(decodedItems.first().payload, Charsets.UTF_8))
    }

    @Test
    fun `ECDSA P256 signed MMBD v2 bundle survives multi-hop and rejects spoofing`() {
        val alice = MeshCrypto.generateSoftwareIdentity()
        val attacker = MeshCrypto.generateSoftwareIdentity()
        val beacon0 = PacketCodec.encodeBeacon(
            BeaconPacket(
                type = MessageType.SOS_CRITICAL,
                flags = Flags.HAS_BULK_WIFI or Flags.ACK_REQUESTED,
                messageId = 0x778899AAL,
                senderTag = alice.senderTag,
                hopCount = 0,
                maxHops = 10,
                lat = 19.076,
                lon = 72.8777,
                waterDepthCm = 190,
                peopleCount = 4
            )
        )
        val payload = "Compressed flood photo bytes".toByteArray(Charsets.UTF_8)
        val signedBundle = PacketCodec.encodeWifiBundle(
            listOf(BundleItem(PacketCodec.decodeBeacon(beacon0), beacon0, BundlePayloadKind.FLOOD_PHOTO_WEBP, payload)),
            alice
        )
        val verified = PacketCodec.decodeWifiBundle(signedBundle, requireSignature = true)
        assertEquals(1, verified.size)
        assertTrue(verified.first().signatureVerified)

        // Mutate hop count (0 -> 1) and verify signature still holds
        val beacon1 = PacketCodec.withIncrementedHop(beacon0, clearBulkFlag = true)!!
        val hoppedBundle = PacketCodec.encodeWifiBundle(
            listOf(
                BundleItem(
                    beacon = PacketCodec.decodeBeacon(beacon1),
                    beaconBytes = beacon1,
                    kind = BundlePayloadKind.FLOOD_PHOTO_WEBP,
                    payload = payload,
                    publicKeyDer = verified.first().publicKeyDer,
                    signatureDer = verified.first().signatureDer
                )
            )
        )
        val verifiedHop = PacketCodec.decodeWifiBundle(hoppedBundle, requireSignature = true)
        assertEquals(1, verifiedHop.first().beacon.hopCount)
        assertTrue(verifiedHop.first().signatureVerified)

        // Spoofed senderTag signed with attacker's key must fail verification
        val spoofed = PacketCodec.encodeWifiBundle(
            listOf(BundleItem(PacketCodec.decodeBeacon(beacon0), beacon0, BundlePayloadKind.FLOOD_PHOTO_WEBP, payload)),
            attacker
        )
        val thrown = runCatching { PacketCodec.decodeWifiBundle(spoofed, requireSignature = true) }.exceptionOrNull()
        assertTrue(thrown is IllegalArgumentException)
    }
}
