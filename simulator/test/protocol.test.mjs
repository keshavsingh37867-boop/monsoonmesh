import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

import {
  BLE_PACKET_BYTES,
  MessageType,
  Flags,
  encodeBeacon,
  decodeBeacon,
  withIncrementedHop,
  encodeWifiBundle,
  decodeWifiBundle,
  toHex,
  fromHex,
} from '../src/packetCodec.mjs';
import { generateIdentity } from '../src/crypto.mjs';
import { MeshSimulation, ScenarioPreset } from '../src/meshEngine.mjs';
import { evaluatePowerPolicy, PowerTier } from '../src/powerPolicy.mjs';
import { runAllBenchmarks } from '../benchmarks/run_benchmarks.mjs';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const vectorsPath = path.resolve(__dirname, '../../protocol-spec/wire-vectors.json');

test('Wire vectors match PacketCodec encode/decode byte-for-byte', () => {
  const spec = JSON.parse(fs.readFileSync(vectorsPath, 'utf8'));
  assert.equal(spec.packetBytes, BLE_PACKET_BYTES);
  for (const vec of spec.vectors) {
    const encoded = encodeBeacon(vec.input);
    assert.equal(encoded.length, 24);
    assert.equal(toHex(encoded), vec.hex, `Hex mismatch for ${vec.name}`);
    const decoded = decodeBeacon(fromHex(vec.hex));
    assert.equal(decoded.type, vec.decoded.type);
    assert.equal(decoded.messageId, vec.decoded.messageId);
    assert.ok(Math.abs(decoded.lat - vec.input.lat) < 0.0001);
    assert.ok(Math.abs(decoded.lon - vec.input.lon) < 0.0001);
    assert.equal(decoded.waterDepthCm, vec.input.waterDepthCm);
  }
});

test('CRC-16 detects single-bit corruption and hop limit is enforced', () => {
  const bytes = encodeBeacon({
    type: MessageType.SOS_CRITICAL,
    messageId: 0x11223344,
    hopCount: 2,
    maxHops: 3,
    lat: 19.1,
    lon: 72.9,
  });
  const corrupted = new Uint8Array(bytes);
  corrupted[10] ^= 0x04;
  assert.throws(() => decodeBeacon(corrupted), /CRC mismatch/);

  const hop3 = withIncrementedHop(bytes);
  assert.ok(hop3 !== null);
  assert.equal(decodeBeacon(hop3).hopCount, 3);
  assert.equal(withIncrementedHop(hop3), null, 'Should stop forwarding once hopCount == maxHops');
});

test('Wi-Fi Direct MMBD bundle framing verifies payload CRC-32', () => {
  const beacon = encodeBeacon({
    type: MessageType.MEDICAL_URGENT,
    flags: Flags.HAS_BULK_WIFI | Flags.NEEDS_MEDICAL,
    messageId: 0x55667788,
    lat: 19.08,
    lon: 72.88,
  });
  const payload = new TextEncoder().encode('Voice SOS + Flood water 1.8m near bridge');
  const bundle = encodeWifiBundle([{ beaconBytes: beacon, kind: 1, payload }]);
  const decoded = decodeWifiBundle(bundle);
  assert.equal(decoded.length, 1);
  assert.equal(decoded[0].beacon.messageId, 0x55667788);
  assert.equal(new TextDecoder().decode(decoded[0].payload), 'Voice SOS + Flood water 1.8m near bridge');

  const tampered = new Uint8Array(bundle);
  tampered[tampered.length - 6] ^= 0xff;
  assert.throws(() => decodeWifiBundle(tampered), /CRC32 mismatch/);
});

test('ECDSA P-256 signed MMBD v2 bundle survives hop increments and blocks spoofing', () => {
  const idA = generateIdentity();
  const idAttacker = generateIdentity();
  const beacon0 = encodeBeacon({
    type: MessageType.SOS_CRITICAL,
    flags: Flags.HAS_BULK_WIFI | Flags.ACK_REQUESTED,
    messageId: 0x778899aa,
    senderTag: idA.senderTag,
    hopCount: 0,
    maxHops: 10,
    lat: 19.076,
    lon: 72.8777,
    waterDepthCm: 190,
    peopleCount: 4,
  });
  const payload = new TextEncoder().encode('Flood photo JPEG bytes stub');
  const signedBundle = encodeWifiBundle([{ beaconBytes: beacon0, kind: 2, payload }], idA);
  const decoded = decodeWifiBundle(signedBundle, { requireSignature: true });
  assert.equal(decoded.length, 1);
  assert.equal(decoded[0].signatureVerified, true);

  // Simulate hop increment (hopCount 0 -> 1, HAS_BULK_WIFI toggled) using original signature
  const hoppedBeacon = withIncrementedHop(beacon0);
  const rewrapped = encodeWifiBundle([
    {
      beaconBytes: hoppedBeacon,
      kind: 2,
      payload,
      publicKeyDer: decoded[0].publicKeyDer,
      signatureDer: decoded[0].signatureDer,
    },
  ]);
  const reverified = decodeWifiBundle(rewrapped, { requireSignature: true });
  assert.equal(reverified[0].beacon.hopCount, 1);
  assert.equal(reverified[0].signatureVerified, true);

  // Attacker attempts to spoof Node A's senderTag using Attacker's own key
  assert.throws(
    () =>
      decodeWifiBundle(
        encodeWifiBundle([{ beaconBytes: beacon0, kind: 2, payload }], idAttacker),
        { requireSignature: true }
      ),
    /Sender tag mismatch/
  );
});

test('Adaptive PowerPolicy scales down duty cycle at low battery and boosts on SOS', () => {
  const normal = evaluatePowerPolicy({ batteryPct: 80, hasActiveLocalSos: false, tickSec: 0 });
  const low = evaluatePowerPolicy({ batteryPct: 14, hasActiveLocalSos: false, tickSec: 0 });
  const sosBurst = evaluatePowerPolicy({ batteryPct: 14, hasActiveLocalSos: true, tickSec: 0 });

  assert.equal(normal.tier, PowerTier.NORMAL_BALANCED);
  assert.equal(low.tier, PowerTier.SURVIVAL_CRITICAL);
  assert.ok(low.sleepWindowSec > normal.sleepWindowSec);
  assert.equal(sosBurst.tier, PowerTier.EMERGENCY_BURST);
  assert.equal(sosBurst.allowWifiDirectHandoff, true);
});

test('Store-Carry-Forward boat relay bridges partitioned flood gap and returns Gateway ACK', () => {
  const sim = new MeshSimulation({
    seed: 99,
    scenario: ScenarioPreset.FLOODED_ARCHIPELAGO_SCF,
    strategy: 'hybrid_adaptive',
  });
  const rec = sim.triggerAlert({
    nodeId: 'C-1',
    type: MessageType.SOS_CRITICAL,
    waterDepthCm: 210,
    peopleCount: 5,
    includeBulkMedia: true,
  });
  sim.advance(600);
  const updated = sim.packetsRegistry.get(rec.messageId);
  assert.ok(updated.deliveredToGatewayTick !== null, 'SOS must reach Gateway via boat ferry');
  assert.ok(updated.bulkDeliveredToGatewayTick !== null, 'Wi-Fi Direct bulk bundle must reach Gateway');
  assert.ok(updated.deliveryHops >= 1);
  assert.ok(sim.metrics.wifiHandshakesInitiated >= 1);
  assert.equal(sim.metrics.wifiTeardowns, sim.metrics.wifiHandshakesInitiated);
});

test('MonsoonMesh Hybrid Adaptive achieves >=60% energy reduction vs Naive Always-On Wi-Fi Direct', () => {
  const results = runAllBenchmarks();
  const enduranceHybrid = results.find(
    (r) => r.scenario === ScenarioPreset.LOW_BATTERY_ENDURANCE && r.strategy === 'hybrid_adaptive'
  );
  const enduranceNaive = results.find(
    (r) => r.scenario === ScenarioPreset.LOW_BATTERY_ENDURANCE && r.strategy === 'naive_wifi_always_on'
  );

  assert.ok(enduranceHybrid.sosPdrPct === 100, 'Hybrid must deliver 100% SOS in endurance scenario');
  assert.ok(
    enduranceHybrid.avgEnergyPerNodeMah < enduranceNaive.avgEnergyPerNodeMah * 0.3,
    `Expected >70% energy reduction: hybrid=${enduranceHybrid.avgEnergyPerNodeMah} vs naive=${enduranceNaive.avgEnergyPerNodeMah}`
  );
  assert.ok(
    enduranceHybrid.estimatedSurvivalHours > enduranceNaive.estimatedSurvivalHours * 3,
    'Expected >3x survival hours over always-on Wi-Fi Direct'
  );
});

test('PRoPHET encounter predictability propagates from Gateway and populates telemetry history', () => {
  const sim = new MeshSimulation({
    seed: 20260715,
    scenario: ScenarioPreset.FLOODED_ARCHIPELAGO_SCF,
    strategy: 'hybrid_adaptive',
  });
  const initialSummary = sim.getSummaryMetrics();
  sim.triggerAlert({ nodeId: 'C-1', type: MessageType.SOS_CRITICAL, includeBulkMedia: true });
  sim.advance(300);
  const laterSummary = sim.getSummaryMetrics();
  assert.ok(laterSummary.avgGatewayPredictability > initialSummary.avgGatewayPredictability);
  assert.ok(sim.telemetryHistory.length >= 20);
});
