/**
 * MonsoonMesh 24-byte Compact BLE Advertising Wire Codec & Wi-Fi Direct Bundle Framing.
 * Matches Android Kotlin `com.monsoonmesh.protocol.PacketCodec` byte-for-byte.
 */

import { signBundleItem, verifyBundleItemSignature } from './crypto.mjs';

export const PROTOCOL_VERSION = 1;
export const BUNDLE_VERSION_LEGACY = 1;
export const BUNDLE_VERSION_SIGNED = 2;
export const BLE_PACKET_BYTES = 24;
export const SERVICE_UUID_16 = 0xfd7a;
export const DEFAULT_WIFI_TCP_PORT = 8988;

export const MessageType = Object.freeze({
  SOS_CRITICAL: 0,
  MEDICAL_URGENT: 1,
  FLOOD_ALERT: 2,
  RESCUE_BEACON: 3,
  GATEWAY_ACK: 4,
  HEARTBEAT: 5,
});

export const MessageTypeNames = Object.freeze([
  'SOS_CRITICAL',
  'MEDICAL_URGENT',
  'FLOOD_ALERT',
  'RESCUE_BEACON',
  'GATEWAY_ACK',
  'HEARTBEAT',
]);

export const DEFAULT_PRIORITY = Object.freeze({
  [MessageType.SOS_CRITICAL]: 15,
  [MessageType.MEDICAL_URGENT]: 12,
  [MessageType.FLOOD_ALERT]: 9,
  [MessageType.GATEWAY_ACK]: 8,
  [MessageType.RESCUE_BEACON]: 6,
  [MessageType.HEARTBEAT]: 1,
});

export const Flags = Object.freeze({
  HAS_BULK_WIFI: 0x01,
  IS_GATEWAY: 0x02,
  NEEDS_MEDICAL: 0x04,
  ACK_REQUESTED: 0x08,
});

const MAX_INT24 = 8388607; // 2^23 - 1

function clampInt(value, min, max) {
  return Math.max(min, Math.min(max, Math.round(value)));
}

/**
 * CRC-16/CCITT-FALSE (poly 0x1021, init 0xFFFF).
 * @param {Uint8Array} bytes
 * @param {number} [length]
 * @returns {number} uint16
 */
export function crc16Ccitt(bytes, length = bytes.length) {
  let crc = 0xffff;
  for (let i = 0; i < length; i++) {
    crc ^= bytes[i] << 8;
    for (let bit = 0; bit < 8; bit++) {
      if ((crc & 0x8000) !== 0) {
        crc = ((crc << 1) ^ 0x1021) & 0xffff;
      } else {
        crc = (crc << 1) & 0xffff;
      }
    }
  }
  return crc & 0xffff;
}

/**
 * CRC-32/ISO-HDLC for Wi-Fi Direct bulk bundle verification.
 * @param {Uint8Array} bytes
 * @returns {number} uint32
 */
export function crc32(bytes) {
  let crc = 0xffffffff;
  for (let i = 0; i < bytes.length; i++) {
    crc ^= bytes[i];
    for (let b = 0; b < 8; b++) {
      const mask = -(crc & 1);
      crc = (crc >>> 1) ^ (0xedb88320 & mask);
    }
  }
  return (crc ^ 0xffffffff) >>> 0;
}

function writeInt24BE(view, offset, value) {
  const v = value & 0xffffff;
  view.setUint8(offset, (v >>> 16) & 0xff);
  view.setUint8(offset + 1, (v >>> 8) & 0xff);
  view.setUint8(offset + 2, v & 0xff);
}

function readInt24BE(view, offset) {
  let raw =
    (view.getUint8(offset) << 16) |
    (view.getUint8(offset + 1) << 8) |
    view.getUint8(offset + 2);
  if ((raw & 0x800000) !== 0) {
    raw |= ~0xffffff;
  }
  return raw;
}

export function quantizeLat(lat) {
  const clamped = Math.max(-90, Math.min(90, lat));
  return clampInt((clamped / 90.0) * MAX_INT24, -MAX_INT24, MAX_INT24);
}

export function dequantizeLat(q) {
  return (q / MAX_INT24) * 90.0;
}

export function quantizeLon(lon) {
  const clamped = Math.max(-180, Math.min(180, lon));
  return clampInt((clamped / 180.0) * MAX_INT24, -MAX_INT24, MAX_INT24);
}

export function dequantizeLon(q) {
  return (q / MAX_INT24) * 180.0;
}

/**
 * Encode a MonsoonMesh packet into a 24-byte Uint8Array suitable for BLE Service Data.
 * @param {object} pkt
 * @returns {Uint8Array}
 */
export function encodeBeacon(pkt) {
  const type = pkt.type ?? MessageType.SOS_CRITICAL;
  if (type < 0 || type > 5) {
    throw new RangeError(`Invalid message type: ${type}`);
  }
  const priority = clampInt(pkt.priority ?? DEFAULT_PRIORITY[type] ?? 0, 0, 15);
  const flags = (pkt.flags ?? 0) & 0x0f;
  const messageId = (pkt.messageId >>> 0);
  const senderTag = (pkt.senderTag ?? 0) & 0xffff;
  const hopCount = clampInt(pkt.hopCount ?? 0, 0, 15);
  const maxHops = clampInt(pkt.maxHops ?? 8, 1, 15);
  const latQ = quantizeLat(pkt.lat ?? 0);
  const lonQ = quantizeLon(pkt.lon ?? 0);
  const waterDepthCm = clampInt(pkt.waterDepthCm ?? 0, 0, 65535);
  const batteryPct = pkt.batteryPct ?? 100;
  const batteryBucket = clampInt((batteryPct / 100.0) * 15.0, 0, 15);
  const peopleCount = clampInt(pkt.peopleCount ?? 0, 0, 15);

  let aux32 = 0;
  if (type === MessageType.GATEWAY_ACK) {
    aux32 = (pkt.ackTargetMessageId ?? 0) >>> 0;
  } else if ((flags & Flags.HAS_BULK_WIFI) !== 0) {
    const groupCode = (pkt.wifiGroupCode ?? 0) & 0xffff;
    const tcpPort = (pkt.wifiTcpPort ?? DEFAULT_WIFI_TCP_PORT) & 0xffff;
    aux32 = ((groupCode << 16) | tcpPort) >>> 0;
  } else {
    aux32 = (pkt.aux32 ?? 0) >>> 0;
  }

  const buf = new Uint8Array(BLE_PACKET_BYTES);
  const view = new DataView(buf.buffer);

  view.setUint8(0, ((PROTOCOL_VERSION & 0x0f) << 4) | (type & 0x0f));
  view.setUint8(1, ((priority & 0x0f) << 4) | flags);
  view.setUint32(2, messageId, false);
  view.setUint16(6, senderTag, false);
  view.setUint8(8, ((maxHops & 0x0f) << 4) | (hopCount & 0x0f));
  writeInt24BE(view, 9, latQ);
  writeInt24BE(view, 12, lonQ);
  view.setUint16(15, waterDepthCm, false);
  view.setUint8(17, ((batteryBucket & 0x0f) << 4) | (peopleCount & 0x0f));
  view.setUint32(18, aux32, false);

  const crc = crc16Ccitt(buf, 22);
  view.setUint16(22, crc, false);
  return buf;
}

/**
 * Decode a 24-byte BLE frame and verify version + CRC-16.
 * @param {Uint8Array} buf
 * @returns {object}
 */
export function decodeBeacon(buf) {
  if (!(buf instanceof Uint8Array) || buf.length !== BLE_PACKET_BYTES) {
    throw new Error(`Expected ${BLE_PACKET_BYTES}-byte frame, got ${buf?.length}`);
  }
  const view = new DataView(buf.buffer, buf.byteOffset, buf.byteLength);
  const expectedCrc = crc16Ccitt(buf, 22);
  const actualCrc = view.getUint16(22, false);
  if (expectedCrc !== actualCrc) {
    throw new Error(
      `CRC mismatch: expected 0x${expectedCrc.toString(16)}, got 0x${actualCrc.toString(16)}`
    );
  }

  const versionAndType = view.getUint8(0);
  const version = (versionAndType >>> 4) & 0x0f;
  if (version !== PROTOCOL_VERSION) {
    throw new Error(`Unsupported protocol version: ${version}`);
  }
  const type = versionAndType & 0x0f;
  if (type > MessageType.HEARTBEAT) {
    throw new Error(`Unknown message type: ${type}`);
  }

  const flagsByte = view.getUint8(1);
  const priority = (flagsByte >>> 4) & 0x0f;
  const flags = flagsByte & 0x0f;
  const messageId = view.getUint32(2, false);
  const senderTag = view.getUint16(6, false);
  const hopByte = view.getUint8(8);
  const maxHops = (hopByte >>> 4) & 0x0f;
  const hopCount = hopByte & 0x0f;
  const lat = dequantizeLat(readInt24BE(view, 9));
  const lon = dequantizeLon(readInt24BE(view, 12));
  const waterDepthCm = view.getUint16(15, false);
  const batPeople = view.getUint8(17);
  const batteryBucket = (batPeople >>> 4) & 0x0f;
  const batteryPct = Math.round((batteryBucket / 15.0) * 100);
  const peopleCount = batPeople & 0x0f;
  const aux32 = view.getUint32(18, false);

  const decoded = {
    version,
    type,
    typeName: MessageTypeNames[type],
    priority,
    flags,
    hasBulkWifi: (flags & Flags.HAS_BULK_WIFI) !== 0,
    isGateway: (flags & Flags.IS_GATEWAY) !== 0,
    needsMedical: (flags & Flags.NEEDS_MEDICAL) !== 0,
    ackRequested: (flags & Flags.ACK_REQUESTED) !== 0,
    messageId,
    senderTag,
    hopCount,
    maxHops,
    lat: Number(lat.toFixed(6)),
    lon: Number(lon.toFixed(6)),
    waterDepthCm,
    batteryBucket,
    batteryPct,
    peopleCount,
    aux32,
    crc16: actualCrc,
  };

  if (type === MessageType.GATEWAY_ACK) {
    decoded.ackTargetMessageId = aux32;
  } else if (decoded.hasBulkWifi) {
    decoded.wifiGroupCode = (aux32 >>> 16) & 0xffff;
    decoded.wifiTcpPort = aux32 & 0xffff;
  }

  return decoded;
}

export function withIncrementedHop(buf) {
  const pkt = decodeBeacon(buf);
  if (pkt.hopCount >= pkt.maxHops) {
    return null;
  }
  return encodeBeacon({
    ...pkt,
    hopCount: pkt.hopCount + 1,
  });
}

export function toHex(bytes) {
  return Array.from(bytes, (b) => b.toString(16).padStart(2, '0')).join('');
}

export function fromHex(hex) {
  if (hex.length % 2 !== 0) {
    throw new Error('Hex string must have even length');
  }
  const out = new Uint8Array(hex.length / 2);
  for (let i = 0; i < out.length; i++) {
    out[i] = parseInt(hex.slice(i * 2, i * 2 + 2), 16);
  }
  return out;
}

/**
 * Encode Wi-Fi Direct bulk transfer bundle.
 * Uses MMBD v2 signed envelopes when an ECDSA identity (or precomputed signature) is provided,
 * falling back to MMBD v1 only for unsigned legacy tests.
 */
export function encodeWifiBundle(items, identity = null) {
  const signedMode = Boolean(
    identity || items.some((it) => it.publicKeyDer && it.signatureDer)
  );
  const bundleVersion = signedMode ? BUNDLE_VERSION_SIGNED : BUNDLE_VERSION_LEGACY;

  const prepared = items.map((item) => {
    const header = item.beaconBytes ?? encodeBeacon(item.beacon);
    if (header.length !== BLE_PACKET_BYTES) {
      throw new Error('Bundle item header must be 24 bytes');
    }
    if (!signedMode) {
      return { header, kind: item.kind & 0xff, payload: item.payload };
    }
    const pubKey = item.publicKeyDer ?? identity.publicKeyDer;
    const sig =
      item.signatureDer ??
      signBundleItem(identity, header, item.kind & 0xff, item.payload);
    return {
      header,
      kind: item.kind & 0xff,
      pubKey,
      sig,
      payload: item.payload,
    };
  });

  let totalSize = 8;
  for (const item of prepared) {
    if (signedMode) {
      totalSize += 24 + 1 + 2 + item.pubKey.length + 2 + item.sig.length + 4 + item.payload.length + 4;
    } else {
      totalSize += 24 + 1 + 4 + item.payload.length + 4;
    }
  }

  const out = new Uint8Array(totalSize);
  const view = new DataView(out.buffer);
  out[0] = 0x4d; // M
  out[1] = 0x4d; // M
  out[2] = 0x42; // B
  out[3] = 0x44; // D
  view.setUint16(4, bundleVersion, false);
  view.setUint16(6, prepared.length, false);

  let offset = 8;
  for (const item of prepared) {
    out.set(item.header, offset);
    offset += 24;
    view.setUint8(offset, item.kind);
    offset += 1;
    if (signedMode) {
      view.setUint16(offset, item.pubKey.length, false);
      offset += 2;
      out.set(item.pubKey, offset);
      offset += item.pubKey.length;
      view.setUint16(offset, item.sig.length, false);
      offset += 2;
      out.set(item.sig, offset);
      offset += item.sig.length;
    }
    view.setUint32(offset, item.payload.length, false);
    offset += 4;
    out.set(item.payload, offset);
    offset += item.payload.length;
    view.setUint32(offset, crc32(item.payload), false);
    offset += 4;
  }
  return out;
}

export function decodeWifiBundle(bytes, { requireSignature = false } = {}) {
  if (bytes.length < 8) {
    throw new Error('Bundle too short');
  }
  if (bytes[0] !== 0x4d || bytes[1] !== 0x4d || bytes[2] !== 0x42 || bytes[3] !== 0x44) {
    throw new Error('Invalid MMBD magic header');
  }
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
  const version = view.getUint16(4, false);
  if (version !== BUNDLE_VERSION_LEGACY && version !== BUNDLE_VERSION_SIGNED) {
    throw new Error(`Unsupported bundle version: ${version}`);
  }
  if (requireSignature && version !== BUNDLE_VERSION_SIGNED) {
    throw new Error('Unsigned bundle rejected by security policy');
  }
  const signedMode = version === BUNDLE_VERSION_SIGNED;
  const count = view.getUint16(6, false);
  let offset = 8;
  const items = [];
  for (let i = 0; i < count; i++) {
    if (offset + 25 > bytes.length) {
      throw new Error('Truncated bundle item header');
    }
    const headerSlice = bytes.slice(offset, offset + 24);
    const beacon = decodeBeacon(headerSlice);
    offset += 24;
    const kind = view.getUint8(offset);
    offset += 1;

    let publicKeyDer = null;
    let signatureDer = null;
    let signatureVerified = false;
    if (signedMode) {
      if (offset + 4 > bytes.length) throw new Error('Truncated signature header');
      const pubLen = view.getUint16(offset, false);
      offset += 2;
      if (offset + pubLen + 2 > bytes.length) throw new Error('Truncated public key');
      publicKeyDer = bytes.slice(offset, offset + pubLen);
      offset += pubLen;
      const sigLen = view.getUint16(offset, false);
      offset += 2;
      if (offset + sigLen + 4 > bytes.length) throw new Error('Truncated signature');
      signatureDer = bytes.slice(offset, offset + sigLen);
      offset += sigLen;
    }

    if (offset + 4 > bytes.length) {
      throw new Error('Truncated bundle length');
    }
    const len = view.getUint32(offset, false);
    offset += 4;
    if (offset + len + 4 > bytes.length) {
      throw new Error('Truncated bundle payload');
    }
    const payload = bytes.slice(offset, offset + len);
    offset += len;
    const expectedCrc = view.getUint32(offset, false);
    offset += 4;
    const actualCrc = crc32(payload);
    if (expectedCrc !== actualCrc) {
      throw new Error(`Payload CRC32 mismatch at item ${i}`);
    }

    if (signedMode) {
      const check = verifyBundleItemSignature(
        headerSlice,
        kind,
        payload,
        publicKeyDer,
        signatureDer
      );
      if (!check.valid) {
        throw new Error(`ECDSA signature verification failed at item ${i}: ${check.reason}`);
      }
      signatureVerified = true;
    }

    items.push({
      beacon,
      beaconBytes: headerSlice,
      kind,
      payload,
      publicKeyDer,
      signatureDer,
      signatureVerified,
    });
  }
  return items;
}
