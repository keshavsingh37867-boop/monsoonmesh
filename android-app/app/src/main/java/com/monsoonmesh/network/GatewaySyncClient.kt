package com.monsoonmesh.network

import android.os.Build
import com.monsoonmesh.protocol.MeshCrypto
import com.monsoonmesh.protocol.MeshRouter
import com.monsoonmesh.protocol.PacketCodec
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64

/**
 * HTTP client bridging the Android MeshForegroundService to a Rescue HQ Gateway dashboard
 * (`POST /api/gateway/ingest`). Uses standard HttpURLConnection + java.util.Base64 (API 26+ & JVM).
 */
object GatewaySyncClient {

    data class GatewayUploadResult(
        val success: Boolean,
        val ackBeaconBytes: ByteArray? = null,
        val signatureVerified: Boolean = false,
        val error: String? = null
    )

    fun uploadPacket(
        gatewayBaseUrl: String,
        entry: MeshRouter.QueuedEntry,
        identity: MeshCrypto.Identity
    ): GatewayUploadResult {
        val cleanBase = gatewayBaseUrl.trim().trimEnd('/')
        if (cleanBase.isEmpty()) {
            return GatewayUploadResult(success = false, error = "Empty gateway URL")
        }

        return runCatching {
            val bundleBytes = entry.bulkPayload?.let {
                PacketCodec.encodeWifiBundle(listOf(it), identity)
            }
            val body = JSONObject().apply {
                put("beaconHex", PacketCodec.toHex(entry.beaconBytes))
                if (bundleBytes != null) {
                    put("bundleBase64", Base64.getEncoder().encodeToString(bundleBytes))
                }
                put("deviceLabel", Build.MODEL ?: "Android-Field-Node")
            }

            val conn = (URL("$cleanBase/api/gateway/ingest").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 4_000
                readTimeout = 6_000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }

            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                writer.write(body.toString())
                writer.flush()
            }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val responseText = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            conn.disconnect()

            if (code !in 200..299) {
                return GatewayUploadResult(
                    success = false,
                    error = "HTTP $code: ${responseText.take(120)}"
                )
            }

            val json = JSONObject(responseText)
            val ackHex = json.optString("ackBeaconHex", "")
            val ackBytes = if (ackHex.length == PacketCodec.BLE_PACKET_BYTES * 2) {
                PacketCodec.fromHex(ackHex).also { PacketCodec.decodeBeacon(it) }
            } else {
                null
            }
            GatewayUploadResult(
                success = json.optBoolean("ok", true),
                ackBeaconBytes = ackBytes,
                signatureVerified = json.optBoolean("signatureVerified", false)
            )
        }.getOrElse { err ->
            GatewayUploadResult(success = false, error = err.message ?: "Network error")
        }
    }
}
