package com.monsoonmesh.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.monsoonmesh.protocol.MeshRouter
import com.monsoonmesh.protocol.PacketCodec

/**
 * Local SQLite Store-Carry-Forward DTN persistence so emergency packets survive app termination
 * and device restarts during prolonged monsoon blackouts.
 */
class MeshDatabaseHelper(context: Context) :
    SQLiteOpenHelper(context, "monsoon_mesh.db", null, 1) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE dtn_packets (
                message_id INTEGER PRIMARY KEY,
                beacon_bytes BLOB NOT NULL,
                bundle_bytes BLOB,
                received_at_ms INTEGER NOT NULL,
                uploaded INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.execSQL("DROP TABLE IF EXISTS dtn_packets")
        onCreate(db)
    }

    fun upsertPacket(entry: MeshRouter.QueuedEntry) {
        val values = ContentValues().apply {
            put("message_id", entry.beacon.messageId)
            put("beacon_bytes", entry.beaconBytes)
            put(
                "bundle_bytes",
                entry.bulkPayload?.let { PacketCodec.encodeWifiBundle(listOf(it)) }
            )
            put("received_at_ms", entry.receivedAtMs)
            put("uploaded", if (entry.uploadedToGateway) 1 else 0)
        }
        writableDatabase.insertWithOnConflict(
            "dtn_packets",
            null,
            values,
            SQLiteDatabase.CONFLICT_REPLACE
        )
    }

    fun deletePacket(messageId: Long) {
        writableDatabase.delete("dtn_packets", "message_id = ?", arrayOf(messageId.toString()))
    }

    fun loadAllPackets(): List<MeshRouter.QueuedEntry> {
        val out = mutableListOf<MeshRouter.QueuedEntry>()
        readableDatabase.rawQuery(
            "SELECT beacon_bytes, bundle_bytes, received_at_ms, uploaded FROM dtn_packets",
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val rawBeacon = cursor.getBlob(0)
                val rawBundle = if (cursor.isNull(1)) null else cursor.getBlob(1)
                val receivedAt = cursor.getLong(2)
                val uploaded = cursor.getInt(3) == 1
                val beacon = runCatching { PacketCodec.decodeBeacon(rawBeacon) }.getOrNull() ?: continue
                val bundleItem = rawBundle?.let {
                    runCatching { PacketCodec.decodeWifiBundle(it).firstOrNull() }.getOrNull()
                }
                out.add(
                    MeshRouter.QueuedEntry(
                        beacon = beacon,
                        beaconBytes = rawBeacon,
                        hasLocalBulkPayload = bundleItem != null,
                        bulkPayload = bundleItem,
                        receivedAtMs = receivedAt,
                        uploadedToGateway = uploaded
                    )
                )
            }
        }
        return out
    }
}
