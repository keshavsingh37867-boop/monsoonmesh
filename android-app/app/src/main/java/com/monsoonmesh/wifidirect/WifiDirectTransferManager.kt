package com.monsoonmesh.wifidirect

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WpsInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Looper
import com.monsoonmesh.protocol.PacketCodec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * On-demand Wi-Fi Direct Group + TCP MMBD Bundle Transfer Manager.
 * Wakes up ONLY when a BLE beacon signals `HAS_BULK_WIFI`, performs fast Android 10+
 * passphrase-based join (no WPS prompts) or peer discovery fallback, syncs the bulk
 * bundle over TCP port 8988, and tears down the Wi-Fi Direct group immediately afterward.
 */
class WifiDirectTransferManager(
    private val context: Context,
    private val scope: CoroutineScope,
    private val exportLocalBundle: () -> ByteArray?,
    private val onBundleReceived: (ByteArray) -> Unit,
    private val onLog: (String) -> Unit
) {
    private val manager: WifiP2pManager? =
        context.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
    private val channel: WifiP2pManager.Channel? =
        manager?.initialize(context, Looper.getMainLooper(), null)

    private var receiverRegistered = false
    private var pendingFallbackConnect = false
    private var serverJob: Job? = null
    private var serverSocket: ServerSocket? = null

    private val p2pReceiver = object : BroadcastReceiver() {
        @SuppressLint("MissingPermission")
        override fun onReceive(ctx: Context, intent: Intent) {
            val m = manager ?: return
            val c = channel ?: return
            when (intent.action) {
                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                    m.requestConnectionInfo(c) { info -> handleConnectionInfo(info) }
                }
                WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> {
                    if (!pendingFallbackConnect) return
                    m.requestPeers(c) { peers ->
                        val target = peers.deviceList.firstOrNull() ?: return@requestPeers
                        pendingFallbackConnect = false
                        val cfg = WifiP2pConfig().apply {
                            deviceAddress = target.deviceAddress
                            wps.setup = WpsInfo.PBC
                        }
                        try {
                            m.connect(c, cfg, null)
                        } catch (_: SecurityException) {
                        }
                    }
                }
            }
        }
    }

    fun register() {
        if (receiverRegistered || manager == null) return
        val filter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(p2pReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            context.registerReceiver(p2pReceiver, filter)
        }
        receiverRegistered = true
    }

    fun unregister() {
        if (receiverRegistered) {
            runCatching { context.unregisterReceiver(p2pReceiver) }
            receiverRegistered = false
        }
        teardownGroup()
    }

    /**
     * Spin up a transient Group Owner + TCP server when local node holds bulk SOS media.
     */
    @SuppressLint("MissingPermission")
    fun startGroupOwnerForBulkExport(groupCode: Int, tcpPort: Int = PacketCodec.DEFAULT_WIFI_TCP_PORT) {
        val m = manager ?: return
        val c = channel ?: return
        startTcpServer(tcpPort)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val ssid = "DIRECT-MM-%04X".format(groupCode and 0xFFFF)
            val pass = "MM%04X99".format(groupCode and 0xFFFF)
            val config = WifiP2pConfig.Builder()
                .setNetworkName(ssid)
                .setPassphrase(pass)
                .build()
            try {
                m.createGroup(c, config, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        onLog("Wi-Fi Direct GO ready ($ssid:$tcpPort)")
                    }

                    override fun onFailure(reason: Int) {
                        onLog("Wi-Fi Direct GO createGroup failed: reason=$reason")
                    }
                })
            } catch (sec: SecurityException) {
                onLog("Wi-Fi Direct GO missing permission: ${sec.message}")
            }
        } else {
            try {
                m.createGroup(c, null)
            } catch (_: SecurityException) {
            }
        }
    }

    /**
     * Triggered by BLE beacon carrying `HAS_BULK_WIFI`: join the peer's transient Wi-Fi Direct group.
     */
    @SuppressLint("MissingPermission")
    fun connectAndPullBulk(groupCode: Int, tcpPort: Int = PacketCodec.DEFAULT_WIFI_TCP_PORT) {
        val m = manager ?: return
        val c = channel ?: return

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && groupCode != 0) {
            val ssid = "DIRECT-MM-%04X".format(groupCode and 0xFFFF)
            val pass = "MM%04X99".format(groupCode and 0xFFFF)
            val config = WifiP2pConfig.Builder()
                .setNetworkName(ssid)
                .setPassphrase(pass)
                .build()
            try {
                m.connect(c, config, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        onLog("Wi-Fi Direct fast-join initiated ($ssid)")
                    }

                    override fun onFailure(reason: Int) {
                        onLog("Wi-Fi Direct fast-join failed (reason=$reason), falling back to peer discovery")
                        discoverAndConnectFallback()
                    }
                })
                return
            } catch (sec: SecurityException) {
                onLog("Wi-Fi Direct connect permission error: ${sec.message}")
            }
        }
        discoverAndConnectFallback()
    }

    @SuppressLint("MissingPermission")
    private fun discoverAndConnectFallback() {
        val m = manager ?: return
        val c = channel ?: return
        pendingFallbackConnect = true
        try {
            m.discoverPeers(c, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    onLog("Wi-Fi Direct peer discovery started")
                }

                override fun onFailure(reason: Int) {
                    pendingFallbackConnect = false
                    onLog("Wi-Fi Direct peer discovery failed: reason=$reason")
                }
            })
        } catch (_: SecurityException) {
            pendingFallbackConnect = false
        }
    }

    private fun handleConnectionInfo(info: WifiP2pInfo?) {
        if (info == null || !info.groupFormed) return
        if (info.isGroupOwner) {
            startTcpServer(PacketCodec.DEFAULT_WIFI_TCP_PORT)
        } else {
            val goAddress = info.groupOwnerAddress?.hostAddress ?: return
            scope.launch(Dispatchers.IO) {
                pullBundleOverTcp(goAddress, PacketCodec.DEFAULT_WIFI_TCP_PORT)
                teardownGroup()
            }
        }
    }

    private fun startTcpServer(port: Int) {
        if (serverJob?.isActive == true) return
        serverJob = scope.launch(Dispatchers.IO) {
            try {
                val ss = ServerSocket(port)
                serverSocket = ss
                ss.soTimeout = 20_000
                val client = ss.accept()
                client.use { sock ->
                    val data = exportLocalBundle() ?: ByteArray(0)
                    val out = DataOutputStream(sock.getOutputStream())
                    out.writeInt(data.size)
                    if (data.isNotEmpty()) out.write(data)
                    out.flush()
                    onLog("Wi-Fi Direct sent ${data.size} bytes to peer; tearing down group")
                }
            } catch (e: Exception) {
                onLog("Wi-Fi Direct TCP server ended: ${e.message}")
            } finally {
                teardownGroup()
            }
        }
    }

    private fun pullBundleOverTcp(host: String, port: Int) {
        try {
            Socket().use { sock ->
                sock.connect(InetSocketAddress(host, port), 5000)
                val input = DataInputStream(sock.getInputStream())
                val len = input.readInt()
                if (len in 1..(16 * 1024 * 1024)) {
                    val bytes = ByteArray(len)
                    input.readFully(bytes)
                    onBundleReceived(bytes)
                    onLog("Wi-Fi Direct received $len bytes from Group Owner")
                }
            }
        } catch (e: Exception) {
            onLog("Wi-Fi Direct TCP client error: ${e.message}")
        }
    }

    @SuppressLint("MissingPermission")
    fun teardownGroup() {
        runCatching { serverSocket?.close() }
        serverSocket = null
        serverJob?.cancel()
        serverJob = null

        val m = manager ?: return
        val c = channel ?: return
        try {
            m.removeGroup(c, null)
        } catch (_: SecurityException) {
        }
    }
}
