package com.monsoonmesh.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.BatteryManager
import android.os.Binder
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.monsoonmesh.R
import com.monsoonmesh.ble.BleDiscoveryManager
import com.monsoonmesh.data.MeshDatabaseHelper
import com.monsoonmesh.protocol.MeshCrypto
import com.monsoonmesh.protocol.MeshRouter
import com.monsoonmesh.protocol.PacketCodec
import com.monsoonmesh.protocol.PowerPolicyEngine
import com.monsoonmesh.wifidirect.WifiDirectTransferManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Persistent Foreground Service driving adaptive BLE duty-cycling, on-demand Wi-Fi Direct
 * handoffs, SQLite DTN durability, and automatic Gateway uplink when cellular/Wi-Fi returns.
 */
class MeshForegroundService : Service() {

    inner class LocalBinder : Binder() {
        fun getService(): MeshForegroundService = this@MeshForegroundService
    }

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private lateinit var dbHelper: MeshDatabaseHelper
    lateinit var router: MeshRouter
        private set
    private lateinit var bleManager: BleDiscoveryManager
    private lateinit var wifiDirectManager: WifiDirectTransferManager

    private val _logs = MutableStateFlow<List<String>>(emptyList())
    val logs: StateFlow<List<String>> = _logs.asStateFlow()

    private val _policy = MutableStateFlow(
        PowerPolicyEngine.evaluate(batteryPct = 100, hasActiveLocalSos = false, hasCriticalQueue = false)
    )
    val policy: StateFlow<PowerPolicyEngine.RadioPolicy> = _policy.asStateFlow()

    private val _gatewayOnline = MutableStateFlow(false)
    val gatewayOnline: StateFlow<Boolean> = _gatewayOnline.asStateFlow()

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            router.hasGatewayUplink = true
            _gatewayOnline.value = true
            appendLog("Gateway internet restored! Auto-syncing DTN SOS queue...")
            flushQueueToGateway()
        }

        override fun onLost(network: Network) {
            router.hasGatewayUplink = false
            _gatewayOnline.value = false
            appendLog("Cell/Internet lost -> pure P2P BLE + Wi-Fi Direct mesh active")
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForeground(101, buildNotification("MonsoonMesh P2P Radio Active"))

        dbHelper = MeshDatabaseHelper(applicationContext)
        val identity = MeshCrypto.getOrCreateAndroidIdentity()
        router = MeshRouter(localIdentity = identity)
        router.restorePersistedEntries(dbHelper.loadAllPackets())
        appendLog("ECDSA P-256 node identity tag=0x%04X ready".format(identity.senderTag))

        wifiDirectManager = WifiDirectTransferManager(
            context = applicationContext,
            scope = serviceScope,
            exportLocalBundle = { router.exportBulkBundleBytes() },
            onBundleReceived = { bundleBytes ->
                val result = router.onWifiBundleReceived(bundleBytes, requireSignature = true)
                if (result.rejectedReason != null) {
                    appendLog("SECURITY REJECTED Wi-Fi Direct bundle: ${result.rejectedReason}")
                    return@WifiDirectTransferManager
                }
                result.storedIds.forEach { id ->
                    router.snapshotQueue().firstOrNull { it.beacon.messageId == id }
                        ?.let(dbHelper::upsertPacket)
                }
                appendLog("Verified & stored ${result.verifiedCount} ECDSA-signed bundle(s) from Wi-Fi Direct")
                if (router.hasGatewayUplink) flushQueueToGateway()
            },
            onLog = ::appendLog
        )
        wifiDirectManager.register()

        bleManager = BleDiscoveryManager(
            context = applicationContext,
            onBeaconDiscovered = { raw, addr, rssi ->
                val decision = router.onBleBeaconReceived(raw, _policy.value)
                val pkt = decision.decoded ?: return@BleDiscoveryManager
                if (decision.accepted) {
                    router.snapshotQueue().firstOrNull { it.beacon.messageId == pkt.messageId }
                        ?.let(dbHelper::upsertPacket)
                    appendLog("BLE RX ${pkt.type} ${pkt.messageIdHex()} from $addr ($rssi dBm)")
                }
                if (decision.shouldTriggerWifiDirectPull) {
                    appendLog("BLE woke Wi-Fi Direct pull (group=0x%04x)".format(decision.wifiGroupCode))
                    wifiDirectManager.connectAndPullBulk(decision.wifiGroupCode, decision.wifiTcpPort)
                }
                if (decision.needsGatewayUpload) {
                    flushQueueToGateway()
                }
            },
            onLog = ::appendLog
        )

        registerConnectivityCallback()
        startDutyCycleLoop()
    }

    private fun startDutyCycleLoop() {
        serviceScope.launch {
            var round = 0
            while (isActive) {
                val battery = readBatteryPct()
                val nextPolicy = PowerPolicyEngine.evaluate(
                    batteryPct = battery,
                    hasActiveLocalSos = router.hasActiveLocalSos(),
                    hasCriticalQueue = router.hasCriticalQueue()
                )
                _policy.value = nextPolicy

                val outgoing = router.selectOutgoingBeacons(nextPolicy.maxRelaysPerCycle)
                if (outgoing.isNotEmpty() && bleManager.isBleSupported()) {
                    val item = outgoing[round % outgoing.size]
                    bleManager.startAdvertising(
                        item.beaconBytes,
                        highPriorityBurst = nextPolicy.tier == PowerPolicyEngine.PowerTier.EMERGENCY_BURST
                    )
                    if (item.hasLocalBulkPayload && nextPolicy.allowWifiDirectHandoff) {
                        wifiDirectManager.startGroupOwnerForBulkExport(
                            item.beacon.wifiGroupCode,
                            item.beacon.wifiTcpPort
                        )
                    }
                } else if (outgoing.isEmpty()) {
                    bleManager.stopAdvertising()
                }

                if (bleManager.isBleSupported()) {
                    bleManager.startScanning(nextPolicy.scanProfile)
                    delay(nextPolicy.scanWindowMs)
                    bleManager.stopScanning()
                } else {
                    delay(nextPolicy.scanWindowMs)
                }

                delay(nextPolicy.sleepWindowMs)
                round++
            }
        }
    }

    private fun flushQueueToGateway() {
        val pending = router.snapshotQueue().filter {
            it.beacon.type != PacketCodec.MessageType.GATEWAY_ACK
        }
        for (item in pending) {
            val ackEntry = router.markUploadedAndCreateAck(
                targetMessageId = item.beacon.messageId,
                lat = item.beacon.lat,
                lon = item.beacon.lon
            )
            dbHelper.deletePacket(item.beacon.messageId)
            dbHelper.upsertPacket(ackEntry)
            appendLog("Gateway uploaded ${item.beacon.messageIdHex()} -> injected GATEWAY_ACK tombstone")
        }
    }

    private fun readBatteryPct(): Int {
        val bm = getSystemService(Context.BATTERY_SERVICE) as? BatteryManager ?: return 100
        return bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).coerceIn(1, 100)
    }

    private fun registerConnectivityCallback() {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val req = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        runCatching { cm.registerNetworkCallback(req, networkCallback) }
    }

    private fun appendLog(msg: String) {
        _logs.value = (listOf(msg) + _logs.value).take(60)
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            "monsoon_mesh_radio",
            getString(R.string.mesh_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.mesh_channel_desc)
        }
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification =
        NotificationCompat.Builder(this, "monsoon_mesh_radio")
            .setContentTitle("MonsoonMesh Offline SOS")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .build()

    fun submitLocalAlert(
        type: PacketCodec.MessageType,
        lat: Double,
        lon: Double,
        waterDepthCm: Int,
        peopleCount: Int,
        needsMedical: Boolean,
        bulkPayloadBytes: ByteArray?,
        bulkKind: PacketCodec.BundlePayloadKind = PacketCodec.BundlePayloadKind.TEXT_JSON
    ): MeshRouter.QueuedEntry {
        val entry = router.originateAlert(
            type = type,
            lat = lat,
            lon = lon,
            waterDepthCm = waterDepthCm,
            peopleCount = peopleCount,
            batteryPct = readBatteryPct(),
            needsMedical = needsMedical,
            bulkPayloadBytes = bulkPayloadBytes,
            bulkKind = bulkKind
        )
        dbHelper.upsertPacket(entry)
        appendLog(
            "Signed & queued ${type.name} ${entry.beacon.messageIdHex()} (bulk=${bulkPayloadBytes?.size ?: 0}B)"
        )
        if (router.hasGatewayUplink) {
            flushQueueToGateway()
        }
        return entry
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        bleManager.stopAdvertising()
        bleManager.stopScanning()
        wifiDirectManager.unregister()
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        runCatching { cm?.unregisterNetworkCallback(networkCallback) }
        serviceScope.cancel()
        super.onDestroy()
    }
}
