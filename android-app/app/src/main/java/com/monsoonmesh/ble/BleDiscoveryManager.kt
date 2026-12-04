package com.monsoonmesh.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.AdvertisingSet
import android.bluetooth.le.AdvertisingSetCallback
import android.bluetooth.le.AdvertisingSetParameters
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.ParcelUuid
import com.monsoonmesh.protocol.PacketCodec
import com.monsoonmesh.protocol.PowerPolicyEngine.BleScanProfile
import java.util.UUID

/**
 * Zero-connect BLE Discovery & Advertising engine.
 * Broadcasts 24-byte MonsoonMesh frames inside Service Data (0xFD7A) using BLE 5.0
 * AdvertisingSet when supported, with automatic legacy AdvertiseSettings fallback.
 */
class BleDiscoveryManager(
    private val context: Context,
    private val onBeaconDiscovered: (rawBytes: ByteArray, peerAddress: String, rssi: Int) -> Unit,
    private val onLog: (String) -> Unit
) {
    companion object {
        val SERVICE_PARCEL_UUID: ParcelUuid =
            ParcelUuid(UUID.fromString("0000FD7A-0000-1000-8000-00805F9B34FB"))
    }

    private val bluetoothManager: BluetoothManager? =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val adapter: BluetoothAdapter?
        get() = bluetoothManager?.adapter
    private val advertiser: BluetoothLeAdvertiser?
        get() = adapter?.bluetoothLeAdvertiser
    private val scanner: BluetoothLeScanner?
        get() = adapter?.bluetoothLeScanner

    private var activeScanCallback: ScanCallback? = null
    private var legacyAdvertiseCallback: AdvertiseCallback? = null
    private var activeAdvertisingSet: AdvertisingSet? = null
    private var activeAdvertisingSetCallback: AdvertisingSetCallback? = null

    fun isBleSupported(): Boolean =
        adapter?.isEnabled == true && advertiser != null && scanner != null

    @SuppressLint("MissingPermission")
    fun startAdvertising(beaconBytes: ByteArray, highPriorityBurst: Boolean) {
        val adv = advertiser ?: return
        stopAdvertising()

        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addServiceUuid(SERVICE_PARCEL_UUID)
            .addServiceData(SERVICE_PARCEL_UUID, beaconBytes)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && adapter?.isLeExtendedAdvertisingSupported == true) {
            val params = AdvertisingSetParameters.Builder()
                .setLegacyMode(true) // Keep 31-byte legacy PDU compatibility for older monsoon phones
                .setConnectable(false)
                .setInterval(
                    if (highPriorityBurst) AdvertisingSetParameters.INTERVAL_LOW
                    else AdvertisingSetParameters.INTERVAL_MEDIUM
                )
                .setTxPowerLevel(AdvertisingSetParameters.TX_POWER_HIGH)
                .build()

            val cb = object : AdvertisingSetCallback() {
                override fun onAdvertisingSetStarted(
                    advertisingSet: AdvertisingSet?,
                    txPower: Int,
                    status: Int
                ) {
                    if (status == ADVERTISE_SUCCESS) {
                        activeAdvertisingSet = advertisingSet
                        onLog("BLE 5.0 advertising active (${PacketCodec.toHex(beaconBytes).take(12)}...)")
                    } else {
                        onLog("BLE advertising set error status=$status")
                    }
                }
            }
            activeAdvertisingSetCallback = cb
            try {
                adv.startAdvertisingSet(params, data, null, null, null, cb)
            } catch (sec: SecurityException) {
                onLog("BLE advertise missing permission: ${sec.message}")
            }
            return
        }

        val legacySettings = AdvertiseSettings.Builder()
            .setAdvertiseMode(
                if (highPriorityBurst) AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY
                else AdvertiseSettings.ADVERTISE_MODE_BALANCED
            )
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(false)
            .build()

        val legacyCb = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
                onLog("BLE legacy advertising active")
            }

            override fun onStartFailure(errorCode: Int) {
                onLog("BLE legacy advertising failed: code=$errorCode")
            }
        }
        legacyAdvertiseCallback = legacyCb
        try {
            adv.startAdvertising(legacySettings, data, legacyCb)
        } catch (sec: SecurityException) {
            onLog("BLE advertise missing permission: ${sec.message}")
        }
    }

    @SuppressLint("MissingPermission")
    fun stopAdvertising() {
        val adv = advertiser ?: return
        try {
            activeAdvertisingSetCallback?.let { adv.stopAdvertisingSet(it) }
            legacyAdvertiseCallback?.let { adv.stopAdvertising(it) }
        } catch (_: SecurityException) {
        } finally {
            activeAdvertisingSet = null
            activeAdvertisingSetCallback = null
            legacyAdvertiseCallback = null
        }
    }

    @SuppressLint("MissingPermission")
    fun startScanning(profile: BleScanProfile) {
        val bleScanner = scanner ?: return
        stopScanning()

        val filter = ScanFilter.Builder()
            .setServiceUuid(SERVICE_PARCEL_UUID)
            .build()

        val scanMode = when (profile) {
            BleScanProfile.LOW_LATENCY -> ScanSettings.SCAN_MODE_LOW_LATENCY
            BleScanProfile.BALANCED -> ScanSettings.SCAN_MODE_BALANCED
            BleScanProfile.LOW_POWER -> ScanSettings.SCAN_MODE_LOW_POWER
        }

        val settings = ScanSettings.Builder()
            .setScanMode(scanMode)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
            .build()

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val payload = result.scanRecord?.getServiceData(SERVICE_PARCEL_UUID) ?: return
                if (payload.size == PacketCodec.BLE_PACKET_BYTES) {
                    onBeaconDiscovered(payload, result.device?.address ?: "BLE-PEER", result.rssi)
                }
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                for (r in results) {
                    onScanResult(ScanSettings.CALLBACK_TYPE_ALL_MATCHES, r)
                }
            }

            override fun onScanFailed(errorCode: Int) {
                onLog("BLE scan failed: errorCode=$errorCode")
            }
        }

        activeScanCallback = callback
        try {
            bleScanner.startScan(listOf(filter), settings, callback)
        } catch (sec: SecurityException) {
            onLog("BLE scan missing permission: ${sec.message}")
        }
    }

    @SuppressLint("MissingPermission")
    fun stopScanning() {
        val bleScanner = scanner ?: return
        val cb = activeScanCallback ?: return
        try {
            bleScanner.stopScan(cb)
        } catch (_: SecurityException) {
        } finally {
            activeScanCallback = null
        }
    }
}
