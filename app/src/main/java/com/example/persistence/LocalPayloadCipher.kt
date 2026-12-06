package com.example.persistence

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import com.example.core.DhootaMessage
import com.example.core.DhootaProtocol
import com.example.core.MessageType
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

data class EncryptedPayload(
    val ciphertext: ByteArray,
    val iv: ByteArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is EncryptedPayload) return false
        return ciphertext.contentEquals(other.ciphertext) && iv.contentEquals(other.iv)
    }

    override fun hashCode(): Int = 31 * ciphertext.contentHashCode() + iv.contentHashCode()
}

class LocalEncryptionException(
    message: String,
    val keyInvalidated: Boolean,
    cause: Throwable? = null
) : RuntimeException(message, cause)

/**
 * Local at-rest authenticated encryption abstraction (AES-GCM).
 * Protects sensitive emergency payload fields stored in Room SQLite.
 * Does NOT replace in-transit encryption or peer authentication (M3).
 */
interface PayloadCipher {
    fun encrypt(plaintext: ByteArray): EncryptedPayload
    fun decrypt(ciphertext: ByteArray, iv: ByteArray): ByteArray
}

/**
 * Production local at-rest AES-256-GCM cipher backed by Android Keystore.
 * - Uses fresh random 12-byte GCM IV generated per encrypted record.
 * - Never stores key material in Room or DataStore.
 * - Never silently regenerates or overwrites an invalidated key; instead throws
 *   [LocalEncryptionException] so encrypted database rows remain preserved for recovery.
 */
class AndroidKeystoreAesGcmCipher(
    private val keyAlias: String = DEFAULT_KEY_ALIAS
) : PayloadCipher {

    companion object {
        const val DEFAULT_KEY_ALIAS = "dhoota_m2_local_aes_gcm_v1"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
    }

    private fun loadOrCreateKey(): SecretKey {
        val keyStore = try {
            KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        } catch (t: Throwable) {
            throw LocalEncryptionException(
                message = "Android Keystore unavailable on this device",
                keyInvalidated = false,
                cause = t
            )
        }

        val exists = try {
            keyStore.containsAlias(keyAlias)
        } catch (t: Throwable) {
            throw LocalEncryptionException(
                message = "Unable to inspect Android Keystore alias",
                keyInvalidated = false,
                cause = t
            )
        }

        if (exists) {
            return try {
                val entry = keyStore.getEntry(keyAlias, null) as? KeyStore.SecretKeyEntry
                    ?: throw LocalEncryptionException(
                        message = "Stored local encryption key entry is invalid or unreadable; encrypted records preserved",
                        keyInvalidated = true
                    )
                entry.secretKey
            } catch (e: KeyPermanentlyInvalidatedException) {
                throw LocalEncryptionException(
                    message = "Local encryption key permanently invalidated; encrypted records preserved",
                    keyInvalidated = true,
                    cause = e
                )
            } catch (e: UnrecoverableKeyException) {
                throw LocalEncryptionException(
                    message = "Local encryption key unrecoverable; encrypted records preserved",
                    keyInvalidated = true,
                    cause = e
                )
            } catch (e: LocalEncryptionException) {
                throw e
            } catch (e: GeneralSecurityException) {
                throw LocalEncryptionException(
                    message = "Failed to load local encryption key; encrypted records preserved",
                    keyInvalidated = true,
                    cause = e
                )
            }
        }

        return try {
            val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            val spec = KeyGenParameterSpec.Builder(
                keyAlias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build()
            keyGenerator.init(spec)
            keyGenerator.generateKey()
        } catch (t: Throwable) {
            throw LocalEncryptionException(
                message = "Failed to create Android Keystore AES-GCM key",
                keyInvalidated = false,
                cause = t
            )
        }
    }

    override fun encrypt(plaintext: ByteArray): EncryptedPayload {
        val key = loadOrCreateKey()
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            val ciphertext = cipher.doFinal(plaintext)
            EncryptedPayload(ciphertext = ciphertext, iv = iv)
        } catch (e: KeyPermanentlyInvalidatedException) {
            throw LocalEncryptionException(
                message = "Local encryption key invalidated during encrypt; encrypted records preserved",
                keyInvalidated = true,
                cause = e
            )
        } catch (e: GeneralSecurityException) {
            throw LocalEncryptionException(
                message = "Local AES-GCM encryption failed",
                keyInvalidated = false,
                cause = e
            )
        }
    }

    override fun decrypt(ciphertext: ByteArray, iv: ByteArray): ByteArray {
        val key = loadOrCreateKey()
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.doFinal(ciphertext)
        } catch (e: KeyPermanentlyInvalidatedException) {
            throw LocalEncryptionException(
                message = "Local encryption key invalidated during decrypt; encrypted records preserved",
                keyInvalidated = true,
                cause = e
            )
        } catch (e: AEADBadTagException) {
            throw LocalEncryptionException(
                message = "Local encrypted payload authentication tag mismatch; encrypted record preserved",
                keyInvalidated = true,
                cause = e
            )
        } catch (e: GeneralSecurityException) {
            throw LocalEncryptionException(
                message = "Local AES-GCM decryption failed; encrypted record preserved",
                keyInvalidated = true,
                cause = e
            )
        }
    }
}

/**
 * Real AES-256-GCM cipher using JVM JCE with fresh 12-byte SecureRandom IV per record.
 * Used exclusively by JVM/Robolectric unit tests where AndroidKeyStore hardware provider is absent.
 */
class JvmAesGcmCipher(
    keyBytes: ByteArray = defaultDeterministicTestKey()
) : PayloadCipher {

    companion object {
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_LENGTH_BYTES = 12
        private const val GCM_TAG_BITS = 128

        fun generateRandomKey(): ByteArray = ByteArray(32).also { SecureRandom().nextBytes(it) }

        private fun defaultDeterministicTestKey(): ByteArray =
            MessageDigest.getInstance("SHA-256").digest("dhoota_m2_jvm_test_only_key".toByteArray(Charsets.UTF_8))
    }

    private val secretKey: SecretKey = SecretKeySpec(keyBytes.copyOf(32), "AES")
    private val random = SecureRandom()

    override fun encrypt(plaintext: ByteArray): EncryptedPayload {
        val iv = ByteArray(IV_LENGTH_BYTES)
        random.nextBytes(iv)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_BITS, iv))
        val ciphertext = cipher.doFinal(plaintext)
        return EncryptedPayload(ciphertext = ciphertext, iv = iv)
    }

    override fun decrypt(ciphertext: ByteArray, iv: ByteArray): ByteArray {
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.doFinal(ciphertext)
        } catch (e: AEADBadTagException) {
            throw LocalEncryptionException(
                message = "Encrypted payload authentication failed",
                keyInvalidated = true,
                cause = e
            )
        } catch (e: GeneralSecurityException) {
            throw LocalEncryptionException(
                message = "Decryption failed",
                keyInvalidated = true,
                cause = e
            )
        }
    }
}

/**
 * Sensitive emergency fields encrypted inside MessageEntity.encryptedPayloadBlob.
 * Never persisted in plaintext SQLite columns.
 */
data class SensitiveEmergencyPayload(
    val victimName: String,
    val lat: Double?,
    val lon: Double?,
    val accM: Float?,
    val fixTimeMs: Long?,
    val live: Boolean
)

object SensitivePayloadCodec {

    fun fromMessage(message: DhootaMessage): SensitiveEmergencyPayload =
        SensitiveEmergencyPayload(
            victimName = message.name,
            lat = message.lat,
            lon = message.lon,
            accM = message.accM,
            fixTimeMs = message.fixTimeMs,
            live = message.live
        )

    fun encode(payload: SensitiveEmergencyPayload, sosId: String, senderId: String, sentMs: Long): ByteArray {
        val wrapper = DhootaMessage(
            type = MessageType.SOS,
            sosId = sosId,
            senderId = senderId,
            name = payload.victimName,
            lat = payload.lat,
            lon = payload.lon,
            accM = payload.accM,
            fixTimeMs = payload.fixTimeMs,
            live = payload.live,
            sentMs = sentMs,
            hops = 0
        )
        return DhootaProtocol.encode(wrapper)
    }

    /** Encodes the full M2/M3/M4 message envelope for encrypted at-rest storage without stripping signatures or E2EE fields. */
    fun encodeMessage(message: DhootaMessage): ByteArray = DhootaProtocol.encode(message)

    fun decodeMessage(bytes: ByteArray): DhootaMessage? = DhootaProtocol.decode(bytes)

    fun decode(bytes: ByteArray): SensitiveEmergencyPayload? {
        val msg = DhootaProtocol.decode(bytes) ?: return null
        return fromMessage(msg)
    }
}

object PayloadIntegrity {
    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val hex = CharArray(digest.size * 2)
        val chars = "0123456789abcdef"
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            hex[i * 2] = chars[v ushr 4]
            hex[i * 2 + 1] = chars[v and 0x0F]
        }
        return String(hex)
    }

    /**
     * Computes a deterministic SHA-256 integrity hash over canonical wire fields
     * (excluding mutable hop count) so duplicate deliveries with altered content are
     * detected as integrity conflicts while genuine multi-path duplicates match.
     */
    fun computeIntegrityHash(message: DhootaMessage): String {
        val canonical = message.copy(hops = 0)
        return sha256Hex(DhootaProtocol.encode(canonical))
    }
}
