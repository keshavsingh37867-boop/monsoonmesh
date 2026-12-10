import test from 'node:test';
import assert from 'node:assert/strict';
import { createSimulatorServer } from '../src/server.mjs';
import { encodeBeacon, decodeBeacon, encodeWifiBundle, toHex, fromHex, MessageType, Flags } from '../src/packetCodec.mjs';
import { generateIdentity } from '../src/crypto.mjs';

test('Simulator HTTP server serves dashboard assets and interactive API endpoints', async () => {
  const { server } = createSimulatorServer({ port: 0 });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  const addr = server.address();
  const baseUrl = `http://127.0.0.1:${addr.port}`;

  try {
    const htmlRes = await fetch(`${baseUrl}/`);
    assert.equal(htmlRes.status, 200);
    const html = await htmlRes.text();
    assert.ok(html.includes('MonsoonMesh Tactical Console'));

    const cssRes = await fetch(`${baseUrl}/styles.css`);
    assert.equal(cssRes.status, 200);
    const jsRes = await fetch(`${baseUrl}/app.js`);
    assert.equal(jsRes.status, 200);

    const stateRes = await fetch(`${baseUrl}/api/state`);
    assert.equal(stateRes.status, 200);
    const state = await stateRes.json();
    assert.ok(state.snapshot.nodes.length >= 15);
    assert.ok(state.snapshot.packets.length >= 1);

    const stepRes = await fetch(`${baseUrl}/api/step`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ ticks: 20 }),
    });
    assert.equal(stepRes.status, 200);
    const stepped = await stepRes.json();
    assert.ok(stepped.snapshot.tick >= 20);

    const alertRes = await fetch(`${baseUrl}/api/alert`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        nodeId: 'C-2',
        type: 2,
        waterDepthCm: 210,
        peopleCount: 0,
        includeBulkMedia: true,
      }),
    });
    assert.equal(alertRes.status, 200);
    const alerted = await alertRes.json();
    assert.equal(alerted.packet.typeName, 'FLOOD_ALERT');

    const floodRes = await fetch(`${baseUrl}/api/flood-zone`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ x: 400, y: 350, depthCm: 200, radiusM: 120 }),
    });
    assert.equal(floodRes.status, 200);
    const flooded = await floodRes.json();
    assert.equal(flooded.zone.depthCm, 200);

    const batRes = await fetch(`${baseUrl}/api/node-battery`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ nodeId: 'C-2', batteryPct: 15 }),
    });
    assert.equal(batRes.status, 200);
    const batData = await batRes.json();
    const updatedC2 = batData.snapshot.nodes.find((n) => n.id === 'C-2');
    assert.equal(Math.round(updatedC2.batteryPct), 15);

    const resetRes = await fetch(`${baseUrl}/api/reset`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ scenario: 'flooded_archipelago_scf', strategy: 'hybrid_adaptive' }),
    });
    assert.equal(resetRes.status, 200);
    const resetData = await resetRes.json();
    assert.equal(resetData.snapshot.scenario, 'flooded_archipelago_scf');

    // Live Gateway Bridge ingest test with ECDSA P-256 signed JPEG bundle
    const phoneId = generateIdentity();
    const beacon = encodeBeacon({
      type: MessageType.SOS_CRITICAL,
      flags: Flags.HAS_BULK_WIFI | Flags.NEEDS_MEDICAL | Flags.ACK_REQUESTED,
      messageId: 0xfeedface,
      senderTag: phoneId.senderTag,
      hopCount: 0,
      maxHops: 12,
      lat: 19.076,
      lon: 72.8777,
      waterDepthCm: 205,
      batteryPct: 55,
      peopleCount: 3,
    });
    const fakeJpeg = new Uint8Array([0xff, 0xd8, 0xff, 0xe0, 0x00, 0x10, 0x4a, 0x46, 0x49, 0x46]);
    const bundle = encodeWifiBundle([{ beaconBytes: beacon, kind: 2, payload: fakeJpeg }], phoneId);
    const ingestRes = await fetch(`${baseUrl}/api/gateway/ingest`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        beaconHex: toHex(beacon),
        bundleBase64: Buffer.from(bundle).toString('base64'),
        deviceLabel: 'Pixel-Test',
      }),
    });
    assert.equal(ingestRes.status, 200);
    const ingested = await ingestRes.json();
    assert.equal(ingested.ok, true);
    assert.equal(ingested.signatureVerified, true);
    assert.equal(ingested.mediaPreview.mime, 'image/jpeg');
    const ackDecoded = decodeBeacon(fromHex(ingested.ackBeaconHex));
    assert.equal(ackDecoded.type, MessageType.GATEWAY_ACK);
    assert.equal(ackDecoded.ackTargetMessageId, 0xfeedface);

    // Reject forged senderTag on Gateway ingest
    const attacker = generateIdentity();
    const spoofedBundle = encodeWifiBundle([{ beaconBytes: beacon, kind: 2, payload: fakeJpeg }], attacker);
    const spoofRes = await fetch(`${baseUrl}/api/gateway/ingest`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        beaconHex: toHex(beacon),
        bundleBase64: Buffer.from(spoofedBundle).toString('base64'),
        deviceLabel: 'Spoofer',
      }),
    });
    assert.equal(spoofRes.status, 400);
  } finally {
    await new Promise((resolve) => server.close(resolve));
  }
});
