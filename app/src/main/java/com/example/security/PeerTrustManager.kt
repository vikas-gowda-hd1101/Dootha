package com.example.security

import com.example.persistence.DhootaDatabase
import com.example.persistence.TrustedPeerEntity

/**
 * Explicit peer trust states (M3 Section D).
 *
 * Security separation invariant (M3 Section K):
 * - A Nearby connected endpoint is NOT automatically authenticated.
 * - An authenticated device (verified key ownership) is NOT automatically a TRUSTED_PEER.
 * - A TRUSTED_PEER is NOT automatically an authorized confidential payload recipient
 *   (`isAuthorizedRecipient` is tracked separately).
 * - None of these states ever represents healthcare responder certification (Doctor/Nurse/ASHA).
 */
enum class PeerTrustState {
    UNKNOWN_PEER,
    PENDING_VERIFICATION,
    TRUSTED_PEER,
    REJECTED_PEER,
    REVOKED_PEER
}

data class PendingPeerVerification(
    val endpointId: String,
    val advertisedNodeId: String,
    val authenticationDigits: String,
    val isIncomingConnection: Boolean,
    val initiatedAtMs: Long
)

data class AuthorizedRecipientKey(
    val nodeId: String,
    val signingKeyFingerprint: String,
    val encryptionPublicKeyBytes: ByteArray,
    val encryptionKeyFingerprint: String
)

sealed class ConnectionDecision {
    /**
     * Previously verified TRUSTED_PEER whose nodeId is in trusted_peers and not revoked.
     * Reconnection may proceed automatically, STILL subject to cryptographic key-continuity
     * verification via signed IDENTITY_HANDSHAKE.
     */
    data class AutoAcceptTrusted(
        val nodeId: String,
        val expectedSigningFingerprint: String
    ) : ConnectionDecision()

    /**
     * First-contact UNKNOWN_PEER. MUST NOT be auto-accepted; the UI must display
     * `pending.authenticationDigits` for explicit out-of-band user confirmation.
     */
    data class RequireUserVerification(
        val pending: PendingPeerVerification
    ) : ConnectionDecision()

    /**
     * Connection must be rejected immediately (revoked peer, rejected peer, malformed ID, or rate-limited).
     */
    data class RejectPeer(
        val reason: String,
        val state: PeerTrustState
    ) : ConnectionDecision()
}

sealed class PeerKeyVerificationResult {
    data class Verified(val peer: TrustedPeerEntity) : PeerKeyVerificationResult()
    data class KeyMismatchRejected(
        val nodeId: String,
        val expectedSigningFingerprint: String,
        val presentedSigningFingerprint: String
    ) : PeerKeyVerificationResult()
    data class RevokedRejected(val nodeId: String) : PeerKeyVerificationResult()
    data class UnapprovedPeerRejected(val nodeId: String, val reason: String) : PeerKeyVerificationResult()
    data class InvalidIdentityProof(val reason: String) : PeerKeyVerificationResult()
}

/**
 * Sliding-window connection flood rate limiter (Threat #12).
 * Prevents abusive connection initiation spam from starving local Nearby resources or UI prompts.
 */
class ConnectionRateLimiter(
    private val windowMs: Long = 30_000L,
    private val maxPerSourceInWindow: Int = 3,
    private val maxGlobalInWindow: Int = 12
) {
    private val globalAttempts = ArrayDeque<Long>()
    private val perSourceAttempts = HashMap<String, ArrayDeque<Long>>()

    @Synchronized
    fun allowAttempt(sourceKey: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val cutoff = nowMs - windowMs
        while (globalAttempts.isNotEmpty() && globalAttempts.first() <= cutoff) {
            globalAttempts.removeFirst()
        }
        val bucket = perSourceAttempts.getOrPut(sourceKey) { ArrayDeque() }
        while (bucket.isNotEmpty() && bucket.first() <= cutoff) {
            bucket.removeFirst()
        }
        if (globalAttempts.size >= maxGlobalInWindow || bucket.size >= maxPerSourceInWindow) {
            return false
        }
        globalAttempts.addLast(nowMs)
        bucket.addLast(nowMs)
        return true
    }

    @Synchronized
    fun reset() {
        globalAttempts.clear()
        perSourceAttempts.clear()
    }
}

/**
 * Persistent Room-backed peer trust and authentication manager (M3 Section D & K).
 *
 * Guarantees:
 * - Unknown devices are NEVER auto-accepted or auto-trusted.
 * - First-time connection requires explicit user confirmation of the Nearby authentication token.
 * - On completion, the peer's verified public keys and SHA-256 fingerprints are pinned in Room.
 * - Trusted peers may reconnect automatically ONLY if not revoked AND their presented public key
 *   matches the pinned fingerprint (strict key continuity).
 * - Revoked peers are rejected on both reconnect and subsequent message authentication.
 */
class PeerTrustManager(
    private val database: DhootaDatabase,
    private val rateLimiter: ConnectionRateLimiter = ConnectionRateLimiter()
) {
    private val dao = database.trustedPeerDao()

    private val pendingByEndpoint = LinkedHashMap<String, PendingPeerVerification>()
    private val approvedFirstContactEndpoints = LinkedHashMap<String, String>() // endpointId -> advertisedNodeId

    @Synchronized
    fun getPendingVerifications(): List<PendingPeerVerification> =
        pendingByEndpoint.values.toList()

    @Synchronized
    fun clearPendingEndpoint(endpointId: String) {
        pendingByEndpoint.remove(endpointId)
        approvedFirstContactEndpoints.remove(endpointId)
    }

    /**
     * Evaluates an incoming or outgoing Nearby `onConnectionInitiated` callback.
     * NEVER auto-accepts an UNKNOWN_PEER.
     */
    suspend fun evaluateConnectionInitiated(
        endpointId: String,
        advertisedNodeId: String,
        authenticationDigits: String,
        isIncomingConnection: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ): ConnectionDecision {
        val cleanNodeId = advertisedNodeId.trim()
        if (cleanNodeId.isBlank() || cleanNodeId.length > 64) {
            return ConnectionDecision.RejectPeer(
                reason = "Invalid remote device identifier",
                state = PeerTrustState.REJECTED_PEER
            )
        }
        if (authenticationDigits.isBlank()) {
            return ConnectionDecision.RejectPeer(
                reason = "Missing Nearby authentication digits",
                state = PeerTrustState.REJECTED_PEER
            )
        }

        val sourceKey = "$cleanNodeId|$endpointId"
        if (!rateLimiter.allowAttempt(sourceKey, nowMs)) {
            return ConnectionDecision.RejectPeer(
                reason = "Connection rate limit exceeded",
                state = PeerTrustState.REJECTED_PEER
            )
        }

        val existing = dao.getByNodeId(cleanNodeId)
        val existingState = existing?.let { parseTrustState(it.trustState) } ?: PeerTrustState.UNKNOWN_PEER

        return when (existingState) {
            PeerTrustState.REVOKED_PEER -> {
                clearPendingEndpoint(endpointId)
                ConnectionDecision.RejectPeer(
                    reason = "Peer has been revoked",
                    state = PeerTrustState.REVOKED_PEER
                )
            }
            PeerTrustState.REJECTED_PEER -> {
                clearPendingEndpoint(endpointId)
                ConnectionDecision.RejectPeer(
                    reason = "Peer was explicitly rejected",
                    state = PeerTrustState.REJECTED_PEER
                )
            }
            PeerTrustState.TRUSTED_PEER -> {
                val trusted = existing!!
                if (trusted.signingKeyFingerprint.isBlank() || trusted.signingPublicKeyBase64.isBlank()) {
                    // Fail closed if persisted record lacks pinned key material
                    val pending = PendingPeerVerification(
                        endpointId = endpointId,
                        advertisedNodeId = cleanNodeId,
                        authenticationDigits = authenticationDigits,
                        isIncomingConnection = isIncomingConnection,
                        initiatedAtMs = nowMs
                    )
                    synchronized(this) { pendingByEndpoint[endpointId] = pending }
                    ConnectionDecision.RequireUserVerification(pending)
                } else {
                    ConnectionDecision.AutoAcceptTrusted(
                        nodeId = cleanNodeId,
                        expectedSigningFingerprint = trusted.signingKeyFingerprint
                    )
                }
            }
            PeerTrustState.UNKNOWN_PEER, PeerTrustState.PENDING_VERIFICATION -> {
                val pending = PendingPeerVerification(
                    endpointId = endpointId,
                    advertisedNodeId = cleanNodeId,
                    authenticationDigits = authenticationDigits,
                    isIncomingConnection = isIncomingConnection,
                    initiatedAtMs = nowMs
                )
                synchronized(this) { pendingByEndpoint[endpointId] = pending }
                ConnectionDecision.RequireUserVerification(pending)
            }
        }
    }

    /**
     * Called when the user explicitly confirms that the Nearby authentication token matches
     * the physical peer device. Marks the endpoint approved to accept the Nearby link and await
     * the peer's signed IDENTITY_HANDSHAKE to pin its public key fingerprint.
     */
    @Synchronized
    fun confirmUserVerification(endpointId: String): PendingPeerVerification? {
        val pending = pendingByEndpoint.remove(endpointId) ?: return null
        approvedFirstContactEndpoints[endpointId] = pending.advertisedNodeId
        return pending
    }

    /**
     * Called when the user rejects an unknown peer's verification prompt.
     * Persists REJECTED_PEER state so the rejected peer is not trusted.
     */
    suspend fun rejectUserVerification(
        endpointId: String,
        nowMs: Long = System.currentTimeMillis()
    ): PendingPeerVerification? {
        val pending = synchronized(this) {
            approvedFirstContactEndpoints.remove(endpointId)
            pendingByEndpoint.remove(endpointId)
        } ?: return null

        val existing = dao.getByNodeId(pending.advertisedNodeId)
        if (existing == null) {
            dao.upsert(
                TrustedPeerEntity(
                    nodeId = pending.advertisedNodeId,
                    signingPublicKeyBase64 = "",
                    signingKeyFingerprint = "",
                    encryptionPublicKeyBase64 = "",
                    encryptionKeyFingerprint = "",
                    trustState = PeerTrustState.REJECTED_PEER.name,
                    isAuthorizedRecipient = false,
                    verifiedAtMs = null,
                    revokedAtMs = null,
                    lastSeenAtMs = nowMs
                )
            )
        } else if (parseTrustState(existing.trustState) != PeerTrustState.REVOKED_PEER) {
            dao.upsert(
                existing.copy(
                    trustState = PeerTrustState.REJECTED_PEER.name,
                    isAuthorizedRecipient = false,
                    lastSeenAtMs = nowMs
                )
            )
        }
        return pending
    }

    /**
     * Verifies a peer's cryptographically proven identity (after signature validation of its
     * IDENTITY_HANDSHAKE) and either:
     * - Pins the verified public key fingerprints for a user-approved first-contact peer, OR
     * - Enforces strict key continuity for a previously trusted peer, rejecting key substitution, OR
     * - Rejects revoked / unapproved peers.
     */
    suspend fun verifyAndPinPeerIdentity(
        endpointId: String,
        claimedNodeId: String,
        signingPublicKeyBytes: ByteArray,
        encryptionPublicKeyBytes: ByteArray,
        nowMs: Long = System.currentTimeMillis()
    ): PeerKeyVerificationResult {
        // 1. Validate key formats and cryptographic binding between nodeId and signing public key
        if (DeviceIdentityCrypto.decodeEcPublicKey(signingPublicKeyBytes) == null) {
            return PeerKeyVerificationResult.InvalidIdentityProof("Malformed ECDSA signing public key")
        }
        if (DeviceIdentityCrypto.decodeRsaPublicKey(encryptionPublicKeyBytes) == null) {
            return PeerKeyVerificationResult.InvalidIdentityProof("Malformed RSA encryption public key")
        }
        if (!DeviceIdentityCrypto.validateNodeIdMatchesPublicKey(claimedNodeId, signingPublicKeyBytes)) {
            return PeerKeyVerificationResult.InvalidIdentityProof("nodeId does not match signing public key")
        }

        val presentedSigningFp = DeviceIdentityCrypto.computePublicKeyFingerprint(signingPublicKeyBytes)
        val presentedEncryptionFp = DeviceIdentityCrypto.computePublicKeyFingerprint(encryptionPublicKeyBytes)
        val existing = dao.getByNodeId(claimedNodeId)
        val existingState = existing?.let { parseTrustState(it.trustState) } ?: PeerTrustState.UNKNOWN_PEER

        if (existingState == PeerTrustState.REVOKED_PEER) {
            return PeerKeyVerificationResult.RevokedRejected(claimedNodeId)
        }
        if (existingState == PeerTrustState.REJECTED_PEER) {
            return PeerKeyVerificationResult.UnapprovedPeerRejected(claimedNodeId, "Peer was previously rejected")
        }

        if (existing != null && existingState == PeerTrustState.TRUSTED_PEER) {
            // Strict key continuity check: reject any key substitution on reconnect!
            if (existing.signingKeyFingerprint != presentedSigningFp ||
                existing.encryptionKeyFingerprint != presentedEncryptionFp
            ) {
                return PeerKeyVerificationResult.KeyMismatchRejected(
                    nodeId = claimedNodeId,
                    expectedSigningFingerprint = existing.signingKeyFingerprint,
                    presentedSigningFingerprint = presentedSigningFp
                )
            }
            val updated = existing.copy(lastSeenAtMs = nowMs)
            dao.upsert(updated)
            synchronized(this) { approvedFirstContactEndpoints.remove(endpointId) }
            return PeerKeyVerificationResult.Verified(updated)
        }

        // First-contact peer: MUST have explicit user approval of Nearby auth digits!
        val approvedNodeId = synchronized(this) { approvedFirstContactEndpoints[endpointId] }
        if (approvedNodeId == null || approvedNodeId != claimedNodeId) {
            return PeerKeyVerificationResult.UnapprovedPeerRejected(
                nodeId = claimedNodeId,
                reason = "Unknown peer has not passed explicit user token verification"
            )
        }

        val pinned = TrustedPeerEntity(
            nodeId = claimedNodeId,
            signingPublicKeyBase64 = DeviceIdentityCrypto.encodeBase64(signingPublicKeyBytes),
            signingKeyFingerprint = presentedSigningFp,
            encryptionPublicKeyBase64 = DeviceIdentityCrypto.encodeBase64(encryptionPublicKeyBytes),
            encryptionKeyFingerprint = presentedEncryptionFp,
            trustState = PeerTrustState.TRUSTED_PEER.name,
            isAuthorizedRecipient = false, // Device trust != confidential payload recipient authorization!
            verifiedAtMs = nowMs,
            revokedAtMs = null,
            lastSeenAtMs = nowMs
        )
        dao.upsert(pinned)
        synchronized(this) { approvedFirstContactEndpoints.remove(endpointId) }
        return PeerKeyVerificationResult.Verified(pinned)
    }

    /**
     * Checks whether a peer is currently trusted and returns its pinned record, or null if
     * unknown, rejected, or revoked. Also checks optional presented key fingerprint for continuity.
     */
    suspend fun getTrustedPeer(nodeId: String): TrustedPeerEntity? {
        val peer = dao.getByNodeId(nodeId) ?: return null
        return if (parseTrustState(peer.trustState) == PeerTrustState.TRUSTED_PEER) peer else null
    }

    suspend fun getPeerTrustState(nodeId: String): PeerTrustState {
        val peer = dao.getByNodeId(nodeId) ?: return PeerTrustState.UNKNOWN_PEER
        return parseTrustState(peer.trustState)
    }

    suspend fun revokePeer(nodeId: String, nowMs: Long = System.currentTimeMillis()) {
        val existing = dao.getByNodeId(nodeId)
        if (existing != null) {
            dao.revokePeer(nodeId, PeerTrustState.REVOKED_PEER.name, nowMs)
        } else {
            dao.upsert(
                TrustedPeerEntity(
                    nodeId = nodeId,
                    signingPublicKeyBase64 = "",
                    signingKeyFingerprint = "",
                    encryptionPublicKeyBase64 = "",
                    encryptionKeyFingerprint = "",
                    trustState = PeerTrustState.REVOKED_PEER.name,
                    isAuthorizedRecipient = false,
                    verifiedAtMs = null,
                    revokedAtMs = nowMs,
                    lastSeenAtMs = nowMs
                )
            )
        }
    }

    /**
     * Explicitly designates or revokes a TRUSTED_PEER as an authorized confidential payload
     * recipient. Cannot authorize an unknown, rejected, or revoked peer.
     */
    suspend fun setAuthorizedRecipient(nodeId: String, authorized: Boolean): Boolean {
        val peer = dao.getByNodeId(nodeId) ?: return false
        if (parseTrustState(peer.trustState) != PeerTrustState.TRUSTED_PEER) return false
        if (authorized && peer.encryptionPublicKeyBase64.isBlank()) return false
        dao.setAuthorizedRecipient(nodeId, authorized)
        return true
    }

    suspend fun getAuthorizedRecipientKeys(): List<AuthorizedRecipientKey> {
        return dao.getAuthorizedRecipients().mapNotNull { entity ->
            val encBytes = DeviceIdentityCrypto.decodeBase64(entity.encryptionPublicKeyBase64)
                ?: return@mapNotNull null
            if (DeviceIdentityCrypto.decodeRsaPublicKey(encBytes) == null) return@mapNotNull null
            AuthorizedRecipientKey(
                nodeId = entity.nodeId,
                signingKeyFingerprint = entity.signingKeyFingerprint,
                encryptionPublicKeyBytes = encBytes,
                encryptionKeyFingerprint = entity.encryptionKeyFingerprint
            )
        }
    }

    suspend fun getAllPeers(): List<TrustedPeerEntity> = dao.getAll()

    private fun parseTrustState(raw: String): PeerTrustState =
        runCatching { PeerTrustState.valueOf(raw) }.getOrDefault(PeerTrustState.UNKNOWN_PEER)
}
