import crypto from 'node:crypto';

/**
 * ECDSA P-256 (prime256v1 / secp256r1) identity & signature utility.
 * Produces standard X.509 SPKI DER public keys and SHA256withECDSA ASN.1 DER signatures
 * interoperable with Android / Java JCA (`com.monsoonmesh.protocol.MeshCrypto`).
 */

export function deriveSenderTag(spkiPublicKeyDer) {
  const hash = crypto.createHash('sha256').update(spkiPublicKeyDer).digest();
  return ((hash[0] << 8) | hash[1]) & 0xffff;
}

export function generateIdentity() {
  const { publicKey, privateKey } = crypto.generateKeyPairSync('ec', {
    namedCurve: 'prime256v1',
    publicKeyEncoding: { type: 'spki', format: 'der' },
    privateKeyEncoding: { type: 'pkcs8', format: 'der' },
  });
  const publicKeyDer = new Uint8Array(publicKey);
  const privateKeyDer = new Uint8Array(privateKey);
  return {
    publicKeyDer,
    privateKeyDer,
    senderTag: deriveSenderTag(publicKeyDer),
  };
}

/**
 * Canonical immutable byte sequence covered by the ECDSA P-256 signature.
 * Excludes mutable hopCount, HAS_BULK_WIFI bit, and link-layer CRC-16 so signatures
 * remain valid across multi-hop relays.
 */
export function buildCanonicalSignPayload(beaconBytes, kind, payload) {
  if (!(beaconBytes instanceof Uint8Array) || beaconBytes.length !== 24) {
    throw new Error('beaconBytes must be 24 bytes');
  }
  const out = new Uint8Array(17 + 1 + 4 + payload.length);
  const view = new DataView(out.buffer);
  out[0] = beaconBytes[0]; // version + type
  out[1] = beaconBytes[1] & 0xfe; // priority + immutable flags (clear mutable HAS_BULK_WIFI bit 0)
  out.set(beaconBytes.slice(2, 8), 2); // messageId (4B) + senderTag (2B)
  out.set(beaconBytes.slice(9, 17), 8); // lat (3B) + lon (3B) + waterDepthCm (2B)
  out[16] = beaconBytes[17] & 0x0f; // peopleCount (ignore battery bucket changes)
  out[17] = kind & 0xff;
  view.setUint32(18, payload.length, false);
  out.set(payload, 22);
  return out;
}

export function signBundleItem(identity, beaconBytes, kind, payload) {
  const canonical = buildCanonicalSignPayload(beaconBytes, kind, payload);
  const privKey = crypto.createPrivateKey({
    key: Buffer.from(identity.privateKeyDer),
    format: 'der',
    type: 'pkcs8',
  });
  const sig = crypto.sign('sha256', Buffer.from(canonical), privKey);
  return new Uint8Array(sig);
}

export function verifyBundleItemSignature(beaconBytes, kind, payload, publicKeyDer, signatureDer) {
  if (!publicKeyDer || !signatureDer || publicKeyDer.length === 0 || signatureDer.length === 0) {
    return { valid: false, reason: 'Missing signature or public key' };
  }
  const expectedTag = deriveSenderTag(publicKeyDer);
  const packetTag = ((beaconBytes[6] << 8) | beaconBytes[7]) & 0xffff;
  if (expectedTag !== packetTag) {
    return {
      valid: false,
      reason: `Sender tag mismatch: key tag=0x${expectedTag.toString(16)}, packet=0x${packetTag.toString(16)}`,
    };
  }
  const canonical = buildCanonicalSignPayload(beaconBytes, kind, payload);
  try {
    const pubKey = crypto.createPublicKey({
      key: Buffer.from(publicKeyDer),
      format: 'der',
      type: 'spki',
    });
    const ok = crypto.verify('sha256', Buffer.from(canonical), pubKey, Buffer.from(signatureDer));
    return ok ? { valid: true, senderTag: expectedTag } : { valid: false, reason: 'Invalid ECDSA signature' };
  } catch (err) {
    return { valid: false, reason: `Malformed key/signature: ${err.message}` };
  }
}
