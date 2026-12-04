# MonsoonMesh — Architecture & Hybrid Protocol Specification

**MonsoonMesh** is a peer-to-peer emergency SOS and flood-alert mesh network designed for severe monsoons when cellular towers fail or power grids go black.

Instead of keeping high-drain Wi-Fi Direct radios constantly scanning—which previously drained phone batteries in a few hours and required manual WPS pairing—MonsoonMesh combines **three modern Android & networking capabilities**:

1. **Zero-Connect BLE 5.0 / Legacy Advertising Beacons (24-byte Wire Frame)**
   - Critical SOS coordinates, severity, water level, hop count, and Wi-Fi Direct capability flags are encoded into a compact **24-byte BLE Service Data packet** (Service UUID `0xFD7A`).
   - Nearby devices extract and re-broadcast life-critical SOS beacons **without pairing or opening a GATT connection**, allowing rapid multi-hop propagation across dense crowds or moving boats.

2. **BLE-Triggered On-Demand Wi-Fi Direct Bulk Handoff**
   - Wi-Fi Direct (`WifiP2pManager`) stays **powered down** during idle periods to preserve battery.
   - Only when a peer advertises `FLAG_HAS_BULK_DATA` (e.g., voice SOS clip, flood damage image, or $\ge 3$ queued DTN packets) does a receiving phone initiate an Android 10+ passphrase-based `WifiP2pConfig.Builder` direct link (skipping legacy WPS prompts), open a framed TCP stream on `192.168.49.1:8988`, synchronize missing DTN bundles, and **immediately tear down the Wi-Fi Direct group** (`removeGroup()`).

3. **Priority Delay-Tolerant Store-Carry-Forward (DTN) Mesh + Gateway ACK Tombstones**
   - Packets are prioritized strictly:
     1. `SOS_CRITICAL` (trapped/life-threatening)
     2. `MEDICAL_URGENT` (medical rescue)
     3. `FLOOD_ALERT` (rising water depth hazard pin)
     4. `RESCUE_BEACON` (boat/NDRF responder location)
     5. `GATEWAY_ACK` (tombstone confirming delivery to rescue HQ)
     6. `HEARTBEAT` (low-priority telemetry)
   - Every phone carries an LRU/TTL deduplication cache and SQLite-backed DTN queue.
   - The moment *any* moving node (e.g., rescue boat, volunteer on higher ground) regains LTE/Wi-Fi via `ConnectivityManager.NetworkCallback`, it uploads queued SOS & flood packets to the Emergency Command Gateway and injects a **`GATEWAY_ACK` tombstone** back into the mesh so nodes immediately stop re-transmitting already-rescued alerts.

4. **Adaptive Monsoon Power Policy**
   - Dynamically scales BLE scan intervals and disables automatic Wi-Fi Direct Group Owner election as battery drops:
     - **Emergency SOS Burst** (local SOS active): continuous low-latency advertising for 30 s, then 2 s scan / 3 s sleep.
     - **Normal (> 50% battery)**: 2 s balanced scan / 6 s sleep, Wi-Fi Direct handoffs enabled.
     - **Battery Saver (20–50% battery)**: 1.5 s low-power scan / 15 s sleep, Wi-Fi Direct only for `SOS_CRITICAL` / `MEDICAL_URGENT`.
     - **Survival Critical (< 20% battery)**: 1 s low-power scan / 30 s sleep, Wi-Fi Direct client-only for critical SOS; relays only 24-byte BLE SOS frames.

---

## 24-Byte BLE Wire Format (`PacketCodec`)

All multi-byte integers are **Big-Endian (Network Byte Order)** so Android Kotlin (`ByteBuffer`) and the Node.js simulator (`DataView`) produce byte-identical frames.

| Offset | Size | Field | Encoding / Notes |
|---:|---:|---|---|
| `0` | 1 B | `versionAndType` | Upper 4 bits: protocol version (`1`). Lower 4 bits: `MessageType` (`0..5`). |
| `1` | 1 B | `flags` | Bit 0: `HAS_BULK_WIFI`, Bit 1: `IS_GATEWAY`, Bit 2: `NEEDS_MEDICAL`, Bit 3: `ACK_REQUESTED`, Bits 4..7: priority (`0..15`). |
| `2` | 4 B | `messageId` | Unsigned 32-bit random/hash packet ID for deduplication. |
| `6` | 2 B | `senderTag` | 16-bit short node identifier hash. |
| `8` | 1 B | `hopCount` | Current hop count (`0..15` in lower nibble) + `maxHops` (`0..15` in upper nibble). |
| `9` | 3 B | `latQuantized` | Signed 24-bit integer: `round((lat / 90.0) * 8388607)` (~1.19 m latitude precision). |
| `12` | 3 B | `lonQuantized` | Signed 24-bit integer: `round((lon / 180.0) * 8388607)` (~2.39 m longitude precision at equator). |
| `15` | 2 B | `waterDepthCm` | Unsigned 16-bit integer: reported flood depth in cm (`0..65535`). |
| `17` | 1 B | `batteryAndPeople` | Upper 4 bits: sender battery bucket (`0..15`, ~6.6% steps). Lower 4 bits: trapped people count clamped `0..15`. |
| `18` | 4 B | `wifiHint` | When `HAS_BULK_WIFI` is set: 2-byte Wi-Fi Direct network suffix (`MM-XXXX`) + 2-byte TCP port (`8988` default). Otherwise `0x00000000` or timestamp slice. |
| `22` | 2 B | `crc16` | CRC-16/CCITT-FALSE (`poly=0x1021, init=0xFFFF`) over bytes `0..21`. |

Total: **24 bytes**, which fits comfortably inside a single legacy 31-byte BLE advertisement PDU alongside the 16-bit Service Data AD header (`0x16 0x7A 0xFD`) and flags AD structure (`0x02 0x01 0x06`).

---

## Wi-Fi Direct Framed Bundle Protocol (`MeshBundle` / `MMBD` v2 Signed)

When BLE triggers a Wi-Fi Direct TCP socket (`192.168.49.1:8988`), peers exchange length-prefixed binary frames signed with **ECDSA P-256 (`SHA256withECDSA`)** using hardware-backed `AndroidKeyStore` (with JCA fallback):

- `[4B magic "MMBD"] [2B version=2] [2B itemCount]`
- Repeated `itemCount` times:
  - `[24B headerBeacon]` (exact 24-byte `PacketCodec` header, where `senderTag` = first 2 bytes of `SHA-256(publicKeySpkiDer)`)
  - `[1B payloadKind]` (`0=TEXT_JSON`, `1=VOICE_AAC`, `2=FLOOD_PHOTO_JPEG`, `3=ACK_BATCH`)
  - `[2B pubKeyLen] [X.509 SPKI DER ECDSA P-256 public key]`
  - `[2B sigLen] [ASN.1 DER SHA256withECDSA signature over immutable header fields + payload]`
  - `[4B payloadLength]`
  - `[N bytes payload]`
  - `[4B CRC-32]`

> Note: The ECDSA signature intentionally excludes mutable hop-counter (`hopCount`), `HAS_BULK_WIFI` bit, battery bucket, and link-layer CRC-16 so any relay boat or Gateway HQ can cryptographically verify originator authenticity and payload integrity across arbitrary hops without re-signing. Legacy `version=1` unsigned bundles remain decodable when `requireSignature=false`.

---

## System Architecture

```mermaid
flowchart LR
    Citizen["Stranded Citizen Phone\n(Cell Towers Down)"]
    Relay["Volunteer / Boat Phone\n(Store-Carry-Forward DTN)"]
    Gateway["Relief Camp / Edge Node\n(Regained LTE / Starlink)"]
    HQ["Emergency Command Center"]

    Citizen -- "1. 24B BLE SOS Beacon\n(Zero-Connect Multi-Hop)" --> Relay
    Citizen -. "2. On-Demand Wi-Fi Direct\n(Voice/Photo Bulk Bundle)" .-> Relay
    Relay -- "3. Carries DTN Queue\nAcross Flooded Dead Zone" --> Gateway
    Gateway -- "4. ConnectivityCallback\nAuto-Uplink" --> HQ
    Gateway -- "5. GATEWAY_ACK Tombstone\nSuppresses Redundant Relays" --> Relay
```
