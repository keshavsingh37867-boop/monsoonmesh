# MonsoonMesh — Peer-to-Peer BLE & Wi-Fi Direct SOS / Flood-Alert System

**MonsoonMesh** is an offline-first disaster communication system enabling standard smartphones to exchange emergency SOS beacons, flood-depth reports, voice/photo attachments, and relief-camp acknowledgments when cell towers and power grids fail during severe monsoons.

## Key Engineering Highlights

- **Zero-Connect 24-Byte BLE Advertising Mesh (`0xFD7A`)**: Encodes emergency type, priority (`0..15`), hop limit, ~1.2m quantized GPS coordinates, water depth (`cm`), trapped people count, battery bucket, Wi-Fi Direct wakeup hints, and CRC-16 inside a single 24-byte BLE Service Data frame—propagating life-critical SOS coordinates without pairing.
- **BLE-Triggered On-Demand Wi-Fi Direct (`WifiP2pManager`)**: Keeps the ~340 mA Wi-Fi Direct radio completely off while idle. Only when a peer carries bulk media (`HAS_BULK_WIFI`) does BLE trigger an Android 10+ passphrase-based direct link (`WifiP2pConfig.Builder`), sync **ECDSA P-256 signed `MMBD` v2** bundles (real compressed JPEG flood photos, AAC `.m4a` voice SOS clips, or JSON notes) over TCP port `8988`, and immediately tear down the group (`removeGroup()`).
- **Anti-Spoof ECDSA P-256 Identity & Multi-Hop Verification**: Every phone derives a `senderTag` fingerprint (`SHA-256(SPKI)[:2]`) and signs immutable SOS coordinates, water depth, trapped count, and attached media via `AndroidKeyStore` / JCA (`MeshCrypto.kt` & `crypto.mjs`) so relay nodes and Rescue HQ verify authenticity even after multiple hops.
- **Field Hardware Survival & Live HQ Bridge**: Native `LocationManager` GPS + Haversine radar ([LocationHelper.kt](file:///Users/keshav/P1/android-app/app/src/main/java/com/monsoonmesh/location/LocationHelper.kt)), SOS Morse flashlight strobe & 2.8–3.2 kHz acoustic whistle siren ([DistressSignalHelper.kt](file:///Users/keshav/P1/android-app/app/src/main/java/com/monsoonmesh/media/DistressSignalHelper.kt)), PRoPHET gateway reachability scoring, live telemetry charts, and `POST /api/gateway/ingest` HTTP bridge ([GatewaySyncClient.kt](file:///Users/keshav/P1/android-app/app/src/main/java/com/monsoonmesh/network/GatewaySyncClient.kt)) so real Android phones can upload signed SOS photos/voice notes straight onto the Rescue HQ Dashboard (`adb reverse tcp:8787 tcp:8787`).
- **Priority DTN Store-Carry-Forward + Gateway ACK Tombstones**: Rescue boats and volunteers physically carry queued alerts across flooded dead zones. When any node regains cellular/Starlink connectivity (`ConnectivityManager.NetworkCallback`), it uploads queued SOS records and floods a 24-byte `GATEWAY_ACK` tombstone back through the mesh to silence redundant transmissions.
- **Adaptive Monsoon Power Policy**: Scales BLE scan/sleep intervals across `NORMAL_BALANCED`, `BATTERY_SAVER`, `SURVIVAL_CRITICAL` (<20% battery), `RESPONDER_HIGH_DUTY`, and `EMERGENCY_BURST`.

---

## Project Structure

- [docs/ARCHITECTURE.md](file:///Users/keshav/P1/docs/ARCHITECTURE.md) — Wire format specification, protocol sequence diagram, and DTN architecture
- [protocol-spec/wire-vectors.json](file:///Users/keshav/P1/protocol-spec/wire-vectors.json) — Shared binary test vectors verified across both Kotlin and Node.js
- [simulator/](file:///Users/keshav/P1/simulator/package.json) — Zero-dependency Node.js v24 multi-node spatial & radio mesh simulator, live interactive web dashboard, automated tests, and benchmark suite
- [android-app/](file:///Users/keshav/P1/android-app/settings.gradle.kts) — Native Android Kotlin + Jetpack Compose app (`BleDiscoveryManager`, `WifiDirectTransferManager`, `MeshForegroundService`, `MeshDatabaseHelper`, `MeshRouter`, unit tests, and built-in Single-Phone Hackathon Demo Mode)

---

## Measured Simulator Benchmark Results

Run via `cd simulator && npm run bench` (seed `20260715`, 4500 mAh phone model):

| Scenario | Strategy | SOS PDR | P95 SOS Latency | Bulk Media Delivered | Avg Energy / Node | Est. Survival |
|---|---|---:|---:|---:|---:|---:|
| Urban Blackout (900s) | Naive Always-On Wi-Fi Direct | 100% | 110s | 4/4 | 71.66 mAh | 11.8 h |
| Urban Blackout (900s) | **MonsoonMesh Hybrid Adaptive** | **100%** | **110s** | **4/4** | **4.90 mAh (-93.2%)** | **172.1 h** |
| Flooded Gap Boat SCF (900s) | Naive Always-On Wi-Fi Direct | 100% | 76s | 4/4 | 71.65 mAh | 11.8 h |
| Flooded Gap Boat SCF (900s) | **MonsoonMesh Hybrid Adaptive** | **100%** | **76s** | **4/4** | **6.02 mAh (-91.6%)** | **140.1 h** |
| Low-Battery Endurance (1800s) | Naive Always-On Wi-Fi Direct | 100% | 191s | 4/4 | 143.01 mAh | 11.8 h |
| Low-Battery Endurance (1800s) | **MonsoonMesh Hybrid Adaptive** | **100%** | 325s | 3/4 | **8.49 mAh (-94.1%)** | **198.8 h** |

---

## Quick Start

### 1. Run Simulator Tests, Benchmarks & Live Dashboard (Immediate, Node.js >= 20)

```bash
cd simulator
npm test          # Runs protocol + wire vector + server integration tests
npm run bench     # Runs all 3 comparative benchmark scenarios
npm start         # Launches live dashboard at http://127.0.0.1:8787
```

### 2. Build & Run Native Android App

JDK 17 (`openjdk@17`), the Gradle wrapper (`./gradlew`), and Android SDK 35 (`platforms;android-35`, `build-tools;35.0.0`, `build-tools;34.0.0`) are configured locally. Build, test, and install onto a connected Android phone (API 26+):

```bash
cd /Users/keshav/P1/android-app
JAVA_HOME=/opt/homebrew/opt/openjdk@17 ANDROID_HOME="$HOME/Library/Android/sdk" ./gradlew testDebugUnitTest assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

You can also open [android-app](file:///Users/keshav/P1/android-app) in Android Studio or test on a single phone using the built-in **Single-Phone Demo Mode** on the Console tab.
