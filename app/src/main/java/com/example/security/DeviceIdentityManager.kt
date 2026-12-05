package com.example.security

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Base64
import com.example.persistence.DeviceIdentityEntity
import com.example.persistence.DeviceIdentityKeyStatuses
import com.example.persistence.DhootaDatabase
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.MGF1ParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource

/**
 * Immutable runtime view of this device's cryptographic identity.
 * Private keys remain inside the DeviceKeyBackend (AndroidKeyStore on device) and are never exposed
 * as raw byte arrays in Room, DataStore, or logs.
 */
data class DeviceIdentity(
    val nodeId: String,
    val signingPublicKeyBytes: ByteArray,
    val signingPublicKeyBase64: String,
    val signingKeyFingerprint: String,
    val encryptionPublicKeyBytes: ByteArray,
    val encryptionPublicKeyBase64: String,
    val encryptionKeyFingerprint: String,
    val createdAtMs: Long,
    val isHardwareBacked: Boolean
) {
    val shortFingerprint: String
        get() = signingKeyFingerprint.take(12).uppercase()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DeviceIdentity) return false
        return nodeId == other.nodeId &&
            signingKeyFingerprint == other.signingKeyFingerprint &&
            encryptionKeyFingerprint == other.encryptionKeyFingerprint &&
            createdAtMs == other.createdAtMs &&
            isHardwareBacked == other.isHardwareBacked
    }

    override fun hashCode(): Int {
        var result = nodeId.hashCode()
        result = 31 * result + signingKeyFingerprint.hashCode()
        result = 31 * result + encryptionKeyFingerprint.hashCode()
        result = 31 * result + createdAtMs.hashCode()
        result = 31 * result + isHardwareBacked.hashCode()
        return result
    }
}

sealed class IdentityLoadResult {
    data class Ready(val identity: DeviceIdentity) : IdentityLoadResult()

    /**
     * Persisted identity metadata exists, but the backing Keystore key material is missing,
     * permanently invalidated, or failed cryptographic self-check.
     * The app MUST NOT silently regenerate keys and impersonate the previous identity.
     */
    data class KeyInvalidated(
        val persistedNodeId: String,
        val persistedSigningFingerprint: String,
        val reason: String
    ) : IdentityLoadResult()

    /**
     * Keystore contains key material whose public key fingerprint does NOT match the persisted
     * device_identity record. Indicates key replacement or tampering.
     */
    data class KeyReplacedMismatch(
        val persistedNodeId: String,
        val persistedSigningFingerprint: String,
        val actualSigningFingerprint: String,
        val persistedEncryptionFingerprint: String,
        val actualEncryptionFingerprint: String
    ) : IdentityLoadResult()
}

data class KeyPairPublicMaterial(
    val signingPublicKeyBytes: ByteArray,
    val encryptionPublicKeyBytes: ByteArray,
    val isHardwareBacked: Boolean
)

/**
 * Pure JCA cryptographic helpers for DHOOTA M3 device identity, key encoding,
 * SHA-256 public key fingerprints, deterministic nodeId derivation, ECDSA P-256 verification,
 * and RSA-2048-OAEP-SHA256 wrapping.
 */
object DeviceIdentityCrypto {
    const val SIGNING_ALGORITHM = "SHA256withECDSA"
    const val KEY_WRAP_TRANSFORMATION = "RSA/ECB/OAEPWithSHA-256AndMGF1Padding"

    /**
     * Explicit OAEP parameters for cross-compatibility across Android Keystore (API 26–36)
     * and standard JVM JCA providers:
     * - Main digest: SHA-256
     * - MGF1 digest: SHA-1 (required by Android Keymaster 3.x–4.x on API 26–34 for
     *   RSA/ECB/OAEPWithSHA-256AndMGF1Padding; SHA-256 MGF1 digest configuration was only added
     *   to KeyGenParameterSpec in API 35).
     */
    val RSA_OAEP_PARAMS: OAEPParameterSpec = OAEPParameterSpec(
        "SHA-256",
        "MGF1",
        MGF1ParameterSpec.SHA1,
        PSource.PSpecified.DEFAULT
    )

    private val NODE_ID_DOMAIN_PREFIX = "dhoota-node-v2:".toByteArray(Charsets.UTF_8)

    fun sha256(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)

    fun sha256Hex(bytes: ByteArray): String =
        sha256(bytes).joinToString("") { "%02x".format(it) }

    fun computePublicKeyFingerprint(publicKeyBytes: ByteArray): String =
        sha256Hex(publicKeyBytes)

    /**
     * Derives an opaque, PII-free 16-char lowercase hex nodeId cryptographically bound to
     * the device's ECDSA P-256 signing public key (64 bits of collision resistance for local
     * offline mesh routing; full 256-bit fingerprint is stored and checked for trust).
     */
    fun deriveNodeId(signingPublicKeyBytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(NODE_ID_DOMAIN_PREFIX)
        digest.update(signingPublicKeyBytes)
        return digest.digest().take(8).joinToString("") { "%02x".format(it) }
    }

    fun validateNodeIdMatchesPublicKey(nodeId: String, signingPublicKeyBytes: ByteArray): Boolean {
        if (nodeId.isBlank() || signingPublicKeyBytes.isEmpty()) return false
        return constantTimeEquals(
            nodeId.toByteArray(Charsets.UTF_8),
            deriveNodeId(signingPublicKeyBytes).toByteArray(Charsets.UTF_8)
        )
    }

    fun encodeBase64(bytes: ByteArray): String =
        java.util.Base64.getEncoder().encodeToString(bytes)

    fun decodeBase64(encoded: String): ByteArray? = runCatching {
        java.util.Base64.getDecoder().decode(encoded)
    }.getOrNull()

    fun decodeEcPublicKey(x509Bytes: ByteArray): PublicKey? = runCatching {
        KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(x509Bytes))
    }.getOrNull()

    fun decodeRsaPublicKey(x509Bytes: ByteArray): PublicKey? = runCatching {
        KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(x509Bytes))
    }.getOrNull()

    fun verifyEcdsaSignature(
        signingPublicKeyBytes: ByteArray,
        canonicalPayload: ByteArray,
        signatureBytes: ByteArray
    ): Boolean {
        if (signingPublicKeyBytes.isEmpty() || canonicalPayload.isEmpty() || signatureBytes.isEmpty()) {
            return false
        }
        return runCatching {
            val pubKey = decodeEcPublicKey(signingPublicKeyBytes) ?: return false
            val verifier = Signature.getInstance(SIGNING_ALGORITHM)
            verifier.initVerify(pubKey)
            verifier.update(canonicalPayload)
            verifier.verify(signatureBytes)
        }.getOrDefault(false)
    }

    fun wrapKeyWithRsaOaep(recipientRsaPublicKeyBytes: ByteArray, rawKeyBytes: ByteArray): ByteArray? {
        if (recipientRsaPublicKeyBytes.isEmpty() || rawKeyBytes.isEmpty()) return null
        return runCatching {
            val pubKey = decodeRsaPublicKey(recipientRsaPublicKeyBytes) ?: return null
            val cipher = Cipher.getInstance(KEY_WRAP_TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, pubKey, RSA_OAEP_PARAMS)
            cipher.doFinal(rawKeyBytes)
        }.getOrNull()
    }

    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean =
        MessageDigest.isEqual(a, b)
}

/**
 * Abstraction over AndroidKeyStore (production) and in-process JCA KeyPairs (JVM/Robolectric tests).
 * Private keys never cross this boundary as raw bytes.
 */
interface DeviceKeyBackend {
    fun loadExistingPublicMaterial(): KeyPairPublicMaterial?
    fun generateAndStoreNewKeyPairs(): KeyPairPublicMaterial
    fun sign(data: ByteArray): ByteArray
    fun unwrapKey(wrappedKeyBytes: ByteArray): ByteArray
    fun deleteAllKeys()
}

/**
 * Production AndroidKeyStore backend (API 26–36 compatible).
 * Uses two separate key aliases:
 * - ECDSA P-256 (secp256r1) for message & CUSTODY_ACK signing.
 * - RSA-2048 OAEP-SHA256 for unwrapping end-to-end encrypted AES-256 content encryption keys.
 */
class AndroidKeystoreDeviceKeyBackend(
    private val signingAlias: String = DEFAULT_SIGNING_ALIAS,
    private val encryptionAlias: String = DEFAULT_ENCRYPTION_ALIAS
) : DeviceKeyBackend {

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val DEFAULT_SIGNING_ALIAS = "dhoota_m3_sign_ec_p256_v1"
        const val DEFAULT_ENCRYPTION_ALIAS = "dhoota_m3_enc_rsa2048_v1"
    }

    private fun openKeyStore(): KeyStore =
        KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

    override fun loadExistingPublicMaterial(): KeyPairPublicMaterial? {
        val ks = openKeyStore()
        if (!ks.containsAlias(signingAlias) || !ks.containsAlias(encryptionAlias)) {
            return null
        }
        val signCert = ks.getCertificate(signingAlias) ?: return null
        val encCert = ks.getCertificate(encryptionAlias) ?: return null
        val signPrivate = ks.getKey(signingAlias, null) as? PrivateKey ?: return null
        val encPrivate = ks.getKey(encryptionAlias, null) as? PrivateKey ?: return null

        // Self-check signing key availability (catches KeyPermanentlyInvalidatedException early)
        val probe = Signature.getInstance(DeviceIdentityCrypto.SIGNING_ALGORITHM)
        probe.initSign(signPrivate)

        val hardwareBacked = checkHardwareBacked(signPrivate, KeyProperties.KEY_ALGORITHM_EC) &&
            checkHardwareBacked(encPrivate, KeyProperties.KEY_ALGORITHM_RSA)

        return KeyPairPublicMaterial(
            signingPublicKeyBytes = signCert.publicKey.encoded,
            encryptionPublicKeyBytes = encCert.publicKey.encoded,
            isHardwareBacked = hardwareBacked
        )
    }

    override fun generateAndStoreNewKeyPairs(): KeyPairPublicMaterial {
        deleteAllKeys()

        val ecGenerator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, ANDROID_KEYSTORE)
        val ecSpec = KeyGenParameterSpec.Builder(
            signingAlias,
            KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY
        )
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .build()
        ecGenerator.initialize(ecSpec)
        val ecPair = ecGenerator.generateKeyPair()

        val rsaGenerator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, ANDROID_KEYSTORE)
        val rsaSpec = KeyGenParameterSpec.Builder(
            encryptionAlias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setKeySize(2048)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_RSA_OAEP)
            .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA1)
            .build()
        rsaGenerator.initialize(rsaSpec)
        val rsaPair = rsaGenerator.generateKeyPair()

        val hardwareBacked = checkHardwareBacked(ecPair.private, KeyProperties.KEY_ALGORITHM_EC) &&
            checkHardwareBacked(rsaPair.private, KeyProperties.KEY_ALGORITHM_RSA)

        return KeyPairPublicMaterial(
            signingPublicKeyBytes = ecPair.public.encoded,
            encryptionPublicKeyBytes = rsaPair.public.encoded,
            isHardwareBacked = hardwareBacked
        )
    }

    override fun sign(data: ByteArray): ByteArray {
        val ks = openKeyStore()
        val privateKey = ks.getKey(signingAlias, null) as? PrivateKey
            ?: throw IllegalStateException("Signing private key unavailable in AndroidKeyStore")
        val signer = Signature.getInstance(DeviceIdentityCrypto.SIGNING_ALGORITHM)
        signer.initSign(privateKey)
        signer.update(data)
        return signer.sign()
    }

    override fun unwrapKey(wrappedKeyBytes: ByteArray): ByteArray {
        val ks = openKeyStore()
        val privateKey = ks.getKey(encryptionAlias, null) as? PrivateKey
            ?: throw IllegalStateException("Encryption private key unavailable in AndroidKeyStore")
        val cipher = Cipher.getInstance(DeviceIdentityCrypto.KEY_WRAP_TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, privateKey, DeviceIdentityCrypto.RSA_OAEP_PARAMS)
        return cipher.doFinal(wrappedKeyBytes)
    }

    override fun deleteAllKeys() {
        val ks = openKeyStore()
        if (ks.containsAlias(signingAlias)) ks.deleteEntry(signingAlias)
        if (ks.containsAlias(encryptionAlias)) ks.deleteEntry(encryptionAlias)
    }

    private fun checkHardwareBacked(privateKey: PrivateKey, algorithm: String): Boolean {
        return runCatching {
            val factory = KeyFactory.getInstance(algorithm, ANDROID_KEYSTORE)
            val keyInfo = factory.getKeySpec(privateKey, KeyInfo::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                keyInfo.securityLevel == KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT ||
                    keyInfo.securityLevel == KeyProperties.SECURITY_LEVEL_STRONGBOX
            } else {
                @Suppress("DEPRECATION")
                keyInfo.isInsideSecureHardware
            }
        }.getOrDefault(false)
    }
}

/**
 * Pure JCA ECDSA P-256 + RSA-2048 backend for local JVM / Robolectric tests where AndroidKeyStore
 * is unavailable. Uses identical algorithms and key sizes as AndroidKeystoreDeviceKeyBackend,
 * and exposes test hooks for simulating key invalidation and key replacement mismatch.
 */
class JvmDeviceKeyBackend : DeviceKeyBackend {
    private var signingPair: KeyPair? = null
    private var encryptionPair: KeyPair? = null
    private var invalidated: Boolean = false

    override fun loadExistingPublicMaterial(): KeyPairPublicMaterial? {
        if (invalidated) {
            throw KeyPermanentlyInvalidatedException("Simulated keystore key invalidation")
        }
        val sign = signingPair ?: return null
        val enc = encryptionPair ?: return null
        return KeyPairPublicMaterial(
            signingPublicKeyBytes = sign.public.encoded,
            encryptionPublicKeyBytes = enc.public.encoded,
            isHardwareBacked = false
        )
    }

    override fun generateAndStoreNewKeyPairs(): KeyPairPublicMaterial {
        invalidated = false
        val ecGen = KeyPairGenerator.getInstance("EC")
        ecGen.initialize(ECGenParameterSpec("secp256r1"))
        val ecPair = ecGen.generateKeyPair()

        val rsaGen = KeyPairGenerator.getInstance("RSA")
        rsaGen.initialize(2048)
        val rsaPair = rsaGen.generateKeyPair()

        signingPair = ecPair
        encryptionPair = rsaPair
        return KeyPairPublicMaterial(
            signingPublicKeyBytes = ecPair.public.encoded,
            encryptionPublicKeyBytes = rsaPair.public.encoded,
            isHardwareBacked = false
        )
    }

    override fun sign(data: ByteArray): ByteArray {
        if (invalidated) throw KeyPermanentlyInvalidatedException("Simulated keystore key invalidation")
        val privateKey = signingPair?.private
            ?: throw IllegalStateException("Signing key pair not initialized")
        val signer = Signature.getInstance(DeviceIdentityCrypto.SIGNING_ALGORITHM)
        signer.initSign(privateKey)
        signer.update(data)
        return signer.sign()
    }

    override fun unwrapKey(wrappedKeyBytes: ByteArray): ByteArray {
        if (invalidated) throw KeyPermanentlyInvalidatedException("Simulated keystore key invalidation")
        val privateKey = encryptionPair?.private
            ?: throw IllegalStateException("Encryption key pair not initialized")
        val cipher = Cipher.getInstance(DeviceIdentityCrypto.KEY_WRAP_TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, privateKey, DeviceIdentityCrypto.RSA_OAEP_PARAMS)
        return cipher.doFinal(wrappedKeyBytes)
    }

    override fun deleteAllKeys() {
        signingPair = null
        encryptionPair = null
        invalidated = false
    }

    /** Test helper: simulate AndroidKeyStore permanent key invalidation. */
    fun simulateKeyInvalidation() {
        invalidated = true
    }

    /** Test helper: simulate silent key replacement inside keystore without updating Room. */
    fun simulateUnexpectedKeyReplacement() {
        invalidated = false
        generateAndStoreNewKeyPairs()
    }
}

/**
 * Coordinates persistent device identity metadata in Room with private key material in DeviceKeyBackend.
 *
 * Security invariants:
 * 1. Only public keys and SHA-256 fingerprints are stored in Room (`device_identity`).
 * 2. On restart, existing keys MUST match persisted fingerprints.
 * 3. Key loss, permanent invalidation, or unexpected replacement MUST fail closed and surface an
 *    explicit IdentityLoadResult error — never silently regenerating and pretending to be the old device.
 */
class DeviceIdentityManager(
    private val database: DhootaDatabase,
    private val backend: DeviceKeyBackend
) {
    private val dao = database.deviceIdentityDao()

    @Volatile
    private var cachedIdentity: DeviceIdentity? = null

    fun currentIdentityOrNull(): DeviceIdentity? = cachedIdentity

    suspend fun initializeIdentity(nowMs: Long = System.currentTimeMillis()): IdentityLoadResult {
        val persisted = dao.getLocalIdentity()

        if (persisted == null) {
            // First-run initialization: generate fresh ECDSA P-256 + RSA-2048 pairs
            val material = runCatching {
                backend.loadExistingPublicMaterial() ?: backend.generateAndStoreNewKeyPairs()
            }.getOrElse { error ->
                cachedIdentity = null
                return IdentityLoadResult.KeyInvalidated(
                    persistedNodeId = "",
                    persistedSigningFingerprint = "",
                    reason = "Failed to initialize device keystore: ${error.javaClass.simpleName}"
                )
            }
            val identity = buildDeviceIdentity(material, nowMs)
            dao.upsert(
                DeviceIdentityEntity(
                    installationSlot = "local",
                    nodeId = identity.nodeId,
                    signingPublicKeyBase64 = identity.signingPublicKeyBase64,
                    signingKeyFingerprint = identity.signingKeyFingerprint,
                    encryptionPublicKeyBase64 = identity.encryptionPublicKeyBase64,
                    encryptionKeyFingerprint = identity.encryptionKeyFingerprint,
                    createdAtMs = nowMs,
                    keyStatus = DeviceIdentityKeyStatuses.ACTIVE
                )
            )
            cachedIdentity = identity
            return IdentityLoadResult.Ready(identity)
        }

        // Subsequent launch: verify persisted identity against backing keystore
        val material = try {
            backend.loadExistingPublicMaterial()
        } catch (e: KeyPermanentlyInvalidatedException) {
            cachedIdentity = null
            dao.updateKeyStatus(DeviceIdentityKeyStatuses.KEY_INVALIDATED)
            return IdentityLoadResult.KeyInvalidated(
                persistedNodeId = persisted.nodeId,
                persistedSigningFingerprint = persisted.signingKeyFingerprint,
                reason = "Device signing key was permanently invalidated by Android Keystore"
            )
        } catch (e: Exception) {
            cachedIdentity = null
            dao.updateKeyStatus(DeviceIdentityKeyStatuses.KEY_INVALIDATED)
            return IdentityLoadResult.KeyInvalidated(
                persistedNodeId = persisted.nodeId,
                persistedSigningFingerprint = persisted.signingKeyFingerprint,
                reason = "Unable to load device keys: ${e.javaClass.simpleName}"
            )
        }

        if (material == null) {
            cachedIdentity = null
            dao.updateKeyStatus(DeviceIdentityKeyStatuses.KEY_INVALIDATED)
            return IdentityLoadResult.KeyInvalidated(
                persistedNodeId = persisted.nodeId,
                persistedSigningFingerprint = persisted.signingKeyFingerprint,
                reason = "Keystore entry missing for persisted device identity"
            )
        }

        val actualSigningFp = DeviceIdentityCrypto.computePublicKeyFingerprint(material.signingPublicKeyBytes)
        val actualEncryptionFp = DeviceIdentityCrypto.computePublicKeyFingerprint(material.encryptionPublicKeyBytes)
        val actualNodeId = DeviceIdentityCrypto.deriveNodeId(material.signingPublicKeyBytes)

        if (actualSigningFp != persisted.signingKeyFingerprint ||
            actualEncryptionFp != persisted.encryptionKeyFingerprint ||
            actualNodeId != persisted.nodeId
        ) {
            cachedIdentity = null
            dao.updateKeyStatus(DeviceIdentityKeyStatuses.KEY_REPLACED_MISMATCH)
            return IdentityLoadResult.KeyReplacedMismatch(
                persistedNodeId = persisted.nodeId,
                persistedSigningFingerprint = persisted.signingKeyFingerprint,
                actualSigningFingerprint = actualSigningFp,
                persistedEncryptionFingerprint = persisted.encryptionKeyFingerprint,
                actualEncryptionFingerprint = actualEncryptionFp
            )
        }

        if (persisted.keyStatus != DeviceIdentityKeyStatuses.ACTIVE) {
            dao.updateKeyStatus(DeviceIdentityKeyStatuses.ACTIVE)
        }
        val identity = buildDeviceIdentity(material, persisted.createdAtMs)
        cachedIdentity = identity
        return IdentityLoadResult.Ready(identity)
    }

    /**
     * Explicit user-initiated identity reset after key invalidation/loss.
     * Generates brand-new keys and a brand-new nodeId; never pretends to be the old device.
     */
    suspend fun resetIdentityExplicitly(nowMs: Long = System.currentTimeMillis()): DeviceIdentity {
        val material = backend.generateAndStoreNewKeyPairs()
        val identity = buildDeviceIdentity(material, nowMs)
        dao.upsert(
            DeviceIdentityEntity(
                installationSlot = "local",
                nodeId = identity.nodeId,
                signingPublicKeyBase64 = identity.signingPublicKeyBase64,
                signingKeyFingerprint = identity.signingKeyFingerprint,
                encryptionPublicKeyBase64 = identity.encryptionPublicKeyBase64,
                encryptionKeyFingerprint = identity.encryptionKeyFingerprint,
                createdAtMs = nowMs,
                keyStatus = DeviceIdentityKeyStatuses.ACTIVE
            )
        )
        cachedIdentity = identity
        return identity
    }

    fun signCanonical(canonicalBytes: ByteArray): ByteArray {
        check(cachedIdentity != null) { "Device identity is not ready for signing" }
        return backend.sign(canonicalBytes)
    }

    fun unwrapContentKey(wrappedKeyBytes: ByteArray): ByteArray {
        check(cachedIdentity != null) { "Device identity is not ready for key unwrapping" }
        return backend.unwrapKey(wrappedKeyBytes)
    }

    private fun buildDeviceIdentity(material: KeyPairPublicMaterial, createdAtMs: Long): DeviceIdentity {
        val signingFp = DeviceIdentityCrypto.computePublicKeyFingerprint(material.signingPublicKeyBytes)
        val encryptionFp = DeviceIdentityCrypto.computePublicKeyFingerprint(material.encryptionPublicKeyBytes)
        val nodeId = DeviceIdentityCrypto.deriveNodeId(material.signingPublicKeyBytes)
        return DeviceIdentity(
            nodeId = nodeId,
            signingPublicKeyBytes = material.signingPublicKeyBytes,
            signingPublicKeyBase64 = DeviceIdentityCrypto.encodeBase64(material.signingPublicKeyBytes),
            signingKeyFingerprint = signingFp,
            encryptionPublicKeyBytes = material.encryptionPublicKeyBytes,
            encryptionPublicKeyBase64 = DeviceIdentityCrypto.encodeBase64(material.encryptionPublicKeyBytes),
            encryptionKeyFingerprint = encryptionFp,
            createdAtMs = createdAtMs,
            isHardwareBacked = material.isHardwareBacked
        )
    }
}
