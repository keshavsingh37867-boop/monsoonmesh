package com.monsoonmesh.protocol

import com.monsoonmesh.protocol.PacketCodec.Flags
import com.monsoonmesh.protocol.PacketCodec.MessageType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MeshRouterTest {

    @Test
    fun `router prioritizes SOS over Flood and Heartbeat and suppresses duplicates`() {
        val router = MeshRouter(localIdentity = MeshCrypto.generateSoftwareIdentity())
        val policy = PowerPolicyEngine.evaluate(85, hasActiveLocalSos = false, hasCriticalQueue = false)

        val hb = PacketCodec.encodeBeacon(
            PacketCodec.BeaconPacket(
                type = MessageType.HEARTBEAT,
                messageId = 0x00000001L,
                senderTag = 0x2001,
                lat = 19.07,
                lon = 72.87
            )
        )
        val flood = PacketCodec.encodeBeacon(
            PacketCodec.BeaconPacket(
                type = MessageType.FLOOD_ALERT,
                messageId = 0x00000002L,
                senderTag = 0x2002,
                lat = 19.07,
                lon = 72.87,
                waterDepthCm = 140
            )
        )
        val sos = PacketCodec.encodeBeacon(
            PacketCodec.BeaconPacket(
                type = MessageType.SOS_CRITICAL,
                flags = Flags.HAS_BULK_WIFI or Flags.ACK_REQUESTED,
                messageId = 0x00000003L,
                senderTag = 0x2003,
                lat = 19.07,
                lon = 72.87,
                wifiGroupCode = 0x4D22
            )
        )

        assertTrue(router.onBleBeaconReceived(hb, policy).accepted)
        assertTrue(router.onBleBeaconReceived(flood, policy).accepted)
        val sosDecision = router.onBleBeaconReceived(sos, policy)
        assertTrue(sosDecision.accepted)
        assertTrue(sosDecision.shouldTriggerWifiDirectPull)
        assertEquals(0x4D22, sosDecision.wifiGroupCode)

        // Duplicate BLE frame for same SOS without bulk payload change is suppressed,
        // while missing bulk pull retry stays enabled until Wi-Fi Direct completes.
        val topOutgoing = router.selectOutgoingBeacons(3)
        assertEquals(MessageType.SOS_CRITICAL, topOutgoing[0].beacon.type)
        assertEquals(MessageType.FLOOD_ALERT, topOutgoing[1].beacon.type)
        assertEquals(MessageType.HEARTBEAT, topOutgoing[2].beacon.type)

        val dupHb = router.onBleBeaconReceived(hb, policy)
        assertFalse(dupHb.accepted)
        assertTrue(dupHb.suppressedByCache)
    }

    @Test
    fun `gateway ACK clears local active SOS and prevents further forwarding`() {
        val identity = MeshCrypto.generateSoftwareIdentity()
        val router = MeshRouter(localIdentity = identity)
        val localSos = router.originateAlert(
            type = MessageType.SOS_CRITICAL,
            lat = 19.08,
            lon = 72.88,
            waterDepthCm = 195,
            peopleCount = 3,
            batteryPct = 40,
            bulkPayloadBytes = "Rooftop rescue needed".toByteArray(Charsets.UTF_8),
            messageId = 0xAAAABBBBL
        )
        assertTrue(router.hasActiveLocalSos())
        val exported = router.exportBulkBundleBytes()!!
        val receiverRouter = MeshRouter()
        val ingestResult = receiverRouter.onWifiBundleReceived(exported, requireSignature = true)
        assertEquals(1, ingestResult.verifiedCount)
        assertEquals(null, ingestResult.rejectedReason)

        val ackBytes = PacketCodec.encodeBeacon(
            PacketCodec.BeaconPacket(
                type = MessageType.GATEWAY_ACK,
                flags = Flags.IS_GATEWAY,
                messageId = 0xCCCCDDDDL,
                senderTag = 0x9999,
                lat = 19.09,
                lon = 72.89,
                ackTargetMessageId = localSos.beacon.messageId
            )
        )
        val policy = PowerPolicyEngine.evaluate(40, hasActiveLocalSos = true, hasCriticalQueue = true)
        val decision = router.onBleBeaconReceived(ackBytes, policy)
        assertTrue(decision.accepted)
        assertTrue(decision.clearedLocalSosByAck)
        assertFalse(router.hasActiveLocalSos())
    }
}
