package com.example.security

import androidx.room.withTransaction
import com.example.core.DEFAULT_MESSAGE_TTL_MS
import com.example.core.DhootaMessage
import com.example.core.DhootaProtocol
import com.example.core.MAX_DISPLAY_NAME_LENGTH
import com.example.core.MAX_FUTURE_CLOCK_SKEW_MS
import com.example.core.MAX_IDENTIFIER_LENGTH
import com.example.core.MAX_RELAY_HOPS
import com.example.core.MAX_WIRE_MESSAGE_BYTES
import com.example.core.MessageType
import com.example.core.PROTOCOL_VERSION
import com.example.core.SECURITY_PROTOCOL_VERSION
import com.example.persistence.DhootaDatabase
import com.example.persistence.ReplayRecordEntity
import com.example.persistence.SosSequenceEntity
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

object DestinationPolicies {
    /** M3/M4 E2EE for explicit out-of-band authorized recipient public keys. Carriers cannot read payload. */
    const val E2EE_AUTHORIZED_RECIPIENTS = "E2EE_AUTHORIZED_RECIPIENTS"
    /**
     * M4 Healthcare recipient policy (E2EE mandatory).
     * Requires provisioned recipient key AND future healthcare credential verification (currently unprovisioned;
     * fails closed when no authorized recipient key exists).
     */
    const val AUTHORIZED_HEALTHCARE_RECIPIENT = "AUTHORIZED_HEALTHCARE_RECIPIENT"
    /**
     * M4 Healthcare cluster policy (E2EE mandatory for multiple provisioned cluster recipient keys).
     * Currently blocked by missing PHC CA / cluster key distribution; fails closed without keys.
     */
    const val HEALTHCARE_CLUSTER = "HEALTHCARE_CLUSTER"
    /**
     * M4 Community assistance layered fallback policy (for separately authorized community helpers).
     * Device trust never auto-grants healthcare credentials; self-declared roles are ignored.
     */
    const val COMMUNITY_ASSISTANCE = "COMMUNITY_ASSISTANCE"
    /**
     * M4 General carrier store-carry-forward relay policy.
     * Carriers store and forward an opaque envelope without decrypting E2EE private data and without
     * triggering repeated intrusive emergency pop-ups.
     */
    const val GENERAL_CARRIER_RELAY = "GENERAL_CARRIER_RELAY"
    /**
     * M4 Exit gateway preparation policy (architectural placeholder for future authorized gateway nodes).
     * No live external transmission is enabled in M4.
     */
    const val EXIT_GATEWAY = "EXIT_GATEWAY"
    /** Local signed emergency broadcast (M3 backward-compatible signed local broadcast). */
    const val LOCAL_EMERGENCY_BROADCAST = "LOCAL_EMERGENCY_BROADCAST"
    /** Signed peer-to-peer control message (CUSTODY_ACK, RECEIPT, GOING, IDENTITY_HANDSHAKE, feedback). */
    const val DIRECT_PEER = "DIRECT_PEER"

    val E2EE_MANDATORY_POLICIES: Set<String> = setOf(
        E2EE_AUTHORIZED_RECIPIENTS,
        AUTHORIZED_HEALTHCARE_RECIPIENT,
        HEALTHCARE_CLUSTER,
        EXIT_GATEWAY
    )

    val ALL_VALID: Set<String> = setOf(
        E2EE_AUTHORIZED_RECIPIENTS,
        AUTHORIZED_HEALTHCARE_RECIPIENT,
        HEALTHCARE_CLUSTER,
        COMMUNITY_ASSISTANCE,
        GENERAL_CARRIER_RELAY,
        EXIT_GATEWAY,
        LOCAL_EMERGENCY_BROADCAST,
        DIRECT_PEER
    )

    fun requiresEndToEndEncryption(policy: String?): Boolean =
        policy != null && policy in E2EE_MANDATORY_POLICIES
}

object CustodyAckTypes {
    const val DURABLE_CUSTODY = "DURABLE_CUSTODY"
}

/**
 * Deterministic length-prefixed binary canonical encoder (M3 Section E).
 *
 * Security invariant:
 * - Signatures NEVER depend on arbitrary JSON key ordering, whitespace, or floating-point formatting.
 * - Mutable forwarding metadata (`hops`, `relayAttestation`) is strictly EXCLUDED from the origin
 *   canonical bytes so carriers can increment `hops` and append per-hop attestations without
 *   breaking the origin ECDSA signature.
 */
object CanonicalEnvelopeEncoder {
    private const val ORIGIN_DOMAIN = "DHOOTA_ORIGIN_V2"
    private const val CUSTODY_ACK_DOMAIN = "DHOOTA_CUSTODY_ACK_V2"
    private const val RELAY_ATTESTATION_DOMAIN = "DHOOTA_RELAY_V2"
    private const val E2EE_AAD_DOMAIN = "DHOOTA_E2EE_AAD_V2"

    fun computePayloadDigest(msg: DhootaMessage): String {
        val baos = ByteArrayOutputStream(256)
        DataOutputStream(baos).use { out ->
            if (msg.encryptedPayload != null || DestinationPolicies.requiresEndToEndEncryption(msg.destinationPolicy)) {
                writeString(out, "E2EE")
                writeNullableString(out, msg.encryptedPayload)
                writeNullableString(out, msg.encryptedPayloadIv)
                writeNullableString(out, msg.wrappedKeys)
            } else {
                writeString(out, "CLEAR_SIGNED")
                writeString(out, msg.name)
                writeNullableDouble(out, msg.lat)
                writeNullableDouble(out, msg.lon)
                writeNullableFloat(out, msg.accM)
                writeNullableLong(out, msg.fixTimeMs)
                out.writeBoolean(msg.live)
                writeNullableString(out, msg.encryptionPublicKey)
            }
        }
        return DeviceIdentityCrypto.sha256Hex(baos.toByteArray())
    }

    fun encodeE2eeAad(
        protocolVersion: Int,
        messageId: String,
        sosId: String,
        originNodeId: String,
        eventType: MessageType,
        sentMs: Long,
        eventSeq: Long,
        expiresAtMs: Long,
        destinationPolicy: String
    ): ByteArray {
        val baos = ByteArrayOutputStream(256)
        DataOutputStream(baos).use { out ->
            writeString(out, E2EE_AAD_DOMAIN)
            out.writeInt(protocolVersion)
            writeString(out, messageId)
            writeString(out, sosId)
            writeString(out, originNodeId)
            writeString(out, eventType.name)
            out.writeLong(sentMs)
            out.writeLong(eventSeq)
            out.writeLong(expiresAtMs)
            writeString(out, destinationPolicy)
        }
        return baos.toByteArray()
    }

    fun encodeOriginEnvelope(msg: DhootaMessage): ByteArray {
        val baos = ByteArrayOutputStream(512)
        DataOutputStream(baos).use { out ->
            writeString(out, ORIGIN_DOMAIN)
            out.writeInt(msg.v)
            writeNullableString(out, msg.messageId)
            writeString(out, msg.sosId)
            writeString(out, msg.senderId)
            writeString(out, msg.type.name)
            out.writeLong(msg.sentMs)
            out.writeLong(msg.eventSeq)
            writeNullableLong(out, msg.expiresAtMs)
            writeNullableString(out, msg.payloadDigest)
            writeNullableString(out, msg.destinationPolicy)
            writeString(out, msg.name)
            writeNullableDouble(out, msg.lat)
            writeNullableDouble(out, msg.lon)
            writeNullableFloat(out, msg.accM)
            writeNullableLong(out, msg.fixTimeMs)
            out.writeBoolean(msg.live)
            writeNullableString(out, msg.encryptionPublicKey)
            writeNullableString(out, msg.encryptedPayload)
            writeNullableString(out, msg.encryptedPayloadIv)
            writeNullableString(out, msg.wrappedKeys)
            // NOTE: hops and relayAttestation are intentionally NOT included here.
        }
        return baos.toByteArray()
    }

    fun encodeCustodyAckEnvelope(msg: DhootaMessage): ByteArray {
        val baos = ByteArrayOutputStream(384)
        DataOutputStream(baos).use { out ->
            writeString(out, CUSTODY_ACK_DOMAIN)
            out.writeInt(msg.v)
            writeNullableString(out, msg.messageId)
            writeNullableString(out, msg.ackId)
            writeNullableString(out, msg.ackMessageKey)
            writeString(out, msg.sosId)
            writeNullableString(out, msg.originalSenderId)
            writeString(out, msg.senderId)
            writeNullableString(out, msg.ackReceiverFingerprint)
            writeNullableString(out, msg.payloadDigest)
            out.writeLong(msg.sentMs)
            writeNullableLong(out, msg.expiresAtMs)
            writeNullableString(out, msg.ackType)
        }
        return baos.toByteArray()
    }

    fun encodeRelayAttestation(
        relayNodeId: String,
        messageId: String,
        sosId: String,
        hops: Int,
        attestedAtMs: Long
    ): ByteArray {
        val baos = ByteArrayOutputStream(192)
        DataOutputStream(baos).use { out ->
            writeString(out, RELAY_ATTESTATION_DOMAIN)
            writeString(out, relayNodeId)
            writeString(out, messageId)
            writeString(out, sosId)
            out.writeInt(hops)
            out.writeLong(attestedAtMs)
        }
        return baos.toByteArray()
    }

    private fun writeString(out: DataOutputStream, value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        out.writeInt(bytes.size)
        out.write(bytes)
    }

    private fun writeNullableString(out: DataOutputStream, value: String?) {
        if (value == null) {
            out.writeByte(0)
        } else {
            out.writeByte(1)
            writeString(out, value)
        }
    }

    private fun writeNullableLong(out: DataOutputStream, value: Long?) {
        if (value == null) {
            out.writeByte(0)
        } else {
            out.writeByte(1)
            out.writeLong(value)
        }
    }

    private fun writeNullableDouble(out: DataOutputStream, value: Double?) {
        if (value == null) {
            out.writeByte(0)
        } else {
            out.writeByte(1)
            out.writeLong(java.lang.Double.doubleToLongBits(value))
        }
    }

    private fun writeNullableFloat(out: DataOutputStream, value: Float?) {
        if (value == null) {
            out.writeByte(0)
        } else {
            out.writeByte(1)
            out.writeInt(java.lang.Float.floatToIntBits(value))
        }
    }
}

/**
 * Private emergency payload protected by end-to-end hybrid encryption (M3 Section F).
 * Ordinary carriers forwarding the enclosing envelope cannot read any of these fields.
 */
data class ProtectedEmergencyPayload(
    val victimName: String,
    val lat: Double?,
    val lon: Double?,
    val accM: Float?,
    val fixTimeMs: Long?,
    val live: Boolean,
    val privateNote: String = ""
) {
    fun encodeBinary(): ByteArray {
        val baos = ByteArrayOutputStream(192)
        DataOutputStream(baos).use { out ->
            out.writeInt(1) // payload format version
            val nameBytes = victimName.toByteArray(Charsets.UTF_8)
            out.writeInt(nameBytes.size)
            out.write(nameBytes)
            out.writeBoolean(lat != null)
            if (lat != null) out.writeLong(java.lang.Double.doubleToLongBits(lat))
            out.writeBoolean(lon != null)
            if (lon != null) out.writeLong(java.lang.Double.doubleToLongBits(lon))
            out.writeBoolean(accM != null)
            if (accM != null) out.writeInt(java.lang.Float.floatToIntBits(accM))
            out.writeBoolean(fixTimeMs != null)
            if (fixTimeMs != null) out.writeLong(fixTimeMs)
            out.writeBoolean(live)
            val noteBytes = privateNote.toByteArray(Charsets.UTF_8)
            out.writeInt(noteBytes.size)
            out.write(noteBytes)
        }
        return baos.toByteArray()
    }

    companion object {
        fun decodeBinary(bytes: ByteArray): ProtectedEmergencyPayload? = runCatching {
            DataInputStream(ByteArrayInputStream(bytes)).use { inp ->
                val formatVersion = inp.readInt()
                if (formatVersion != 1) return null
                val nameLen = inp.readInt()
                if (nameLen < 0 || nameLen > 512) return null
                val nameBytes = ByteArray(nameLen)
                inp.readFully(nameBytes)
                val lat = if (inp.readBoolean()) java.lang.Double.longBitsToDouble(inp.readLong()) else null
                val lon = if (inp.readBoolean()) java.lang.Double.longBitsToDouble(inp.readLong()) else null
                val accM = if (inp.readBoolean()) java.lang.Float.intBitsToFloat(inp.readInt()) else null
                val fixTimeMs = if (inp.readBoolean()) inp.readLong() else null
                val live = inp.readBoolean()
                val noteLen = inp.readInt()
                if (noteLen < 0 || noteLen > 2048) return null
                val noteBytes = ByteArray(noteLen)
                inp.readFully(noteBytes)
                ProtectedEmergencyPayload(
                    victimName = nameBytes.toString(Charsets.UTF_8),
                    lat = lat,
                    lon = lon,
                    accM = accM,
                    fixTimeMs = fixTimeMs,
                    live = live,
                    privateNote = noteBytes.toString(Charsets.UTF_8)
                )
            }
        }.getOrNull()
    }
}

sealed class PayloadEncryptionResult {
    data class Encrypted(
        val ciphertextBase64: String,
        val ivBase64: String,
        val wrappedKeysEncoded: String
    ) : PayloadEncryptionResult()

    /**
     * FAIL-CLOSED: No valid authorized recipient encryption key was provided.
     * Callers MUST NOT fall back to plaintext when confidentiality is requested.
     */
    data class MissingRecipientKey(val reason: String) : PayloadEncryptionResult()
}

sealed class PayloadDecryptionResult {
    data class Decrypted(val payload: ProtectedEmergencyPayload) : PayloadDecryptionResult()
    data object NotAuthorizedRecipient : PayloadDecryptionResult()
    data class AuthenticationFailed(val reason: String) : PayloadDecryptionResult()
}

/**
 * Hybrid End-to-End Payload Encryption Engine (M3 Section F & G):
 * - Fresh random 256-bit AES content encryption key (CEK) per message.
 * - Fresh random 12-byte GCM IV per message.
 * - AES-256-GCM (128-bit auth tag) with canonical message header bound as AAD.
 * - CEK wrapped per intended authorized recipient using RSA-2048-OAEP-SHA256.
 * - Strictly FAIL-CLOSED: missing recipient key or failed auth tag NEVER falls back to plaintext.
 */
object DhootaPayloadEncryptor {
    private const val AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding"
    private const val CEK_BYTES = 32
    private const val GCM_IV_BYTES = 12
    private const val GCM_TAG_BITS = 128
    private val secureRandom = SecureRandom()

    fun encryptForRecipients(
        payload: ProtectedEmergencyPayload,
        canonicalHeaderAad: ByteArray,
        recipients: List<AuthorizedRecipientKey>
    ): PayloadEncryptionResult {
        if (recipients.isEmpty()) {
            return PayloadEncryptionResult.MissingRecipientKey(
                "No authorized recipient encryption public key available — failing closed without plaintext fallback"
            )
        }

        val cek = ByteArray(CEK_BYTES)
        val iv = ByteArray(GCM_IV_BYTES)
        secureRandom.nextBytes(cek)
        secureRandom.nextBytes(iv)

        try {
            val wrappedEntries = mutableListOf<Pair<String, String>>()
            val seenFingerprints = HashSet<String>()
            for (recipient in recipients) {
                if (recipient.encryptionPublicKeyBytes.isEmpty() || recipient.encryptionKeyFingerprint.isBlank()) {
                    return PayloadEncryptionResult.MissingRecipientKey(
                        "Recipient ${recipient.nodeId} is missing an encryption public key"
                    )
                }
                if (!seenFingerprints.add(recipient.encryptionKeyFingerprint)) continue
                val wrapped = DeviceIdentityCrypto.wrapKeyWithRsaOaep(
                    recipient.encryptionPublicKeyBytes,
                    cek
                ) ?: return PayloadEncryptionResult.MissingRecipientKey(
                    "Invalid RSA encryption public key for recipient ${recipient.nodeId}"
                )
                wrappedEntries.add(
                    recipient.encryptionKeyFingerprint to DeviceIdentityCrypto.encodeBase64(wrapped)
                )
            }

            if (wrappedEntries.isEmpty()) {
                return PayloadEncryptionResult.MissingRecipientKey("No valid recipient keys could wrap CEK")
            }

            val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
            cipher.init(
                Cipher.ENCRYPT_MODE,
                SecretKeySpec(cek, "AES"),
                GCMParameterSpec(GCM_TAG_BITS, iv)
            )
            cipher.updateAAD(canonicalHeaderAad)
            val ciphertext = cipher.doFinal(payload.encodeBinary())

            val wrappedKeysEncoded = wrappedEntries
                .sortedBy { it.first }
                .joinToString(";") { (fp, wrappedB64) -> "$fp:$wrappedB64" }

            return PayloadEncryptionResult.Encrypted(
                ciphertextBase64 = DeviceIdentityCrypto.encodeBase64(ciphertext),
                ivBase64 = DeviceIdentityCrypto.encodeBase64(iv),
                wrappedKeysEncoded = wrappedKeysEncoded
            )
        } finally {
            cek.fill(0)
        }
    }

    fun decryptForLocalDevice(
        msg: DhootaMessage,
        identityManager: DeviceIdentityManager
    ): PayloadDecryptionResult {
        val localIdentity = identityManager.currentIdentityOrNull()
            ?: return PayloadDecryptionResult.AuthenticationFailed("Local device identity unavailable")
        val ciphertextB64 = msg.encryptedPayload
            ?: return PayloadDecryptionResult.AuthenticationFailed("Missing encryptedPayload")
        val ivB64 = msg.encryptedPayloadIv
            ?: return PayloadDecryptionResult.AuthenticationFailed("Missing encryptedPayloadIv")
        val wrappedKeysRaw = msg.wrappedKeys
            ?: return PayloadDecryptionResult.AuthenticationFailed("Missing wrappedKeys")
        val messageId = msg.messageId
            ?: return PayloadDecryptionResult.AuthenticationFailed("Missing messageId for AAD")
        val expiresAtMs = msg.expiresAtMs
            ?: return PayloadDecryptionResult.AuthenticationFailed("Missing expiresAtMs for AAD")
        val destinationPolicy = msg.destinationPolicy
            ?: return PayloadDecryptionResult.AuthenticationFailed("Missing destinationPolicy for AAD")

        val wrappedMap = parseWrappedKeys(wrappedKeysRaw)
        val wrappedForMeB64 = wrappedMap[localIdentity.encryptionKeyFingerprint]
            ?: return PayloadDecryptionResult.NotAuthorizedRecipient

        val wrappedBytes = DeviceIdentityCrypto.decodeBase64(wrappedForMeB64)
            ?: return PayloadDecryptionResult.AuthenticationFailed("Malformed wrapped CEK encoding")
        val ciphertext = DeviceIdentityCrypto.decodeBase64(ciphertextB64)
            ?: return PayloadDecryptionResult.AuthenticationFailed("Malformed ciphertext encoding")
        val iv = DeviceIdentityCrypto.decodeBase64(ivB64)
            ?: return PayloadDecryptionResult.AuthenticationFailed("Malformed IV encoding")
        if (iv.size != GCM_IV_BYTES) {
            return PayloadDecryptionResult.AuthenticationFailed("Invalid GCM IV length")
        }

        val cek = runCatching { identityManager.unwrapContentKey(wrappedBytes) }.getOrElse {
            return PayloadDecryptionResult.AuthenticationFailed("Failed to unwrap CEK: ${it.javaClass.simpleName}")
        }

        return try {
            if (cek.size != CEK_BYTES) {
                return PayloadDecryptionResult.AuthenticationFailed("Unexpected unwrapped CEK length")
            }
            val aad = CanonicalEnvelopeEncoder.encodeE2eeAad(
                protocolVersion = msg.v,
                messageId = messageId,
                sosId = msg.sosId,
                originNodeId = msg.senderId,
                eventType = msg.type,
                sentMs = msg.sentMs,
                eventSeq = msg.eventSeq,
                expiresAtMs = expiresAtMs,
                destinationPolicy = destinationPolicy
            )
            val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(cek, "AES"),
                GCMParameterSpec(GCM_TAG_BITS, iv)
            )
            cipher.updateAAD(aad)
            val plaintext = cipher.doFinal(ciphertext)
            val decoded = ProtectedEmergencyPayload.decodeBinary(plaintext)
                ?: return PayloadDecryptionResult.AuthenticationFailed("Corrupted decrypted payload structure")
            PayloadDecryptionResult.Decrypted(decoded)
        } catch (e: Exception) {
            PayloadDecryptionResult.AuthenticationFailed("AES-GCM authentication failed: ${e.javaClass.simpleName}")
        } finally {
            cek.fill(0)
        }
    }

    fun parseWrappedKeys(encoded: String): Map<String, String> {
        if (encoded.isBlank()) return emptyMap()
        val result = LinkedHashMap<String, String>()
        for (entry in encoded.split(';')) {
            val sep = entry.indexOf(':')
            if (sep <= 0 || sep == entry.lastIndex) continue
            val fp = entry.substring(0, sep).trim()
            val wrapped = entry.substring(sep + 1).trim()
            if (fp.isNotEmpty() && wrapped.isNotEmpty()) {
                result[fp] = wrapped
            }
        }
        return result
    }
}

sealed class SignatureVerificationResult {
    data class Valid(
        val signerNodeId: String,
        val signerPublicKeyFingerprint: String
    ) : SignatureVerificationResult()

    data class Invalid(val reason: String) : SignatureVerificationResult()
}

sealed class SignedEncryptedMessageResult {
    data class Ready(val message: DhootaMessage) : SignedEncryptedMessageResult()
    data class FailedClosed(val reason: String) : SignedEncryptedMessageResult()
}

/**
 * Origin signing, signed CUSTODY_ACK, signed IDENTITY_HANDSHAKE, and optional per-hop relay
 * attestation using ECDSA P-256 over deterministic canonical bytes (M3 Section E).
 */
object DhootaMessageSigner {

    fun signOriginMessage(
        unsignedMsg: DhootaMessage,
        identityManager: DeviceIdentityManager,
        ttlMs: Long = DEFAULT_MESSAGE_TTL_MS
    ): DhootaMessage {
        val identity = identityManager.currentIdentityOrNull()
            ?: throw IllegalStateException("Cannot sign message: device identity is not initialized")
        val msgId = unsignedMsg.messageId ?: DhootaProtocol.generateMessageId(unsignedMsg.type, unsignedMsg.sentMs)
        val expiresAt = unsignedMsg.expiresAtMs ?: (unsignedMsg.sentMs + ttlMs)
        val policy = unsignedMsg.destinationPolicy ?: when (unsignedMsg.type) {
            MessageType.SOS, MessageType.UPDATE, MessageType.CANCEL -> DestinationPolicies.LOCAL_EMERGENCY_BROADCAST
            else -> DestinationPolicies.DIRECT_PEER
        }

        val preSign = unsignedMsg.copy(
            v = SECURITY_PROTOCOL_VERSION,
            senderId = identity.nodeId,
            messageId = msgId,
            expiresAtMs = expiresAt,
            destinationPolicy = policy,
            originPublicKey = identity.signingPublicKeyBase64,
            originSignature = null
        )
        val digest = CanonicalEnvelopeEncoder.computePayloadDigest(preSign)
        val withDigest = preSign.copy(payloadDigest = digest)
        val canonical = CanonicalEnvelopeEncoder.encodeOriginEnvelope(withDigest)
        val sigBytes = identityManager.signCanonical(canonical)
        return withDigest.copy(originSignature = DeviceIdentityCrypto.encodeBase64(sigBytes))
    }

    /**
     * Constructs an end-to-end encrypted AND origin-signed emergency message (M3 Section E & F).
     *
     * FAIL-CLOSED: If no valid authorized recipient encryption key is available, returns
     * [SignedEncryptedMessageResult.FailedClosed] and NEVER produces a plaintext SOS message.
     */
    fun createEncryptedSignedEmergencyMessage(
        type: MessageType,
        sosId: String,
        eventSeq: Long,
        sentMs: Long,
        payload: ProtectedEmergencyPayload,
        recipients: List<AuthorizedRecipientKey>,
        identityManager: DeviceIdentityManager,
        ttlMs: Long = DEFAULT_MESSAGE_TTL_MS,
        destinationPolicy: String = DestinationPolicies.E2EE_AUTHORIZED_RECIPIENTS
    ): SignedEncryptedMessageResult {
        val identity = identityManager.currentIdentityOrNull()
            ?: return SignedEncryptedMessageResult.FailedClosed("Device identity is not ready")
        if (destinationPolicy !in DestinationPolicies.ALL_VALID) {
            return SignedEncryptedMessageResult.FailedClosed("Unsupported destinationPolicy: $destinationPolicy")
        }
        val messageId = DhootaProtocol.generateMessageId(type, sentMs)
        val expiresAtMs = sentMs + ttlMs
        val aad = CanonicalEnvelopeEncoder.encodeE2eeAad(
            protocolVersion = SECURITY_PROTOCOL_VERSION,
            messageId = messageId,
            sosId = sosId,
            originNodeId = identity.nodeId,
            eventType = type,
            sentMs = sentMs,
            eventSeq = eventSeq,
            expiresAtMs = expiresAtMs,
            destinationPolicy = destinationPolicy
        )

        val encrypted = when (val res = DhootaPayloadEncryptor.encryptForRecipients(payload, aad, recipients)) {
            is PayloadEncryptionResult.Encrypted -> res
            is PayloadEncryptionResult.MissingRecipientKey ->
                return SignedEncryptedMessageResult.FailedClosed(res.reason)
        }

        // Outer envelope carries ZERO victim PII, ZERO GPS coordinates, ZERO medical info!
        val unsignedEnvelope = DhootaMessage(
            v = SECURITY_PROTOCOL_VERSION,
            type = type,
            sosId = sosId,
            senderId = identity.nodeId,
            name = "",
            lat = null,
            lon = null,
            accM = null,
            fixTimeMs = null,
            live = false,
            sentMs = sentMs,
            hops = 0,
            messageId = messageId,
            eventSeq = eventSeq,
            expiresAtMs = expiresAtMs,
            destinationPolicy = destinationPolicy,
            encryptedPayload = encrypted.ciphertextBase64,
            encryptedPayloadIv = encrypted.ivBase64,
            wrappedKeys = encrypted.wrappedKeysEncoded
        )
        return SignedEncryptedMessageResult.Ready(
            signOriginMessage(unsignedEnvelope, identityManager, ttlMs)
        )
    }

    /**
     * Creates a cryptographically signed M3 durable CUSTODY_ACK (M3 Section E).
     * Binds acknowledgedMessageKey, sosId, originalSenderId, acknowledging device fingerprint,
     * original payload digest, ACK creation time, and ACK type.
     */
    fun createSignedCustodyAck(
        acknowledgedMessageKey: String,
        sosId: String,
        originalSenderNodeId: String,
        originalPayloadDigest: String,
        identityManager: DeviceIdentityManager,
        nowMs: Long = System.currentTimeMillis(),
        ttlMs: Long = DEFAULT_MESSAGE_TTL_MS
    ): DhootaMessage {
        val identity = identityManager.currentIdentityOrNull()
            ?: throw IllegalStateException("Cannot sign CUSTODY_ACK: device identity unavailable")
        val ackId = "ack|$acknowledgedMessageKey|${identity.nodeId}"
        val messageId = "ackmsg_${acknowledgedMessageKey}_${identity.nodeId}"
        val preSign = DhootaMessage(
            v = SECURITY_PROTOCOL_VERSION,
            type = MessageType.CUSTODY_ACK,
            sosId = sosId,
            senderId = identity.nodeId,
            name = "",
            lat = null,
            lon = null,
            accM = null,
            fixTimeMs = null,
            live = false,
            sentMs = nowMs,
            hops = 0,
            ackId = ackId,
            ackMessageKey = acknowledgedMessageKey,
            originalSenderId = originalSenderNodeId,
            messageId = messageId,
            eventSeq = 0L,
            expiresAtMs = nowMs + ttlMs,
            payloadDigest = originalPayloadDigest,
            destinationPolicy = DestinationPolicies.DIRECT_PEER,
            originPublicKey = identity.signingPublicKeyBase64,
            ackType = CustodyAckTypes.DURABLE_CUSTODY,
            ackReceiverFingerprint = identity.signingKeyFingerprint
        )
        val canonical = CanonicalEnvelopeEncoder.encodeCustodyAckEnvelope(preSign)
        val sig = identityManager.signCanonical(canonical)
        return preSign.copy(originSignature = DeviceIdentityCrypto.encodeBase64(sig))
    }

    fun createSignedIdentityHandshake(
        identityManager: DeviceIdentityManager,
        nowMs: Long = System.currentTimeMillis()
    ): DhootaMessage {
        val identity = identityManager.currentIdentityOrNull()
            ?: throw IllegalStateException("Cannot create IDENTITY_HANDSHAKE: device identity unavailable")
        val unsigned = DhootaMessage(
            v = SECURITY_PROTOCOL_VERSION,
            type = MessageType.IDENTITY_HANDSHAKE,
            sosId = "handshake_${identity.nodeId}",
            senderId = identity.nodeId,
            name = "",
            sentMs = nowMs,
            hops = 0,
            messageId = DhootaProtocol.generateMessageId(MessageType.IDENTITY_HANDSHAKE, nowMs),
            eventSeq = 0L,
            expiresAtMs = nowMs + 10L * 60_000L,
            destinationPolicy = DestinationPolicies.DIRECT_PEER,
            encryptionPublicKey = identity.encryptionPublicKeyBase64
        )
        return signOriginMessage(unsigned, identityManager, ttlMs = 10L * 60_000L)
    }

    const val MAX_RELAY_ATTESTATION_CHAIN = 4
    const val MAX_RELAY_ATTESTATION_BYTES = 2_048

    data class VerifiedRelayAttestationEntry(
        val relayNodeId: String,
        val relaySigningKeyFingerprint: String,
        val hopNumber: Int,
        val attestedAtMs: Long
    )

    /**
     * Optional per-hop relay attestation: signs the forwarding hop WITHOUT modifying any
     * origin-signed field so `originSignature` remains cryptographically valid end-to-end.
     * Supports bounded multi-hop chaining (separated by ';') up to [MAX_RELAY_ATTESTATION_CHAIN]
     * entries and [MAX_RELAY_ATTESTATION_BYTES] bytes.
     */
    fun forwardWithRelayAttestation(
        originalMsg: DhootaMessage,
        nextHops: Int,
        identityManager: DeviceIdentityManager,
        nowMs: Long = System.currentTimeMillis()
    ): DhootaMessage {
        val identity = identityManager.currentIdentityOrNull() ?: return originalMsg.copy(hops = nextHops)
        val msgId = originalMsg.messageId ?: return originalMsg.copy(hops = nextHops)
        val canonical = CanonicalEnvelopeEncoder.encodeRelayAttestation(
            relayNodeId = identity.nodeId,
            messageId = msgId,
            sosId = originalMsg.sosId,
            hops = nextHops,
            attestedAtMs = nowMs
        )
        val sigB64 = DeviceIdentityCrypto.encodeBase64(identityManager.signCanonical(canonical))
        val newEntry = "${identity.nodeId}|${identity.signingPublicKeyBase64}|$nextHops|$nowMs|$sigB64"
        val existingEntries = originalMsg.relayAttestation
            ?.split(';')
            ?.filter { it.isNotBlank() }
            .orEmpty()
        val combined = if (existingEntries.isNotEmpty() && existingEntries.size < MAX_RELAY_ATTESTATION_CHAIN) {
            val candidate = (existingEntries + newEntry).joinToString(";")
            if (candidate.toByteArray(Charsets.UTF_8).size <= MAX_RELAY_ATTESTATION_BYTES) {
                candidate
            } else {
                newEntry
            }
        } else {
            newEntry
        }
        return originalMsg.copy(hops = nextHops, relayAttestation = combined)
    }

    fun verifyOriginSignature(
        msg: DhootaMessage,
        expectedSigningPublicKeyBytes: ByteArray? = null
    ): SignatureVerificationResult {
        if (msg.v != SECURITY_PROTOCOL_VERSION) {
            return SignatureVerificationResult.Invalid("Unsupported protocol version ${msg.v} for signed envelope")
        }
        val pubKeyB64 = msg.originPublicKey
            ?: return SignatureVerificationResult.Invalid("Missing originPublicKey")
        val sigB64 = msg.originSignature
            ?: return SignatureVerificationResult.Invalid("Missing originSignature")
        val pubKeyBytes = DeviceIdentityCrypto.decodeBase64(pubKeyB64)
            ?: return SignatureVerificationResult.Invalid("Malformed originPublicKey Base64")
        val sigBytes = DeviceIdentityCrypto.decodeBase64(sigB64)
            ?: return SignatureVerificationResult.Invalid("Malformed originSignature Base64")

        if (!DeviceIdentityCrypto.validateNodeIdMatchesPublicKey(msg.senderId, pubKeyBytes)) {
            return SignatureVerificationResult.Invalid("senderId does not match originPublicKey")
        }
        if (expectedSigningPublicKeyBytes != null &&
            !DeviceIdentityCrypto.constantTimeEquals(expectedSigningPublicKeyBytes, pubKeyBytes)
        ) {
            return SignatureVerificationResult.Invalid("originPublicKey does not match pinned peer key")
        }

        val computedDigest = CanonicalEnvelopeEncoder.computePayloadDigest(msg)
        if (msg.payloadDigest == null ||
            !DeviceIdentityCrypto.constantTimeEquals(
                msg.payloadDigest.toByteArray(Charsets.UTF_8),
                computedDigest.toByteArray(Charsets.UTF_8)
            )
        ) {
            return SignatureVerificationResult.Invalid("payloadDigest mismatch (payload tampered)")
        }

        val canonical = CanonicalEnvelopeEncoder.encodeOriginEnvelope(msg)
        val ok = DeviceIdentityCrypto.verifyEcdsaSignature(pubKeyBytes, canonical, sigBytes)
        if (!ok) {
            return SignatureVerificationResult.Invalid("ECDSA origin signature verification failed")
        }
        return SignatureVerificationResult.Valid(
            signerNodeId = msg.senderId,
            signerPublicKeyFingerprint = DeviceIdentityCrypto.computePublicKeyFingerprint(pubKeyBytes)
        )
    }

    fun verifyCustodyAckSignature(
        ackMsg: DhootaMessage,
        expectedOriginalMessageKey: String,
        expectedSosId: String,
        expectedOriginalSenderId: String,
        expectedReceiverNodeId: String? = null,
        expectedReceiverSigningKeyBytes: ByteArray? = null,
        expectedOriginalPayloadDigest: String? = null
    ): SignatureVerificationResult {
        if (ackMsg.type != MessageType.CUSTODY_ACK) {
            return SignatureVerificationResult.Invalid("Message is not CUSTODY_ACK")
        }
        if (ackMsg.v != SECURITY_PROTOCOL_VERSION) {
            return SignatureVerificationResult.Invalid("Unsigned or legacy v1 CUSTODY_ACK rejected")
        }
        if (ackMsg.ackMessageKey != expectedOriginalMessageKey) {
            return SignatureVerificationResult.Invalid("CUSTODY_ACK messageKey does not match expected message")
        }
        if (ackMsg.sosId != expectedSosId) {
            return SignatureVerificationResult.Invalid("CUSTODY_ACK sosId mismatch")
        }
        if (ackMsg.originalSenderId != expectedOriginalSenderId) {
            return SignatureVerificationResult.Invalid("CUSTODY_ACK originalSenderId mismatch")
        }
        if (ackMsg.ackType != CustodyAckTypes.DURABLE_CUSTODY) {
            return SignatureVerificationResult.Invalid("Unsupported CUSTODY_ACK ackType")
        }
        if (expectedReceiverNodeId != null && ackMsg.senderId != expectedReceiverNodeId) {
            return SignatureVerificationResult.Invalid("CUSTODY_ACK acknowledging device mismatch")
        }
        if (expectedOriginalPayloadDigest != null && ackMsg.payloadDigest != expectedOriginalPayloadDigest) {
            return SignatureVerificationResult.Invalid("CUSTODY_ACK payloadDigest does not match original message")
        }

        val pubKeyB64 = ackMsg.originPublicKey
            ?: return SignatureVerificationResult.Invalid("Missing CUSTODY_ACK signer public key")
        val sigB64 = ackMsg.originSignature
            ?: return SignatureVerificationResult.Invalid("Missing CUSTODY_ACK signature")
        val pubKeyBytes = DeviceIdentityCrypto.decodeBase64(pubKeyB64)
            ?: return SignatureVerificationResult.Invalid("Malformed CUSTODY_ACK public key")
        val sigBytes = DeviceIdentityCrypto.decodeBase64(sigB64)
            ?: return SignatureVerificationResult.Invalid("Malformed CUSTODY_ACK signature")

        if (!DeviceIdentityCrypto.validateNodeIdMatchesPublicKey(ackMsg.senderId, pubKeyBytes)) {
            return SignatureVerificationResult.Invalid("CUSTODY_ACK senderId does not match signer public key")
        }
        val actualFingerprint = DeviceIdentityCrypto.computePublicKeyFingerprint(pubKeyBytes)
        if (ackMsg.ackReceiverFingerprint != actualFingerprint) {
            return SignatureVerificationResult.Invalid("CUSTODY_ACK receiver fingerprint mismatch")
        }
        if (expectedReceiverSigningKeyBytes != null &&
            !DeviceIdentityCrypto.constantTimeEquals(expectedReceiverSigningKeyBytes, pubKeyBytes)
        ) {
            return SignatureVerificationResult.Invalid("CUSTODY_ACK signer key does not match pinned peer key")
        }

        val canonical = CanonicalEnvelopeEncoder.encodeCustodyAckEnvelope(ackMsg)
        val ok = DeviceIdentityCrypto.verifyEcdsaSignature(pubKeyBytes, canonical, sigBytes)
        if (!ok) {
            return SignatureVerificationResult.Invalid("CUSTODY_ACK ECDSA signature verification failed")
        }
        return SignatureVerificationResult.Valid(
            signerNodeId = ackMsg.senderId,
            signerPublicKeyFingerprint = actualFingerprint
        )
    }

    fun verifyRelayAttestation(msg: DhootaMessage): Boolean =
        verifyRelayAttestationChain(msg) != null

    /**
     * Verifies every entry in a single or chained `relayAttestation` field.
     * Fails closed (returns null) if any entry is malformed, forged, exceeds chain/byte bounds,
     * has non-monotonic hops, or fails ECDSA signature / nodeId binding verification.
     */
    fun verifyRelayAttestationChain(msg: DhootaMessage): List<VerifiedRelayAttestationEntry>? {
        val raw = msg.relayAttestation ?: return null
        if (raw.isBlank() || raw.toByteArray(Charsets.UTF_8).size > MAX_RELAY_ATTESTATION_BYTES) return null
        val messageId = msg.messageId ?: return null
        val segments = raw.split(';')
        if (segments.isEmpty() || segments.size > MAX_RELAY_ATTESTATION_CHAIN) return null

        val verified = mutableListOf<VerifiedRelayAttestationEntry>()
        var prevHop = 0
        for (segment in segments) {
            val parts = segment.split('|')
            if (parts.size != 5) return null
            val relayNodeId = parts[0]
            val relayPubKeyBytes = DeviceIdentityCrypto.decodeBase64(parts[1]) ?: return null
            val attestedHops = parts[2].toIntOrNull() ?: return null
            val attestedAtMs = parts[3].toLongOrNull() ?: return null
            val sigBytes = DeviceIdentityCrypto.decodeBase64(parts[4]) ?: return null

            if (attestedHops <= prevHop || attestedHops > MAX_RELAY_HOPS) return null
            if (!DeviceIdentityCrypto.validateNodeIdMatchesPublicKey(relayNodeId, relayPubKeyBytes)) return null
            val canonical = CanonicalEnvelopeEncoder.encodeRelayAttestation(
                relayNodeId = relayNodeId,
                messageId = messageId,
                sosId = msg.sosId,
                hops = attestedHops,
                attestedAtMs = attestedAtMs
            )
            if (!DeviceIdentityCrypto.verifyEcdsaSignature(relayPubKeyBytes, canonical, sigBytes)) {
                return null
            }
            verified += VerifiedRelayAttestationEntry(
                relayNodeId = relayNodeId,
                relaySigningKeyFingerprint = DeviceIdentityCrypto.computePublicKeyFingerprint(relayPubKeyBytes),
                hopNumber = attestedHops,
                attestedAtMs = attestedAtMs
            )
            prevHop = attestedHops
        }
        if (verified.last().hopNumber != msg.hops) return null
        return verified
    }
}

sealed class ProtocolValidationResult {
    data class Valid(val message: DhootaMessage) : ProtocolValidationResult()
    data class Rejected(val code: String, val reason: String) : ProtocolValidationResult()
}

/**
 * Strict fail-closed protocol boundary validator (M3 Section I).
 * Runs BEFORE any MeshRouter, Room persistence, or UI state mutation.
 */
object DhootaProtocolValidator {

    fun validateRawPayload(
        bytes: ByteArray,
        nowMs: Long = System.currentTimeMillis(),
        requireSignedV2: Boolean = true
    ): ProtocolValidationResult {
        if (bytes.isEmpty()) {
            return ProtocolValidationResult.Rejected("EMPTY_PAYLOAD", "Payload is empty")
        }
        if (bytes.size > MAX_WIRE_MESSAGE_BYTES) {
            return ProtocolValidationResult.Rejected(
                "OVERSIZED_PAYLOAD",
                "Payload exceeds maximum allowed wire size ($MAX_WIRE_MESSAGE_BYTES bytes)"
            )
        }
        val decoded = DhootaProtocol.decode(bytes)
            ?: return ProtocolValidationResult.Rejected("MALFORMED_JSON", "Malformed JSON or unsupported version/type")
        return validateMessage(decoded, nowMs = nowMs, requireSignedV2 = requireSignedV2)
    }

    fun validateMessage(
        msg: DhootaMessage,
        nowMs: Long = System.currentTimeMillis(),
        requireSignedV2: Boolean = true,
        allowUncertainClockQuarantine: Boolean = false
    ): ProtocolValidationResult {
        // 1. Version enforcement
        if (msg.v != PROTOCOL_VERSION && msg.v != SECURITY_PROTOCOL_VERSION) {
            return ProtocolValidationResult.Rejected("UNSUPPORTED_VERSION", "Unsupported protocol version ${msg.v}")
        }
        if (requireSignedV2 && msg.v < SECURITY_PROTOCOL_VERSION) {
            return ProtocolValidationResult.Rejected("UNSIGNED_V1_REJECTED", "Protocol v1 unsigned message rejected in M3 security mode")
        }

        // 2. Identifier & string bounds
        if (msg.sosId.isBlank() || msg.sosId.length > MAX_IDENTIFIER_LENGTH) {
            return ProtocolValidationResult.Rejected("INVALID_SOS_ID", "Invalid sosId")
        }
        if (msg.senderId.isBlank() || msg.senderId.length > MAX_IDENTIFIER_LENGTH) {
            return ProtocolValidationResult.Rejected("INVALID_SENDER_ID", "Invalid senderId")
        }
        if (msg.name.length > MAX_DISPLAY_NAME_LENGTH) {
            return ProtocolValidationResult.Rejected("INVALID_NAME", "Display name exceeds maximum length")
        }

        // 3. Hop count bounds
        if (msg.hops < 0 || msg.hops > MAX_RELAY_HOPS) {
            return ProtocolValidationResult.Rejected("INVALID_HOPS", "Hop count ${msg.hops} out of bounds 0..$MAX_RELAY_HOPS")
        }

        // 4. Coordinates & accuracy bounds
        if ((msg.lat == null) != (msg.lon == null)) {
            return ProtocolValidationResult.Rejected("UNPAIRED_COORDINATES", "Latitude and longitude must both be present or null")
        }
        if (msg.lat != null && msg.lon != null) {
            if (!msg.lat.isFinite() || msg.lat < -90.0 || msg.lat > 90.0) {
                return ProtocolValidationResult.Rejected("INVALID_LATITUDE", "Latitude out of bounds [-90, 90]")
            }
            if (!msg.lon.isFinite() || msg.lon < -180.0 || msg.lon > 180.0) {
                return ProtocolValidationResult.Rejected("INVALID_LONGITUDE", "Longitude out of bounds [-180, 180]")
            }
        }
        if (msg.accM != null && (!msg.accM.isFinite() || msg.accM < 0f || msg.accM > 100_000f)) {
            return ProtocolValidationResult.Rejected("INVALID_ACCURACY", "Accuracy out of bounds")
        }

        // 5. Timestamps & clock-skew bounds
        if (msg.sentMs <= 0L) {
            return ProtocolValidationResult.Rejected("INVALID_TIMESTAMP", "Non-positive sentMs timestamp")
        }
        if (!allowUncertainClockQuarantine && msg.sentMs > nowMs + MAX_FUTURE_CLOCK_SKEW_MS) {
            return ProtocolValidationResult.Rejected("FUTURE_TIMESTAMP", "Timestamp exceeds allowed future clock skew")
        }
        if (msg.eventSeq < 0L) {
            return ProtocolValidationResult.Rejected("INVALID_SEQ", "Negative eventSeq")
        }

        // 6. Protocol v2 mandatory security metadata & cryptographic signature check
        if (msg.v >= SECURITY_PROTOCOL_VERSION) {
            val messageId = msg.messageId
            if (messageId.isNullOrBlank() || messageId.length > MAX_IDENTIFIER_LENGTH) {
                return ProtocolValidationResult.Rejected("MISSING_MESSAGE_ID", "Missing or oversized messageId")
            }
            val expiresAt = msg.expiresAtMs
                ?: return ProtocolValidationResult.Rejected("MISSING_EXPIRY", "Missing expiresAtMs")
            if (expiresAt <= msg.sentMs) {
                return ProtocolValidationResult.Rejected("INVALID_EXPIRY", "expiresAtMs must be after sentMs")
            }
            if (!allowUncertainClockQuarantine && nowMs >= expiresAt) {
                return ProtocolValidationResult.Rejected("EXPIRED_MESSAGE", "Message has expired")
            }
            val policy = msg.destinationPolicy
            if (policy == null || policy !in DestinationPolicies.ALL_VALID) {
                return ProtocolValidationResult.Rejected("INVALID_DESTINATION_POLICY", "Invalid destinationPolicy")
            }

            // If E2EE policy is declared, encrypted fields MUST be present (no plaintext downgrade)
            if (DestinationPolicies.requiresEndToEndEncryption(policy)) {
                if (msg.encryptedPayload.isNullOrBlank() ||
                    msg.encryptedPayloadIv.isNullOrBlank() ||
                    msg.wrappedKeys.isNullOrBlank()
                ) {
                    return ProtocolValidationResult.Rejected("INCOMPLETE_E2EE_ENVELOPE", "E2EE message missing ciphertext, IV, or wrapped keys")
                }
            }

            // If relayAttestation is attached, enforce byte/chain bounds and reject forged attestations
            if (msg.relayAttestation != null) {
                if (DhootaMessageSigner.verifyRelayAttestationChain(msg) == null) {
                    return ProtocolValidationResult.Rejected("INVALID_RELAY_ATTESTATION", "Relay attestation is malformed, oversized, or forged")
                }
            }

            if (msg.type == MessageType.CUSTODY_ACK) {
                if (msg.ackId.isNullOrBlank() || msg.ackMessageKey.isNullOrBlank() || msg.originalSenderId.isNullOrBlank()) {
                    return ProtocolValidationResult.Rejected("INVALID_CUSTODY_ACK", "CUSTODY_ACK missing required metadata")
                }
                val sigCheck = DhootaMessageSigner.verifyCustodyAckSignature(
                    ackMsg = msg,
                    expectedOriginalMessageKey = msg.ackMessageKey,
                    expectedSosId = msg.sosId,
                    expectedOriginalSenderId = msg.originalSenderId
                )
                if (sigCheck is SignatureVerificationResult.Invalid) {
                    return ProtocolValidationResult.Rejected("INVALID_SIGNATURE", sigCheck.reason)
                }
            } else {
                val sigCheck = DhootaMessageSigner.verifyOriginSignature(msg)
                if (sigCheck is SignatureVerificationResult.Invalid) {
                    return ProtocolValidationResult.Rejected("INVALID_SIGNATURE", sigCheck.reason)
                }
            }
        }

        return ProtocolValidationResult.Valid(msg)
    }
}

sealed class ReplayCheckResult {
    data object Accepted : ReplayCheckResult()
    data class DuplicateMessageRejected(val messageId: String) : ReplayCheckResult()
    data class DuplicateCustodyAckIdempotent(val messageId: String) : ReplayCheckResult()
    data class ExpiredMessageRejected(val messageId: String) : ReplayCheckResult()
    data class FutureTimestampRejected(val messageId: String) : ReplayCheckResult()
    data class StaleSequenceRejected(val sosId: String, val receivedSeq: Long, val latestSeq: Long) : ReplayCheckResult()
    data class CancelledSosResurrectionRejected(val sosId: String) : ReplayCheckResult()
    data class CrossOriginMutationRejected(val sosId: String, val expectedOrigin: String, val receivedOrigin: String) : ReplayCheckResult()
}

/**
 * Persistent Room-backed replay protection & monotonic event ordering engine (M3 Section H).
 *
 * Guarantees (surviving process death):
 * 1. Exact duplicate messageId is rejected (or handled idempotently for CUSTODY_ACK).
 * 2. Expired messages and excessively future-skewed timestamps are rejected.
 * 3. Older UPDATE / SOS with eventSeq <= latestAcceptedSeq cannot overwrite newer SOS state.
 * 4. CANCEL from a different originNodeId cannot cancel another device's SOS.
 * 5. Cancelled SOS records are permanently tombstoned in `sos_sequence_state` and cannot be resurrected.
 */
class ReplayProtectionEngine(
    private val database: DhootaDatabase
) {
    private val dao = database.replayProtectionDao()

    suspend fun evaluateAndRecord(
        msg: DhootaMessage,
        nowMs: Long = System.currentTimeMillis()
    ): ReplayCheckResult {
        val messageId = msg.messageId ?: "${msg.type.name}|${msg.sosId}|${msg.senderId}|${msg.sentMs}|${msg.eventSeq}"
        val expiresAtMs = msg.expiresAtMs ?: (msg.sentMs + DEFAULT_MESSAGE_TTL_MS)

        if (msg.sentMs > nowMs + MAX_FUTURE_CLOCK_SKEW_MS) {
            return ReplayCheckResult.FutureTimestampRejected(messageId)
        }
        if (nowMs >= expiresAtMs) {
            return ReplayCheckResult.ExpiredMessageRejected(messageId)
        }

        return database.withTransaction {
            val existingReplay = dao.getReplayRecord(messageId)
            if (existingReplay != null) {
                return@withTransaction if (msg.type == MessageType.CUSTODY_ACK) {
                    ReplayCheckResult.DuplicateCustodyAckIdempotent(messageId)
                } else {
                    ReplayCheckResult.DuplicateMessageRejected(messageId)
                }
            }

            if (msg.type == MessageType.SOS || msg.type == MessageType.UPDATE || msg.type == MessageType.CANCEL) {
                val seqState = dao.getSosSequence(msg.sosId)
                if (seqState != null) {
                    // Origin binding: only the original SOS signer may UPDATE or CANCEL this sosId
                    if (seqState.originNodeId != msg.senderId) {
                        return@withTransaction ReplayCheckResult.CrossOriginMutationRejected(
                            sosId = msg.sosId,
                            expectedOrigin = seqState.originNodeId,
                            receivedOrigin = msg.senderId
                        )
                    }
                    // Cancellation tombstone: once cancelled, NEVER allow resurrection
                    if (seqState.cancelled) {
                        return@withTransaction ReplayCheckResult.CancelledSosResurrectionRejected(msg.sosId)
                    }
                    // Monotonic ordering: older or equal sequence cannot overwrite newer state
                    if (msg.eventSeq <= seqState.latestAcceptedSeq) {
                        return@withTransaction ReplayCheckResult.StaleSequenceRejected(
                            sosId = msg.sosId,
                            receivedSeq = msg.eventSeq,
                            latestSeq = seqState.latestAcceptedSeq
                        )
                    }
                }

                dao.upsertSosSequence(
                    SosSequenceEntity(
                        sosId = msg.sosId,
                        originNodeId = msg.senderId,
                        latestAcceptedSeq = msg.eventSeq,
                        latestEventTimestampMs = msg.sentMs,
                        cancelled = msg.type == MessageType.CANCEL,
                        updatedAtMs = nowMs
                    )
                )
            }

            dao.insertReplayRecord(
                ReplayRecordEntity(
                    messageId = messageId,
                    sosId = msg.sosId,
                    originNodeId = msg.senderId,
                    eventType = msg.type.name,
                    eventSeq = msg.eventSeq,
                    createdAtMs = msg.sentMs,
                    expiresAtMs = expiresAtMs,
                    recordedAtMs = nowMs
                )
            )
            ReplayCheckResult.Accepted
        }
    }

    suspend fun pruneExpiredRecords(nowMs: Long = System.currentTimeMillis()): Int =
        dao.pruneExpiredReplayRecords(nowMs)
}
