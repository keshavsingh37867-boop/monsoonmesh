/**
 * MonsoonMesh Discrete-Time Spatial & Radio Mesh Simulator.
 * Models BLE zero-connect multi-hop beacons, on-demand Wi-Fi Direct bulk handoffs,
 * store-carry-forward DTN boat/volunteer relays, rising flood pockets, and gateway ACKs.
 */

import {
  MessageType,
  MessageTypeNames,
  Flags,
  DEFAULT_PRIORITY,
  encodeBeacon,
  decodeBeacon,
  encodeWifiBundle,
  decodeWifiBundle,
  toHex,
  fromHex,
} from './packetCodec.mjs';
import { generateIdentity } from './crypto.mjs';
import {
  BATTERY_CAPACITY_MAH,
  evaluatePowerPolicy,
  computeTickEnergyMah,
} from './powerPolicy.mjs';

export const WORLD_WIDTH_M = 1200;
export const WORLD_HEIGHT_M = 800;
const BASE_LAT = 19.072; // Mumbai flood-zone coordinate origin
const BASE_LON = 72.872;
const METERS_PER_DEG_LAT = 111132;
const METERS_PER_DEG_LON = 105000;

export function createPrng(seed = 20260715) {
  let a = seed >>> 0;
  return function next() {
    a |= 0;
    a = (a + 0x6d2b79f5) | 0;
    let t = Math.imul(a ^ (a >>> 15), 1 | a);
    t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}

export function xyToLatLon(x, y) {
  return {
    lat: Number((BASE_LAT + y / METERS_PER_DEG_LAT).toFixed(6)),
    lon: Number((BASE_LON + x / METERS_PER_DEG_LON).toFixed(6)),
  };
}

function distM(a, b) {
  return Math.hypot(a.x - b.x, a.y - b.y);
}

export const ScenarioPreset = Object.freeze({
  URBAN_BLACKOUT: 'urban_blackout',
  FLOODED_ARCHIPELAGO_SCF: 'flooded_archipelago_scf',
  LOW_BATTERY_ENDURANCE: 'low_battery_endurance',
});

export class MeshSimulation {
  /**
   * @param {object} [opts]
   */
  constructor(opts = {}) {
    this.seed = opts.seed ?? 20260715;
    this.rng = createPrng(this.seed);
    this.strategy = opts.strategy ?? 'hybrid_adaptive';
    this.scenario = opts.scenario ?? ScenarioPreset.URBAN_BLACKOUT;
    this.rainAttenuation = opts.rainAttenuation ?? 0.85; // 1.0 = clear, 0.75 = heavy monsoon
    this.bleRangeM = (opts.bleRangeM ?? 95) * this.rainAttenuation;
    this.wifiDirectRangeM = (opts.wifiDirectRangeM ?? 185) * this.rainAttenuation;
    this.tick = 0;
    this.nextMsgId = 0x10000100;
    this.nodes = [];
    this.floodZones = [];
    this.packetsRegistry = new Map(); // messageId -> global tracking record
    this.activeWifiSessions = []; // visual + protocol active P2P links
    this.activeBlePulses = [];
    this.eventLog = [];
    this.telemetryHistory = [];
    this.metrics = {
      bleFramesSent: 0,
      bleFramesSuppressedByCache: 0,
      wifiHandshakesInitiated: 0,
      wifiBytesTransferred: 0,
      wifiTeardowns: 0,
      totalEnergyMah: 0,
      gatewayUploads: 0,
      gatewayAcksPropagated: 0,
      cryptoSignedBundles: 0,
      cryptoVerifiedBundles: 0,
    };

    this._initScenario(this.scenario);
  }

  _initScenario(scenario) {
    this.nodes = [];
    this.floodZones = [];
    this.packetsRegistry.clear();
    this.activeWifiSessions = [];
    this.activeBlePulses = [];
    this.eventLog = [];
    this.telemetryHistory = [];
    this.tick = 0;

    if (scenario === ScenarioPreset.FLOODED_ARCHIPELAGO_SCF) {
      // Cluster A (stranded left side) separated from Gateway (right side) by deep flood gap;
      // Rescue Boats physically bridge the dead zone via Store-Carry-Forward DTN.
      this.floodZones = [
        { id: 'fz-1', name: 'Mithi Overflow Basin', x: 380, y: 400, radiusM: 210, depthCm: 195 },
        { id: 'fz-2', name: 'Lowland Highway Breach', x: 640, y: 420, radiusM: 180, depthCm: 240 },
      ];
      // Stranded cluster (west)
      for (let i = 0; i < 8; i++) {
        this._addNode({
          id: `C-${i + 1}`,
          role: 'CITIZEN',
          x: 90 + this.rng() * 190,
          y: 180 + this.rng() * 440,
          speedMps: 0.4,
          batteryPct: 24 + Math.floor(this.rng() * 60),
        });
      }
      // Volunteer cluster (mid-west)
      for (let i = 0; i < 4; i++) {
        this._addNode({
          id: `V-${i + 1}`,
          role: 'VOLUNTEER',
          x: 240 + this.rng() * 140,
          y: 210 + this.rng() * 380,
          speedMps: 1.5,
          batteryPct: 55 + Math.floor(this.rng() * 40),
        });
      }
      // 2 Rescue Boats patrolling across the gap (x: 220 <-> 1020)
      this._addNode({
        id: 'BOAT-1',
        role: 'BOAT',
        x: 250,
        y: 310,
        speedMps: 12.0,
        batteryPct: 92,
        patrolWaypoints: [
          { x: 230, y: 310 },
          { x: 1020, y: 395 },
        ],
      });
      this._addNode({
        id: 'BOAT-2',
        role: 'BOAT',
        x: 990,
        y: 440,
        speedMps: 11.0,
        batteryPct: 88,
        patrolWaypoints: [
          { x: 1020, y: 425 },
          { x: 220, y: 470 },
        ],
      });
      // Relief Camp Gateway (east, has restored Starlink/LTE)
      this._addNode({
        id: 'GW-HQ',
        role: 'GATEWAY',
        x: 1055,
        y: 410,
        speedMps: 0,
        batteryPct: 100,
        hasInternet: true,
      });
    } else if (scenario === ScenarioPreset.LOW_BATTERY_ENDURANCE) {
      this.floodZones = [
        { id: 'fz-1', name: 'Sector 4 Underpass', x: 520, y: 380, radiusM: 170, depthCm: 160 },
      ];
      for (let i = 0; i < 16; i++) {
        const isLow = i % 2 === 0;
        this._addNode({
          id: `C-${i + 1}`,
          role: 'CITIZEN',
          x: 160 + (i % 6) * 95 + (this.rng() - 0.5) * 25,
          y: 260 + Math.floor(i / 6) * 90 + (this.rng() - 0.5) * 25,
          speedMps: 0.6,
          batteryPct: isLow ? 14 + Math.floor(this.rng() * 14) : 32 + Math.floor(this.rng() * 35),
        });
      }
      for (let i = 0; i < 3; i++) {
        this._addNode({
          id: `V-${i + 1}`,
          role: 'VOLUNTEER',
          x: 230 + i * 215,
          y: 345,
          speedMps: 4.0,
          batteryPct: 48,
          patrolWaypoints: [
            { x: 180 + i * 200, y: 270 },
            { x: 320 + i * 245, y: 405 },
          ],
        });
      }
      this._addNode({
        id: 'GW-1',
        role: 'GATEWAY',
        x: 845,
        y: 385,
        speedMps: 0,
        batteryPct: 100,
        hasInternet: true,
      });
    } else {
      // URBAN_BLACKOUT: 20 multi-hop urban nodes, 1 moving rescue boat, 2 flood pockets, 1 relief gateway
      this.floodZones = [
        { id: 'fz-1', name: 'Kurla Causeway Flood', x: 420, y: 310, radiusM: 145, depthCm: 145 },
        { id: 'fz-2', name: 'Sion Underpass Surge', x: 740, y: 490, radiusM: 140, depthCm: 175 },
      ];
      for (let i = 0; i < 14; i++) {
        this._addNode({
          id: `C-${i + 1}`,
          role: 'CITIZEN',
          x: 140 + (i % 7) * 115 + (this.rng() - 0.5) * 30,
          y: 260 + Math.floor(i / 7) * 160 + (this.rng() - 0.5) * 40,
          speedMps: 0.7,
          batteryPct: 18 + Math.floor(this.rng() * 75),
        });
      }
      for (let i = 0; i < 5; i++) {
        this._addNode({
          id: `V-${i + 1}`,
          role: 'VOLUNTEER',
          x: 200 + i * 160,
          y: 340 + (i % 2 === 0 ? -45 : 45),
          speedMps: 2.8,
          batteryPct: 50 + Math.floor(this.rng() * 45),
          patrolWaypoints: [
            { x: 170 + i * 155, y: 270 },
            { x: 250 + i * 155, y: 420 },
          ],
        });
      }
      this._addNode({
        id: 'BOAT-1',
        role: 'BOAT',
        x: 340,
        y: 330,
        speedMps: 8.5,
        batteryPct: 90,
        patrolWaypoints: [
          { x: 180, y: 290 },
          { x: 610, y: 390 },
          { x: 965, y: 375 },
        ],
      });
      this._addNode({
        id: 'GW-1',
        role: 'GATEWAY',
        x: 1005,
        y: 380,
        speedMps: 0,
        batteryPct: 100,
        hasInternet: true,
      });
    }

    this._log('SCENARIO', `Initialized ${scenario} (${this.nodes.length} nodes, strategy=${this.strategy})`);
  }

  _addNode(cfg) {
    const identity = generateIdentity();
    const tag = identity.senderTag;
    const batteryPct = cfg.batteryPct ?? 75;
    const node = {
      id: cfg.id,
      senderTag: tag,
      identity,
      role: cfg.role,
      x: cfg.x,
      y: cfg.y,
      homeX: cfg.x,
      homeY: cfg.y,
      speedMps: cfg.speedMps ?? 0.5,
      heading: this.rng() * Math.PI * 2,
      patrolWaypoints: cfg.patrolWaypoints ?? null,
      waypointIdx: 0,
      hasInternet: Boolean(cfg.hasInternet),
      gatewayPredictability: cfg.hasInternet ? 1.0 : cfg.role === 'BOAT' ? 0.25 : 0.05,
      batteryPct,
      batteryMahRemaining: (batteryPct / 100) * BATTERY_CAPACITY_MAH,
      energyConsumedMah: 0,
      hasActiveLocalSos: false,
      queue: new Map(), // messageId -> entry
      seenIds: new Set(),
      ackedIds: new Set(),
      bulkPayloads: new Map(), // messageId -> Uint8Array
      wifiBusyUntilTick: -1,
      lastPolicy: null,
    };
    this.nodes.push(node);
    return node;
  }

  _log(kind, message, meta = {}) {
    this.eventLog.unshift({
      tick: this.tick,
      kind,
      message,
      ...meta,
    });
    if (this.eventLog.length > 120) {
      this.eventLog.length = 120;
    }
  }

  /**
   * Inject an SOS or Flood Alert from a specific node (or auto-select stranded citizen).
   */
  triggerAlert({
    nodeId = null,
    type = MessageType.SOS_CRITICAL,
    waterDepthCm = 175,
    peopleCount = 3,
    needsMedical = false,
    includeBulkMedia = true,
    note = 'Rooftop stranded, water rising rapidly',
  } = {}) {
    const node =
      (nodeId ? this.nodes.find((n) => n.id === nodeId) : null) ||
      this.nodes.find((n) => n.role === 'CITIZEN') ||
      this.nodes[0];
    if (!node) return null;

    const messageId = this.nextMsgId >>> 0;
    this.nextMsgId += 1;

    const coords = xyToLatLon(node.x, node.y);
    const hasBulk = Boolean(includeBulkMedia && this.strategy !== 'ble_only_flood');
    let flags = Flags.ACK_REQUESTED;
    if (hasBulk) flags |= Flags.HAS_BULK_WIFI;
    if (needsMedical || type === MessageType.MEDICAL_URGENT) flags |= Flags.NEEDS_MEDICAL;
    if (node.hasInternet) flags |= Flags.IS_GATEWAY;

    const priority = DEFAULT_PRIORITY[type] ?? 10;
    const beaconSpec = {
      type,
      priority,
      flags,
      messageId,
      senderTag: node.senderTag,
      hopCount: 0,
      maxHops: 12,
      lat: coords.lat,
      lon: coords.lon,
      waterDepthCm,
      batteryPct: Math.round(node.batteryPct),
      peopleCount,
      wifiGroupCode: 0x4d00 | (this.nodes.indexOf(node) & 0xff),
      wifiTcpPort: 8988,
    };

    const beaconBytes = encodeBeacon(beaconSpec);
    const decoded = decodeBeacon(beaconBytes);
    const hex = toHex(beaconBytes);

    let bulkBundleBytes = null;
    if (hasBulk) {
      // Simulate voice clip + compressed flood photo + telemetry note (~13 KB), ECDSA P-256 signed
      const textBytes = new TextEncoder().encode(
        JSON.stringify({ id: node.id, note, waterDepthCm, peopleCount, ts: this.tick })
      );
      const mediaStub = new Uint8Array(Math.max(1024, textBytes.length + 12288));
      mediaStub.set(textBytes, 0);
      bulkBundleBytes = encodeWifiBundle(
        [{ beaconBytes, kind: 2, payload: mediaStub }],
        node.identity
      );
      this.metrics.cryptoSignedBundles += 1;
      node.bulkPayloads.set(messageId, bulkBundleBytes);
    }

    if (type === MessageType.SOS_CRITICAL || type === MessageType.MEDICAL_URGENT) {
      node.hasActiveLocalSos = true;
    }

    node.seenIds.add(messageId);
    node.queue.set(messageId, {
      beacon: decoded,
      beaconBytes,
      hasBulk,
      bulkDelivered: !hasBulk,
      receivedAtTick: this.tick,
      path: [node.id],
    });

    const record = {
      messageId,
      originNodeId: node.id,
      type,
      typeName: MessageTypeNames[type],
      priority,
      waterDepthCm,
      peopleCount,
      hasBulk,
      bulkBytes: bulkBundleBytes ? bulkBundleBytes.length : 0,
      createdTick: this.tick,
      hex,
      deliveredToGatewayTick: null,
      deliveredLatencySec: null,
      bulkDeliveredToGatewayTick: null,
      deliveryHops: null,
      deliveryPath: null,
      ackedByOriginTick: null,
      reachedNodes: new Set([node.id]),
    };
    this.packetsRegistry.set(messageId, record);

    this._log('ORIGINATE', `${node.id} emitted ${record.typeName} (#${messageId.toString(16)})`, {
      messageId,
      nodeId: node.id,
      typeName: record.typeName,
      hex,
    });

    // If origin itself has internet (rare), upload immediately
    if (node.hasInternet) {
      this._handleGatewayArrival(node, messageId, [node.id], hasBulk);
    }

    return record;
  }

  _handleGatewayArrival(gatewayNode, messageId, path, hasBulkPayload) {
    const rec = this.packetsRegistry.get(messageId);
    if (!rec) return;
    let changed = false;

    if (rec.deliveredToGatewayTick === null) {
      rec.deliveredToGatewayTick = this.tick;
      rec.deliveredLatencySec = this.tick - rec.createdTick;
      rec.deliveryHops = path.length - 1;
      rec.deliveryPath = [...path];
      this.metrics.gatewayUploads += 1;
      changed = true;

      this._log(
        'GATEWAY_UPLOAD',
        `${gatewayNode.id} uploaded ${rec.typeName} in ${rec.deliveredLatencySec}s via ${rec.deliveryHops} hops (${path.join(' -> ')})`,
        { messageId, path }
      );
    }

    if (hasBulkPayload && rec.bulkDeliveredToGatewayTick === null) {
      rec.bulkDeliveredToGatewayTick = this.tick;
    }

    if (changed && this.strategy === 'hybrid_adaptive') {
      // Inject compact 24-byte GATEWAY_ACK tombstone into the mesh!
      const ackId = this.nextMsgId >>> 0;
      this.nextMsgId += 1;
      const coords = xyToLatLon(gatewayNode.x, gatewayNode.y);
      const ackBytes = encodeBeacon({
        type: MessageType.GATEWAY_ACK,
        priority: DEFAULT_PRIORITY[MessageType.GATEWAY_ACK],
        flags: Flags.IS_GATEWAY,
        messageId: ackId,
        senderTag: gatewayNode.senderTag,
        hopCount: 0,
        maxHops: 14,
        lat: coords.lat,
        lon: coords.lon,
        waterDepthCm: 0,
        batteryPct: 100,
        peopleCount: 0,
        ackTargetMessageId: messageId,
      });
      const ackDecoded = decodeBeacon(ackBytes);
      gatewayNode.seenIds.add(ackId);
      gatewayNode.ackedIds.add(messageId);
      gatewayNode.queue.delete(messageId);
      gatewayNode.queue.set(ackId, {
        beacon: ackDecoded,
        beaconBytes: ackBytes,
        hasBulk: false,
        bulkDelivered: true,
        receivedAtTick: this.tick,
        path: [gatewayNode.id],
      });
    }
  }

  _moveNodes() {
    for (const node of this.nodes) {
      if (node.speedMps <= 0) continue;

      if (node.patrolWaypoints && node.patrolWaypoints.length >= 2) {
        const target = node.patrolWaypoints[node.waypointIdx];
        const dx = target.x - node.x;
        const dy = target.y - node.y;
        const d = Math.hypot(dx, dy);
        if (d <= node.speedMps) {
          node.x = target.x;
          node.y = target.y;
          node.waypointIdx = (node.waypointIdx + 1) % node.patrolWaypoints.length;
        } else {
          node.x += (dx / d) * node.speedMps;
          node.y += (dy / d) * node.speedMps;
        }
      } else {
        // Gentle local wander near home position
        node.heading += (this.rng() - 0.5) * 0.6;
        const nx = node.x + Math.cos(node.heading) * node.speedMps;
        const ny = node.y + Math.sin(node.heading) * node.speedMps;
        const drift = Math.hypot(nx - node.homeX, ny - node.homeY);
        const maxDrift = node.role === 'VOLUNTEER' ? 95 : 28;
        if (drift <= maxDrift && nx > 40 && nx < WORLD_WIDTH_M - 40 && ny > 40 && ny < WORLD_HEIGHT_M - 40) {
          node.x = nx;
          node.y = ny;
        } else {
          node.heading += Math.PI * 0.75;
        }
      }
    }
  }

  /**
   * Advance the simulation by 1 second.
   */
  step() {
    this.tick += 1;
    this.activeBlePulses = [];
    this.activeWifiSessions = this.activeWifiSessions.filter((s) => s.expiresAtTick > this.tick);

    this._moveNodes();

    // 1. Evaluate power policy for every node
    for (const node of this.nodes) {
      if (node.batteryPct <= 0) {
        node.lastPolicy = {
          tier: 'DEPLETED',
          bleAdvertisingActive: false,
          bleScanningActive: false,
          wifiDirectAlwaysScanning: false,
          allowWifiDirectHandoff: false,
          maxRelaysPerTick: 0,
        };
        continue;
      }

      let hasCriticalQueue = false;
      for (const entry of node.queue.values()) {
        if (
          entry.beacon.type === MessageType.SOS_CRITICAL ||
          entry.beacon.type === MessageType.MEDICAL_URGENT ||
          entry.beacon.type === MessageType.GATEWAY_ACK
        ) {
          hasCriticalQueue = true;
          break;
        }
      }

      node.lastPolicy = evaluatePowerPolicy({
        batteryPct: node.batteryPct,
        hasActiveLocalSos: node.hasActiveLocalSos,
        hasCriticalQueue,
        isResponderOrGateway: node.role === 'BOAT' || node.role === 'GATEWAY',
        strategy: this.strategy,
        tickSec: this.tick,
      });
    }

    // 2. BLE Advertising & Discovery Broadcasts (Zero-Connect multi-hop)
    for (const sender of this.nodes) {
      const policy = sender.lastPolicy;
      if (!policy?.bleAdvertisingActive || sender.queue.size === 0) continue;

      // Sort queued packets by strict priority descending, then fresher hops
      const sorted = Array.from(sender.queue.values()).sort((a, b) => {
        if (b.beacon.priority !== a.beacon.priority) {
          return b.beacon.priority - a.beacon.priority;
        }
        return a.beacon.hopCount - b.beacon.hopCount;
      });

      const toBroadcast = sorted.slice(0, policy.maxRelaysPerTick);
      for (const item of toBroadcast) {
        if (item.beacon.hopCount >= item.beacon.maxHops) continue;
        this.metrics.bleFramesSent += 1;
        this.activeBlePulses.push({
          fromId: sender.id,
          x: sender.x,
          y: sender.y,
          typeName: item.beacon.typeName,
          messageId: item.beacon.messageId,
        });

        for (const receiver of this.nodes) {
          if (receiver.id === sender.id || receiver.batteryPct <= 0) continue;
          if (!receiver.lastPolicy?.bleScanningActive) continue;
          if (distM(sender, receiver) > this.bleRangeM) continue;

          // PRoPHET delivery predictability update on peer radio encounter
          if (!receiver.hasInternet && sender.gatewayPredictability > receiver.gatewayPredictability) {
            receiver.gatewayPredictability = Math.min(
              0.99,
              receiver.gatewayPredictability +
                (1 - receiver.gatewayPredictability) * 0.35 * sender.gatewayPredictability
            );
          }

          const decoded = decodeBeacon(item.beaconBytes);
          const msgId = decoded.messageId;

          const alreadySeen = receiver.seenIds.has(msgId);
          const alreadyAcked =
            decoded.type !== MessageType.GATEWAY_ACK && receiver.ackedIds.has(msgId);

          const receiverNeedsBulkRetry =
            decoded.hasBulkWifi &&
            sender.bulkPayloads.has(msgId) &&
            !receiver.bulkPayloads.has(msgId) &&
            (!alreadyAcked || receiver.hasInternet);

          if (alreadyAcked && !receiverNeedsBulkRetry) {
            this.metrics.bleFramesSuppressedByCache += 1;
            continue;
          }

          if (alreadySeen && !receiverNeedsBulkRetry) {
            this.metrics.bleFramesSuppressedByCache += 1;
            continue;
          }

          if (!alreadySeen) {
            receiver.seenIds.add(msgId);

            if (decoded.type === MessageType.GATEWAY_ACK) {
              const targetId = decoded.ackTargetMessageId;
              receiver.ackedIds.add(targetId);
              receiver.queue.delete(targetId);
              const targetRec = this.packetsRegistry.get(targetId);
              if (targetRec && targetRec.originNodeId === receiver.id && targetRec.ackedByOriginTick === null) {
                targetRec.ackedByOriginTick = this.tick;
                receiver.hasActiveLocalSos = false;
                this.metrics.gatewayAcksPropagated += 1;
                this._log('ACK_RECEIVED', `${receiver.id} received Gateway ACK for #${targetId.toString(16)}; radio burst cleared`);
              }
            }

            // Re-encode with incremented hop count
            const nextBeaconBytes = encodeBeacon({
              ...decoded,
              hopCount: decoded.hopCount + 1,
              flags: receiver.bulkPayloads.has(msgId)
                ? decoded.flags
                : decoded.flags & ~Flags.HAS_BULK_WIFI,
            });
            const nextDecoded = decodeBeacon(nextBeaconBytes);
            const nextPath = [...item.path, receiver.id];

            const reg = this.packetsRegistry.get(msgId);
            if (reg) reg.reachedNodes.add(receiver.id);

            receiver.queue.set(msgId, {
              beacon: nextDecoded,
              beaconBytes: nextBeaconBytes,
              hasBulk: item.hasBulk && sender.bulkPayloads.has(msgId),
              bulkDelivered: receiver.bulkPayloads.has(msgId),
              receivedAtTick: this.tick,
              path: nextPath,
            });

            if (receiver.hasInternet && decoded.type !== MessageType.GATEWAY_ACK) {
              this._handleGatewayArrival(
                receiver,
                msgId,
                nextPath,
                receiver.bulkPayloads.has(msgId) || !item.hasBulk
              );
            }
          }

          // 3. BLE-Triggered On-Demand Wi-Fi Direct Bulk Batch Handoff
          const needsBulkFromSender =
            decoded.hasBulkWifi &&
            sender.bulkPayloads.has(msgId) &&
            !receiver.bulkPayloads.has(msgId) &&
            receiver.lastPolicy.allowWifiDirectHandoff;

          if (
            needsBulkFromSender &&
            distM(sender, receiver) <= this.wifiDirectRangeM &&
            sender.wifiBusyUntilTick < this.tick &&
            receiver.wifiBusyUntilTick < this.tick
          ) {
            // Pull all missing bulk bundles in ONE Wi-Fi Direct session before tearing down!
            let totalBytes = 0;
            const syncedIds = [];
            for (const [bulkId, rawBundle] of sender.bulkPayloads.entries()) {
              if (receiver.bulkPayloads.has(bulkId)) continue;
              if (receiver.ackedIds.has(bulkId) && !receiver.hasInternet) continue;
              const decodedItems = decodeWifiBundle(rawBundle, { requireSignature: true });
              if (decodedItems.length === 0) continue;
              this.metrics.cryptoVerifiedBundles += decodedItems.length;
              receiver.bulkPayloads.set(bulkId, rawBundle);
              totalBytes += rawBundle.length;
              syncedIds.push(bulkId);
              const qEntry = receiver.queue.get(bulkId);
              if (qEntry) {
                qEntry.bulkDelivered = true;
                qEntry.beaconBytes = encodeBeacon({
                  ...qEntry.beacon,
                  flags: qEntry.beacon.flags | Flags.HAS_BULK_WIFI,
                });
                qEntry.beacon = decodeBeacon(qEntry.beaconBytes);
              }
              if (receiver.hasInternet) {
                const path = qEntry ? qEntry.path : [sender.id, receiver.id];
                this._handleGatewayArrival(receiver, bulkId, path, true);
              }
            }

            if (syncedIds.length > 0) {
              const durationTicks = 2; // Fast Android 10+ passphrase join + TCP batch transfer + teardown
              sender.wifiBusyUntilTick = this.tick + durationTicks;
              receiver.wifiBusyUntilTick = this.tick + durationTicks;
              this.metrics.wifiHandshakesInitiated += 1;
              this.metrics.wifiBytesTransferred += totalBytes;
              this.metrics.wifiTeardowns += 1;

              this.activeWifiSessions.push({
                fromId: sender.id,
                toId: receiver.id,
                messageId: msgId,
                bytes: totalBytes,
                itemCount: syncedIds.length,
                startedAtTick: this.tick,
                expiresAtTick: this.tick + durationTicks,
              });

              this._log(
                'WIFI_DIRECT_XFER',
                `BLE woke Wi-Fi Direct ${sender.id} -> ${receiver.id} (${syncedIds.length} bundle(s), ${(totalBytes / 1024).toFixed(1)} KB) then tore down`,
                { messageId: msgId, from: sender.id, to: receiver.id, itemCount: syncedIds.length }
              );
            }
          }
        }
      }
    }

    // 4. Always-on Wi-Fi Direct baseline peer discovery energy + transfer for naive strategy
    for (const node of this.nodes) {
      if (node.batteryPct <= 0) continue;
      const wifiActive = node.wifiBusyUntilTick >= this.tick;
      const eMah = computeTickEnergyMah({
        bleAdvertisingActive: Boolean(node.lastPolicy?.bleAdvertisingActive),
        bleScanningActive: Boolean(node.lastPolicy?.bleScanningActive),
        wifiDirectAlwaysScanning: Boolean(node.lastPolicy?.wifiDirectAlwaysScanning),
        wifiDirectTransferActive: wifiActive,
      });
      node.energyConsumedMah += eMah;
      node.batteryMahRemaining = Math.max(0, node.batteryMahRemaining - eMah);
      node.batteryPct = Number(((node.batteryMahRemaining / BATTERY_CAPACITY_MAH) * 100).toFixed(3));
      if (!node.hasInternet) {
        node.gatewayPredictability = Math.max(0.02, node.gatewayPredictability * 0.9985);
      }
      this.metrics.totalEnergyMah += eMah;
    }

    if (this.tick === 1 || this.tick % 5 === 0) {
      const s = this.getSummaryMetrics();
      this.telemetryHistory.push({
        tick: this.tick,
        avgBatteryPct: s.avgBatteryPct,
        sosPdrPct: s.sosPdrPct,
        avgPredictability: s.avgGatewayPredictability,
      });
      if (this.telemetryHistory.length > 90) {
        this.telemetryHistory.shift();
      }
    }
  }

  /**
   * Ingest a real emergency alert + ECDSA-signed MMBD bundle uploaded from an Android phone
   * (or field gateway) over HTTP `/api/gateway/ingest`.
   */
  ingestExternalGatewayUpload({ beaconHex, bundleBase64 = null, deviceLabel = 'Android-Field-Node' }) {
    if (typeof beaconHex !== 'string' || beaconHex.length !== 48) {
      throw new Error('beaconHex must be a 48-character hex string (24 bytes)');
    }
    const beaconBytes = fromHex(beaconHex);
    const decoded = decodeBeacon(beaconBytes);

    let signatureVerified = false;
    let mediaPreview = null;
    let notePreview = null;
    let bulkBytes = 0;

    if (bundleBase64) {
      const rawBundle = new Uint8Array(Buffer.from(bundleBase64, 'base64'));
      bulkBytes = rawBundle.length;
      const items = decodeWifiBundle(rawBundle, { requireSignature: true });
      if (items.length > 0) {
        signatureVerified = items.every((it) => it.signatureVerified);
        const first = items[0];
        const p = first.payload;
        if (first.kind === 0) {
          notePreview = new TextDecoder().decode(p);
        } else if (first.kind === 2) {
          const isJpeg = p.length >= 3 && p[0] === 0xff && p[1] === 0xd8 && p[2] === 0xff;
          const isWebp =
            p.length >= 12 &&
            p[0] === 0x52 &&
            p[1] === 0x49 &&
            p[2] === 0x46 &&
            p[3] === 0x46;
          if (isJpeg || isWebp) {
            const mime = isJpeg ? 'image/jpeg' : 'image/webp';
            mediaPreview = {
              mime,
              bytes: p.length,
              dataUrl: `data:${mime};base64,${Buffer.from(p).toString('base64')}`,
            };
          } else {
            notePreview = `[Binary photo payload: ${p.length} bytes]`;
          }
        } else if (first.kind === 1) {
          mediaPreview = {
            mime: 'audio/mp4',
            bytes: p.length,
            dataUrl: `data:audio/mp4;base64,${Buffer.from(p).toString('base64')}`,
          };
        }
      }
    }

    const fieldId = `FIELD-${decoded.senderTag.toString(16).toUpperCase().padStart(4, '0')}`;
    const mappedX = Math.max(
      90,
      Math.min(WORLD_WIDTH_M - 180, (decoded.lon - BASE_LON) * METERS_PER_DEG_LON)
    );
    const mappedY = Math.max(
      90,
      Math.min(WORLD_HEIGHT_M - 90, (decoded.lat - BASE_LAT) * METERS_PER_DEG_LAT)
    );
    let fieldNode = this.nodes.find((n) => n.id === fieldId);
    if (!fieldNode) {
      fieldNode = this._addNode({
        id: fieldId,
        role: 'CITIZEN',
        x: Number.isFinite(mappedX) ? mappedX : 280,
        y: Number.isFinite(mappedY) ? mappedY : 380,
        speedMps: 0,
        batteryPct: decoded.batteryPct,
      });
      fieldNode.senderTag = decoded.senderTag;
      fieldNode.liveDeviceLabel = deviceLabel;
    } else {
      fieldNode.batteryPct = decoded.batteryPct;
    }

    const gatewayNode = this.nodes.find((n) => n.hasInternet) ?? this.nodes[0];
    const messageIdHex = '0x' + decoded.messageId.toString(16).padStart(8, '0');
    this.packetsRegistry.set(decoded.messageId, {
      messageId: decoded.messageId,
      originNodeId: `${fieldId} (${deviceLabel})`,
      type: decoded.type,
      typeName: decoded.typeName,
      priority: decoded.priority,
      waterDepthCm: decoded.waterDepthCm,
      peopleCount: decoded.peopleCount,
      hasBulk: Boolean(bundleBase64),
      bulkBytes,
      createdTick: this.tick,
      hex: beaconHex,
      deliveredToGatewayTick: this.tick,
      deliveredLatencySec: 0,
      bulkDeliveredToGatewayTick: bundleBase64 ? this.tick : null,
      deliveryHops: 1,
      deliveryPath: [fieldId, gatewayNode?.id ?? 'GW-HQ'],
      ackedByOriginTick: this.tick,
      reachedNodes: new Set([fieldId, gatewayNode?.id ?? 'GW-HQ']),
      signatureVerified,
      mediaPreview,
      notePreview,
      isLiveDevice: true,
    });
    this.metrics.gatewayUploads += 1;
    if (signatureVerified) {
      this.metrics.cryptoSignedBundles += 1;
      this.metrics.cryptoVerifiedBundles += 1;
    }

    const ackId = this.nextMsgId >>> 0;
    this.nextMsgId += 1;
    const gwCoords = gatewayNode ? xyToLatLon(gatewayNode.x, gatewayNode.y) : { lat: decoded.lat, lon: decoded.lon };
    const ackBytes = encodeBeacon({
      type: MessageType.GATEWAY_ACK,
      priority: DEFAULT_PRIORITY[MessageType.GATEWAY_ACK],
      flags: Flags.IS_GATEWAY,
      messageId: ackId,
      senderTag: gatewayNode?.senderTag ?? 0x9001,
      hopCount: 0,
      maxHops: 14,
      lat: gwCoords.lat,
      lon: gwCoords.lon,
      waterDepthCm: 0,
      batteryPct: 100,
      peopleCount: 0,
      ackTargetMessageId: decoded.messageId,
    });

    this._log(
      'LIVE_GATEWAY_INGEST',
      `${deviceLabel} (${fieldId}) uploaded ${decoded.typeName} ${messageIdHex} (ECDSA=${signatureVerified})`,
      { messageId: decoded.messageId, deviceLabel }
    );

    return {
      ok: true,
      messageIdHex,
      signatureVerified,
      ackBeaconHex: toHex(ackBytes),
      mediaPreview: mediaPreview ? { mime: mediaPreview.mime, bytes: mediaPreview.bytes } : null,
      notePreview,
    };
  }

  advance(seconds) {
    for (let i = 0; i < seconds; i++) {
      this.step();
    }
  }

  getSummaryMetrics() {
    const packets = Array.from(this.packetsRegistry.values());
    const totalAlerts = packets.length;
    const delivered = packets.filter((p) => p.deliveredToGatewayTick !== null);
    const sosAlerts = packets.filter(
      (p) => p.type === MessageType.SOS_CRITICAL || p.type === MessageType.MEDICAL_URGENT
    );
    const sosDelivered = sosAlerts.filter((p) => p.deliveredToGatewayTick !== null);
    const latencies = delivered.map((p) => p.deliveredLatencySec).sort((a, b) => a - b);
    const sosLatencies = sosDelivered.map((p) => p.deliveredLatencySec).sort((a, b) => a - b);
    const avgBatteryPct =
      this.nodes.reduce((acc, n) => acc + n.batteryPct, 0) / Math.max(1, this.nodes.length);
    const depletedNodes = this.nodes.filter((n) => n.batteryPct <= 0).length;

    const percentile = (arr, p) => {
      if (arr.length === 0) return null;
      const idx = Math.min(arr.length - 1, Math.floor((arr.length - 1) * p));
      return arr[idx];
    };

    const avgEnergyPerNodeMah = this.metrics.totalEnergyMah / Math.max(1, this.nodes.length);
    const estimatedSurvivalHours =
      this.tick > 0 && avgEnergyPerNodeMah > 0
        ? Number((((BATTERY_CAPACITY_MAH * 0.75) / (avgEnergyPerNodeMah / (this.tick / 3600)))).toFixed(1))
        : null;

    const avgGatewayPredictability = Number(
      (
        this.nodes.reduce((acc, n) => acc + (n.gatewayPredictability ?? 0), 0) /
        Math.max(1, this.nodes.length)
      ).toFixed(3)
    );

    return {
      tick: this.tick,
      strategy: this.strategy,
      scenario: this.scenario,
      totalAlerts,
      deliveredAlerts: delivered.length,
      pdrPct: totalAlerts ? Number(((delivered.length / totalAlerts) * 100).toFixed(1)) : 0,
      sosTotal: sosAlerts.length,
      sosDelivered: sosDelivered.length,
      sosPdrPct: sosAlerts.length ? Number(((sosDelivered.length / sosAlerts.length) * 100).toFixed(1)) : 0,
      medianLatencySec: percentile(latencies, 0.5),
      p95SosLatencySec: percentile(sosLatencies, 0.95),
      avgBatteryPct: Number(avgBatteryPct.toFixed(2)),
      avgGatewayPredictability,
      depletedNodes,
      avgEnergyPerNodeMah: Number(avgEnergyPerNodeMah.toFixed(2)),
      estimatedSurvivalHours,
      bleFramesSent: this.metrics.bleFramesSent,
      bleFramesSuppressedByCache: this.metrics.bleFramesSuppressedByCache,
      wifiHandshakesInitiated: this.metrics.wifiHandshakesInitiated,
      wifiBytesTransferred: this.metrics.wifiBytesTransferred,
      gatewayUploads: this.metrics.gatewayUploads,
      gatewayAcksPropagated: this.metrics.gatewayAcksPropagated,
      cryptoSignedBundles: this.metrics.cryptoSignedBundles,
      cryptoVerifiedBundles: this.metrics.cryptoVerifiedBundles,
    };
  }

  getSnapshot() {
    return {
      tick: this.tick,
      world: { widthM: WORLD_WIDTH_M, heightM: WORLD_HEIGHT_M, bleRangeM: this.bleRangeM, wifiDirectRangeM: this.wifiDirectRangeM },
      scenario: this.scenario,
      strategy: this.strategy,
      floodZones: this.floodZones,
      nodes: this.nodes.map((n) => ({
        id: n.id,
        role: n.role,
        x: Number(n.x.toFixed(1)),
        y: Number(n.y.toFixed(1)),
        batteryPct: Number(n.batteryPct.toFixed(2)),
        tier: n.lastPolicy?.tier ?? 'IDLE',
        bleAdvertisingActive: Boolean(n.lastPolicy?.bleAdvertisingActive),
        bleScanningActive: Boolean(n.lastPolicy?.bleScanningActive),
        wifiActive: n.wifiBusyUntilTick >= this.tick || Boolean(n.lastPolicy?.wifiDirectAlwaysScanning),
        hasInternet: n.hasInternet,
        hasActiveLocalSos: n.hasActiveLocalSos,
        queueSize: n.queue.size,
        bulkCount: n.bulkPayloads.size,
      })),
      activeBlePulses: this.activeBlePulses,
      activeWifiSessions: this.activeWifiSessions,
      packets: Array.from(this.packetsRegistry.values()).map((p) => ({
        messageIdHex: '0x' + p.messageId.toString(16).padStart(8, '0'),
        originNodeId: p.originNodeId,
        typeName: p.typeName,
        priority: p.priority,
        waterDepthCm: p.waterDepthCm,
        peopleCount: p.peopleCount,
        hasBulk: p.hasBulk,
        bulkBytes: p.bulkBytes,
        createdTick: p.createdTick,
        deliveredToGatewayTick: p.deliveredToGatewayTick,
        deliveredLatencySec: p.deliveredLatencySec,
        deliveryHops: p.deliveryHops,
        deliveryPath: p.deliveryPath,
        ackedByOriginTick: p.ackedByOriginTick,
        reachedCount: p.reachedNodes.size,
        cryptoSigned: p.hasBulk || Boolean(p.signatureVerified),
        signatureVerified: Boolean(p.signatureVerified),
        isLiveDevice: Boolean(p.isLiveDevice),
        mediaPreview: p.mediaPreview ?? null,
        notePreview: p.notePreview ?? null,
        hex: p.hex,
      })),
      telemetryHistory: this.telemetryHistory,
      summary: this.getSummaryMetrics(),
      eventLog: this.eventLog.slice(0, 35),
    };
  }
}
