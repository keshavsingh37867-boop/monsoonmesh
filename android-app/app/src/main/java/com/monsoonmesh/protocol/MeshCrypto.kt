package com.monsoonmesh.protocol

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec

/**
 * ECDSA P-256 (secp256r1 / SHA256withECDSA) cryptographic identity & anti-spoofing verification.
 * Uses AndroidKeyStore when running on device, and pure JCA software keys in JVM unit tests.
 * Wire-compatible with `simulator/src/crypto.mjs`.
 */
object MeshCrypto {

    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val KEYSTORE_ALIAS = "monsoonmesh_node_ecdsa_p256"

    data class Identity(
        val privateKey: PrivateKey,
        val publicKeyDer: ByteArray,
        val senderTag: Int
    )

    data class VerificationResult(
        val valid: Boolean,
        val senderTag: Int = 0,
        val reason: String? = null
    )

    fun deriveSenderTag(spkiPublicKeyDer: ByteArray): Int {
        val digest = MessageDigest.getInstance("SHA-256").digest(spkiPublicKeyDer)
        return (((digest[0].toInt() and 0xFF) shl 8) or (digest[1].toInt() and 0xFF)) and 0xFFFF
    }

    fun generateSoftwareIdentity(): Identity {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"))
        val pair: KeyPair = kpg.generateKeyPair()
        val pubDer = pair.public.encoded
        return Identity(
            privateKey = pair.private,
            publicKeyDer = pubDer,
            senderTag = deriveSenderTag(pubDer)
        )
    }

    /**
     * Load or generate a hardware-backed ECDSA P-256 keypair inside AndroidKeyStore when available,
     * falling back to an in-memory software EC identity on environments without KeyStore.
     */
    fun getOrCreateAndroidIdentity(): Identity {
        return runCatching {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (!ks.containsAlias(KEYSTORE_ALIAS)) {
                val specClass = Class.forName("android.security.keystore.KeyGenParameterSpec\$Builder")
                val purposes = 4 or 8 // KeyProperties.PURPOSE_SIGN | PURPOSE_VERIFY
                val builder = specClass.getConstructor(String::class.java, Int::class.javaPrimitiveType)
                    .newInstance(KEYSTORE_ALIAS, purposes)
                specClass.getMethod("setDigests", Array<String>::class.java)
                    .invoke(builder, arrayOf("SHA-256"))
                specClass.getMethod(
                    "setAlgorithmParameterSpec",
                    java.security.spec.AlgorithmParameterSpec::class.java
                ).invoke(builder, ECGenParameterSpec("secp256r1"))
                val spec = specClass.getMethod("build").invoke(builder)
                    as java.security.spec.AlgorithmParameterSpec
                val kpg = KeyPairGenerator.getInstance("EC", ANDROID_KEYSTORE)
                kpg.initialize(spec)
                kpg.generateKeyPair()
            }
            val entry = ks.getEntry(KEYSTORE_ALIAS, null) as KeyStore.PrivateKeyEntry
            val pubDer = entry.certificate.publicKey.encoded
            Identity(
                privateKey = entry.privateKey,
                publicKeyDer = pubDer,
                senderTag = deriveSenderTag(pubDer)
            )
        }.getOrElse {
            generateSoftwareIdentity()
        }
    }

    /**
     * Canonical immutable byte slice covered by ECDSA signature:
     * excludes mutable hopCount, HAS_BULK_WIFI bit, battery bucket, and link-layer CRC-16.
     */
    fun buildCanonicalSignPayload(
        beaconBytes: ByteArray,
        kind: PacketCodec.BundlePayloadKind,
        payload: ByteArray
    ): ByteArray {
        require(beaconBytes.size == PacketCodec.BLE_PACKET_BYTES) {
            "beaconBytes must be 24 bytes"
        }
        val buf = ByteBuffer.allocate(17 + 1 + 4 + payload.size).order(ByteOrder.BIG_ENDIAN)
        buf.put(beaconBytes[0]) // version + type
        buf.put((beaconBytes[1].toInt() and 0xFE).toByte()) // priority + immutable flags
        buf.put(beaconBytes, 2, 6) // messageId (4B) + senderTag (2B)
        buf.put(beaconBytes, 9, 8) // lat (3B) + lon (3B) + waterDepthCm (2B)
        buf.put((beaconBytes[17].toInt() and 0x0F).toByte()) // peopleCount
        buf.put(kind.code.toByte())
        buf.putInt(payload.size)
        buf.put(payload)
        return buf.array()
    }

    fun signBundleItem(
        identity: Identity,
        beaconBytes: ByteArray,
        kind: PacketCodec.BundlePayloadKind,
        payload: ByteArray
    ): ByteArray {
        val canonical = buildCanonicalSignPayload(beaconBytes, kind, payload)
        val signer = Signature.getInstance("SHA256withECDSA")
        signer.initSign(identity.privateKey)
        signer.update(canonical)
        return signer.sign()
    }

    fun verifyBundleItemSignature(
        beaconBytes: ByteArray,
        kind: PacketCodec.BundlePayloadKind,
        payload: ByteArray,
        publicKeyDer: ByteArray?,
        signatureDer: ByteArray?
    ): VerificationResult {
        if (publicKeyDer == null || signatureDer == null || publicKeyDer.isEmpty() || signatureDer.isEmpty()) {
            return VerificationResult(valid = false, reason = "Missing signature or public key")
        }
        val expectedTag = deriveSenderTag(publicKeyDer)
        val packetTag = ((beaconBytes[6].toInt() and 0xFF) shl 8) or (beaconBytes[7].toInt() and 0xFF)
        if (expectedTag != packetTag) {
            return VerificationResult(
                valid = false,
                reason = "Sender tag mismatch: key=0x%04x packet=0x%04x".format(expectedTag, packetTag)
            )
        }
        return runCatching {
            val pubKey = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(publicKeyDer))
            val canonical = buildCanonicalSignPayload(beaconBytes, kind, payload)
            val verifier = Signature.getInstance("SHA256withECDSA")
            verifier.initVerify(pubKey)
            verifier.update(canonical)
            if (verifier.verify(signatureDer)) {
                VerificationResult(valid = true, senderTag = expectedTag)
            } else {
                VerificationResult(valid = false, reason = "Invalid ECDSA signature")
            }
        }.getOrElse { err ->
            VerificationResult(valid = false, reason = "Malformed key or signature: ${err.message}")
        }
    }
}
