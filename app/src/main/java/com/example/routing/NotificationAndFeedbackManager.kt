package com.example.routing

import com.example.core.DEFAULT_MESSAGE_TTL_MS
import com.example.core.DhootaMessage
import com.example.core.DhootaProtocol
import com.example.core.MAX_WIRE_MESSAGE_BYTES
import com.example.core.MessageType
import com.example.core.SECURITY_PROTOCOL_VERSION
import com.example.persistence.DhootaDatabase
import com.example.persistence.MessageLifecycleStates
import com.example.persistence.NotificationSuppressionEntity
import com.example.persistence.RateLimitEventEntity
import com.example.persistence.ResponderFeedbackDeliveryStates
import com.example.persistence.ResponderFeedbackEntity
import com.example.security.DestinationPolicies
import com.example.security.DeviceIdentityManager
import com.example.security.DhootaMessageSigner
import com.example.security.SignatureVerificationResult

data class NotificationGateConfig(
    val maxAlertsPerOriginInWindow: Int = 2,
    val maxGlobalAlertsInWindow: Int = 5,
    val rateWindowMs: Long = 5L * 60_000L,
    val suppressionTtlMs: Long = DEFAULT_MESSAGE_TTL_MS
)

enum class NotificationDecisionType {
    SHOW_EMERGENCY_ALERT,
    SHOW_MINIMAL_CARRIER_BADGE_ONLY,
    SUPPRESS_DUPLICATE,
    SUPPRESS_RATE_LIMITED,
    SUPPRESS_EXPIRED_OR_UNCERTAIN,
    SUPPRESS_UNVERIFIED,
    SUPPRESS_CANCELLED,
    SUPPRESS_USER_OPTED_OUT
}

data class NotificationGateInput(
    val sosId: String,
    val originNodeId: String,
    val messageId: String,
    val destinationPolicy: String,
    val originVerified: Boolean,
    val freshnessState: LifecycleFreshnessState,
    val isCancelled: Boolean,
    val localIsAuthorizedRecipient: Boolean = false,
    val localIsAuthorizedCommunityHelper: Boolean = false,
    /** ALWAYS false in M4 until a real healthcare credential issuance system exists. */
    val localHasVerifiedHealthcareCredential: Boolean = false,
    val userAlertsConsented: Boolean = true,
    val nowMs: Long = System.currentTimeMillis()
)

data class NotificationDecision(
    val type: NotificationDecisionType,
    val playAlarmAndFullScreen: Boolean,
    val reason: String
)

/**
 * Separates carrier store-and-forward eligibility from user emergency alerting (M4 Section H).
 *
 * Guarantees:
 * - Ordinary carrier phones relay silently (`SHOW_MINIMAL_CARRIER_BADGE_ONLY`) rather than
 *   suffering repeated full-screen alarm pop-ups for encrypted/carrier-only traffic.
 * - Unverified, cancelled, expired, or clock-uncertain messages NEVER trigger emergency alarms.
 * - Room-persisted deduplication prevents repeat pop-ups across retries and restarts.
 * - Bounded per-origin and global alert rate limits prevent alert storms.
 */
class NotificationGatePolicy(
    private val database: DhootaDatabase,
    val config: NotificationGateConfig = NotificationGateConfig()
) {
    private val dao = database.notificationSuppressionDao()

    suspend fun evaluateAndRecord(input: NotificationGateInput): NotificationDecision {
        // 1. Unverified origin never alerts
        if (!input.originVerified) {
            return NotificationDecision(
                type = NotificationDecisionType.SUPPRESS_UNVERIFIED,
                playAlarmAndFullScreen = false,
                reason = "Origin signature not verified; emergency alert suppressed"
            )
        }

        // 2. Cancelled incident never alerts
        if (input.isCancelled) {
            return NotificationDecision(
                type = NotificationDecisionType.SUPPRESS_CANCELLED,
                playAlarmAndFullScreen = false,
                reason = "Incident is cancelled; emergency alert suppressed"
            )
        }

        // 3. Expired or clock-uncertain quarantined message never triggers urgent alarm
        if (input.freshnessState != LifecycleFreshnessState.FRESH_CONFIRMED) {
            return NotificationDecision(
                type = NotificationDecisionType.SUPPRESS_EXPIRED_OR_UNCERTAIN,
                playAlarmAndFullScreen = false,
                reason = "Freshness state is ${input.freshnessState.name}; full emergency alert suppressed"
            )
        }

        // 4. Policy-specific recipient alerting gate (strictly separates carrier relay from responder alerts)
        val eligibleForUrgentAlert = when (input.destinationPolicy) {
            DestinationPolicies.GENERAL_CARRIER_RELAY,
            DestinationPolicies.EXIT_GATEWAY -> false
            DestinationPolicies.AUTHORIZED_HEALTHCARE_RECIPIENT,
            DestinationPolicies.HEALTHCARE_CLUSTER ->
                input.localIsAuthorizedRecipient && input.localHasVerifiedHealthcareCredential
            DestinationPolicies.E2EE_AUTHORIZED_RECIPIENTS ->
                input.localIsAuthorizedRecipient
            DestinationPolicies.COMMUNITY_ASSISTANCE ->
                input.localIsAuthorizedCommunityHelper || input.localIsAuthorizedRecipient
            DestinationPolicies.LOCAL_EMERGENCY_BROADCAST,
            DestinationPolicies.DIRECT_PEER -> true
            else -> false
        }

        if (!eligibleForUrgentAlert) {
            return NotificationDecision(
                type = NotificationDecisionType.SHOW_MINIMAL_CARRIER_BADGE_ONLY,
                playAlarmAndFullScreen = false,
                reason = "Device is acting as carrier relay under ${input.destinationPolicy}; silent carry badge only"
            )
        }

        // 5. Explicit user consent check for community/local emergency alerts
        if (!input.userAlertsConsented) {
            return NotificationDecision(
                type = NotificationDecisionType.SUPPRESS_USER_OPTED_OUT,
                playAlarmAndFullScreen = false,
                reason = "User opted out of emergency alert interruptions; message remains queued for carry"
            )
        }

        // 6. Durable deduplication across retries and restarts (keyed by sosId so re-relays do not re-alarm)
        val suppressionKey = "alert|${input.sosId}"
        if (dao.getByKey(suppressionKey) != null) {
            return NotificationDecision(
                type = NotificationDecisionType.SUPPRESS_DUPLICATE,
                playAlarmAndFullScreen = false,
                reason = "Emergency alert already presented for sosId=${input.sosId}"
            )
        }

        // 7. Bounded per-origin and global alert rate limits
        val windowStart = input.nowMs - config.rateWindowMs
        val originCount = dao.countForOriginSince(input.originNodeId, windowStart)
        if (originCount >= config.maxAlertsPerOriginInWindow) {
            return NotificationDecision(
                type = NotificationDecisionType.SUPPRESS_RATE_LIMITED,
                playAlarmAndFullScreen = false,
                reason = "Per-origin alert rate limit reached ($originCount/${config.maxAlertsPerOriginInWindow})"
            )
        }
        val globalCount = dao.countGlobalSince(windowStart)
        if (globalCount >= config.maxGlobalAlertsInWindow) {
            return NotificationDecision(
                type = NotificationDecisionType.SUPPRESS_RATE_LIMITED,
                playAlarmAndFullScreen = false,
                reason = "Global alert rate limit reached ($globalCount/${config.maxGlobalAlertsInWindow})"
            )
        }

        // 8. Persist suppression record before alerting
        dao.insertIfAbsent(
            NotificationSuppressionEntity(
                suppressionKey = suppressionKey,
                sosId = input.sosId,
                originNodeId = input.originNodeId,
                messageId = input.messageId,
                presentedAtMs = input.nowMs,
                expiresAtMs = input.nowMs + config.suppressionTtlMs
            )
        )
        return NotificationDecision(
            type = NotificationDecisionType.SHOW_EMERGENCY_ALERT,
            playAlarmAndFullScreen = true,
            reason = "Verified fresh emergency eligible for local alert under ${input.destinationPolicy}"
        )
    }
}

/**
 * Distinct application-level responder feedback types (M4 Section L).
 * Kept strictly separate from per-hop transport/storage `CUSTODY_ACK`.
 */
enum class ResponderFeedbackType {
    RESPONDER_ACK,
    ASSISTANCE_ACCEPTED,
    PHYSICAL_ARRIVAL_REPORTED,
    RESOLUTION_REPORTED
}

sealed class FeedbackIngestionResult {
    data class Persisted(
        val feedbackId: String,
        val deliveredToOrigin: Boolean,
        val duplicateIgnored: Boolean
    ) : FeedbackIngestionResult()

    data class Rejected(val code: String, val reason: String) : FeedbackIngestionResult()
}

/**
 * Durable, origin-signed store-carry-forward responder feedback manager (M4 Section L).
 *
 * Guarantees:
 * - Strictly separate from per-hop `CUSTODY_ACK`.
 * - Every feedback message is ECDSA-signed by the responding device and bound to `sosId`,
 *   `feedbackType`, unique `messageId`, and `eventSeq`.
 * - Persists in Room (`responder_feedback`) BEFORE reporting queued/sent.
 * - Survives origin disconnect and carrier restart; relays back when upstream/origin reconnects.
 * - Duplicate feedback arrivals are strictly idempotent.
 * - UI wording is always truthful: NEVER claims "Help is on the way" or verified medical dispatch.
 */
class ResponderFeedbackManager(
    private val database: DhootaDatabase
) {
    private val dao = database.responderFeedbackDao()

    suspend fun createAndPersistFeedback(
        sosId: String,
        originNodeId: String,
        feedbackType: ResponderFeedbackType,
        responderDisplayName: String,
        identityManager: DeviceIdentityManager,
        eventSeq: Long = 1L,
        nowMs: Long = System.currentTimeMillis(),
        ttlMs: Long = DEFAULT_MESSAGE_TTL_MS
    ): Pair<DhootaMessage, ResponderFeedbackEntity> {
        val identity = identityManager.currentIdentityOrNull()
            ?: throw IllegalStateException("Cannot create responder feedback: device identity unavailable")
        val feedbackId = "fb|$sosId|${identity.nodeId}|${feedbackType.name}|$eventSeq"
        val messageId = DhootaProtocol.generateMessageId(MessageType.GOING, nowMs)
        val unsigned = DhootaMessage(
            v = SECURITY_PROTOCOL_VERSION,
            type = MessageType.GOING,
            sosId = sosId,
            senderId = identity.nodeId,
            name = responderDisplayName.take(80),
            sentMs = nowMs,
            hops = 0,
            originalSenderId = originNodeId,
            messageId = messageId,
            eventSeq = eventSeq,
            expiresAtMs = nowMs + ttlMs,
            destinationPolicy = DestinationPolicies.DIRECT_PEER,
            feedbackType = feedbackType.name
        )
        val signed = DhootaMessageSigner.signOriginMessage(unsigned, identityManager, ttlMs = ttlMs)
        val envelopeJson = DhootaProtocol.encodeToString(signed)
        val entity = ResponderFeedbackEntity(
            feedbackId = feedbackId,
            sosId = sosId,
            originNodeId = originNodeId,
            responderNodeId = identity.nodeId,
            feedbackType = feedbackType.name,
            messageId = signed.messageId ?: messageId,
            eventSeq = eventSeq,
            signedEnvelopeJson = envelopeJson,
            deliveryState = ResponderFeedbackDeliveryStates.QUEUED,
            createdAtMs = nowMs,
            expiresAtMs = nowMs + ttlMs,
            updatedAtMs = nowMs
        )
        dao.insertIfAbsent(entity)
        return signed to (dao.getById(feedbackId) ?: entity)
    }

    suspend fun ingestIncomingFeedback(
        msg: DhootaMessage,
        localNodeId: String,
        expectedOriginNodeId: String? = null,
        nowMs: Long = System.currentTimeMillis(),
        requireSignedV2: Boolean = true
    ): FeedbackIngestionResult {
        if (msg.type != MessageType.GOING) {
            return FeedbackIngestionResult.Rejected("NOT_FEEDBACK", "Message type ${msg.type} is not responder feedback")
        }
        val parsedType = runCatching {
            ResponderFeedbackType.valueOf(msg.feedbackType ?: ResponderFeedbackType.ASSISTANCE_ACCEPTED.name)
        }.getOrNull() ?: return FeedbackIngestionResult.Rejected("INVALID_FEEDBACK_TYPE", "Unsupported feedbackType")

        if (requireSignedV2) {
            if (msg.v < SECURITY_PROTOCOL_VERSION) {
                return FeedbackIngestionResult.Rejected("UNSIGNED_FEEDBACK", "Unsigned v1 responder feedback rejected")
            }
            when (val sig = DhootaMessageSigner.verifyOriginSignature(msg)) {
                is SignatureVerificationResult.Invalid ->
                    return FeedbackIngestionResult.Rejected("INVALID_SIGNATURE", sig.reason)
                is SignatureVerificationResult.Valid -> Unit
            }
        }

        val originNodeId = expectedOriginNodeId ?: msg.originalSenderId ?: ""
        val feedbackId = "fb|${msg.sosId}|${msg.senderId}|${parsedType.name}|${msg.eventSeq}"
        val existing = dao.getById(feedbackId)
        if (existing != null) {
            // Idempotent duplicate handling: if local device IS origin and state wasn't marked delivered yet, upgrade it
            if (originNodeId == localNodeId && existing.deliveryState != ResponderFeedbackDeliveryStates.DELIVERED_TO_ORIGIN) {
                dao.updateDeliveryState(feedbackId, ResponderFeedbackDeliveryStates.DELIVERED_TO_ORIGIN, nowMs)
            }
            return FeedbackIngestionResult.Persisted(
                feedbackId = feedbackId,
                deliveredToOrigin = originNodeId == localNodeId,
                duplicateIgnored = true
            )
        }

        val deliveredToOrigin = originNodeId.isNotBlank() && originNodeId == localNodeId
        val entity = ResponderFeedbackEntity(
            feedbackId = feedbackId,
            sosId = msg.sosId,
            originNodeId = originNodeId,
            responderNodeId = msg.senderId,
            feedbackType = parsedType.name,
            messageId = msg.messageId ?: DhootaProtocol.generateMessageId(MessageType.GOING, msg.sentMs),
            eventSeq = msg.eventSeq,
            signedEnvelopeJson = DhootaProtocol.encodeToString(msg),
            deliveryState = if (deliveredToOrigin) {
                ResponderFeedbackDeliveryStates.DELIVERED_TO_ORIGIN
            } else {
                ResponderFeedbackDeliveryStates.QUEUED
            },
            createdAtMs = msg.sentMs,
            expiresAtMs = msg.expiresAtMs ?: (nowMs + DEFAULT_MESSAGE_TTL_MS),
            updatedAtMs = nowMs
        )
        dao.insertIfAbsent(entity)
        return FeedbackIngestionResult.Persisted(
            feedbackId = feedbackId,
            deliveredToOrigin = deliveredToOrigin,
            duplicateIgnored = false
        )
    }

    suspend fun getPendingFeedbackForRelay(nowMs: Long = System.currentTimeMillis()): List<ResponderFeedbackEntity> =
        dao.getPendingForRelay(nowMs)

    suspend fun markFeedbackRelayedAwaitingCustody(feedbackId: String, nowMs: Long = System.currentTimeMillis()) {
        dao.updateDeliveryState(feedbackId, ResponderFeedbackDeliveryStates.RELAYED_AWAITING_CUSTODY, nowMs)
    }

    suspend fun markFeedbackDeliveredToOrigin(feedbackId: String, nowMs: Long = System.currentTimeMillis()) {
        dao.updateDeliveryState(feedbackId, ResponderFeedbackDeliveryStates.DELIVERED_TO_ORIGIN, nowMs)
    }

    suspend fun getFeedbackForSos(sosId: String): List<ResponderFeedbackEntity> =
        dao.getForSos(sosId)

    companion object {
        /**
         * Truthful, non-misleading user-facing responder status wording (M4 Section L).
         * NEVER displays "Help is on the way" or implies verified ambulance/doctor dispatch.
         */
        fun truthfulStatusText(type: ResponderFeedbackType, responderLabel: String): String {
            val safeLabel = responderLabel.trim().ifEmpty { "Nearby peer" }
            return when (type) {
                ResponderFeedbackType.RESPONDER_ACK ->
                    "Peer acknowledged alert: $safeLabel (healthcare role unverified)"
                ResponderFeedbackType.ASSISTANCE_ACCEPTED ->
                    "Peer responded: $safeLabel (reported heading over — arrival & role unverified)"
                ResponderFeedbackType.PHYSICAL_ARRIVAL_REPORTED ->
                    "Peer reported arrival: $safeLabel (self-reported, unverified)"
                ResponderFeedbackType.RESOLUTION_REPORTED ->
                    "Peer reported resolution: $safeLabel (self-reported, unverified)"
            }
        }
    }
}

data class ResourceLimitsConfig(
    val maxStoredMessages: Int = 200,
    val maxPendingOutboxQueue: Int = 400,
    val maxForwardingAttemptsPerMessage: Int = 5,
    val maxWireMessageBytes: Int = MAX_WIRE_MESSAGE_BYTES,
    val maxRelayAttestationBytes: Int = DhootaMessageSigner.MAX_RELAY_ATTESTATION_BYTES,
    val maxPeerTransfersPerWindow: Int = 20,
    val maxOriginEventsPerWindow: Int = 8,
    val rateWindowMs: Long = 60_000L,
    val maxPendingFeedback: Int = 100,
    val maxDiagnosticLogEntries: Int = 100
)

sealed class AntiSpamDecision {
    data object Allowed : AntiSpamDecision()
    data class Rejected(val code: String, val reason: String) : AntiSpamDecision()
}

/**
 * Bounded anti-spam and resource control guard (M4 Section N).
 *
 * Enforces explicit limits on wire size, relay attestation size, per-peer transfer rate,
 * per-origin event rate, outbox depth, pending feedback count, and storage eviction safety
 * (never evicting active, unacknowledged, non-expired SOS records).
 */
class ResourceAndSpamGuard(
    private val database: DhootaDatabase,
    val config: ResourceLimitsConfig = ResourceLimitsConfig()
) {
    private val rateDao = database.rateLimitDao()
    private val messageDao = database.messageDao()
    private val outboxDao = database.outboxDao()
    private val feedbackDao = database.responderFeedbackDao()

    companion object {
        const val SCOPE_PEER_TRANSFER = "PEER_TRANSFER"
        const val SCOPE_ORIGIN_EVENT = "ORIGIN_EVENT"
    }

    fun checkWireAndAttestationBounds(rawBytesSize: Int, relayAttestation: String?): AntiSpamDecision {
        if (rawBytesSize <= 0 || rawBytesSize > config.maxWireMessageBytes) {
            return AntiSpamDecision.Rejected(
                "OVERSIZED_PAYLOAD",
                "Wire payload ($rawBytesSize bytes) exceeds limit (${config.maxWireMessageBytes})"
            )
        }
        if (relayAttestation != null) {
            val attBytes = relayAttestation.toByteArray(Charsets.UTF_8).size
            if (attBytes > config.maxRelayAttestationBytes) {
                return AntiSpamDecision.Rejected(
                    "OVERSIZED_RELAY_ATTESTATION",
                    "Relay attestation ($attBytes bytes) exceeds limit (${config.maxRelayAttestationBytes})"
                )
            }
            val chainLen = relayAttestation.split(';').count { it.isNotBlank() }
            if (chainLen > DhootaMessageSigner.MAX_RELAY_ATTESTATION_CHAIN) {
                return AntiSpamDecision.Rejected(
                    "EXCESSIVE_RELAY_CHAIN",
                    "Relay attestation chain ($chainLen) exceeds limit (${DhootaMessageSigner.MAX_RELAY_ATTESTATION_CHAIN})"
                )
            }
        }
        return AntiSpamDecision.Allowed
    }

    suspend fun checkAndRecordOriginEventRate(
        originNodeId: String,
        sosId: String,
        nowMs: Long = System.currentTimeMillis()
    ): AntiSpamDecision {
        val since = nowMs - config.rateWindowMs
        val count = rateDao.countEventsSince(SCOPE_ORIGIN_EVENT, originNodeId, since)
        if (count >= config.maxOriginEventsPerWindow) {
            return AntiSpamDecision.Rejected(
                "ORIGIN_RATE_LIMITED",
                "Origin $originNodeId exceeded ${config.maxOriginEventsPerWindow} events in ${config.rateWindowMs / 1000L}s"
            )
        }
        rateDao.insert(
            RateLimitEventEntity(
                scope = SCOPE_ORIGIN_EVENT,
                actorId = originNodeId,
                sosId = sosId,
                timestampMs = nowMs
            )
        )
        return AntiSpamDecision.Allowed
    }

    suspend fun checkAndRecordPeerTransferRate(
        peerNodeId: String,
        sosId: String,
        nowMs: Long = System.currentTimeMillis()
    ): AntiSpamDecision {
        val since = nowMs - config.rateWindowMs
        val count = rateDao.countEventsSince(SCOPE_PEER_TRANSFER, peerNodeId, since)
        if (count >= config.maxPeerTransfersPerWindow) {
            return AntiSpamDecision.Rejected(
                "PEER_RATE_LIMITED",
                "Peer $peerNodeId exceeded ${config.maxPeerTransfersPerWindow} transfers in ${config.rateWindowMs / 1000L}s"
            )
        }
        rateDao.insert(
            RateLimitEventEntity(
                scope = SCOPE_PEER_TRANSFER,
                actorId = peerNodeId,
                sosId = sosId,
                timestampMs = nowMs
            )
        )
        return AntiSpamDecision.Allowed
    }

    suspend fun checkOutboxAndFeedbackCapacity(): AntiSpamDecision {
        val pendingOutbox = outboxDao.getAll().count { it.transferState != "CUSTODY_CONFIRMED" }
        if (pendingOutbox >= config.maxPendingOutboxQueue) {
            return AntiSpamDecision.Rejected(
                "OUTBOX_QUEUE_FULL",
                "Pending outbox queue ($pendingOutbox) reached cap (${config.maxPendingOutboxQueue})"
            )
        }
        val pendingFeedback = feedbackDao.countPending()
        if (pendingFeedback >= config.maxPendingFeedback) {
            return AntiSpamDecision.Rejected(
                "PENDING_FEEDBACK_FULL",
                "Pending responder feedback ($pendingFeedback) reached cap (${config.maxPendingFeedback})"
            )
        }
        return AntiSpamDecision.Allowed
    }

    /**
     * Safe bounded-storage enforcement: evicts ONLY expired or cancelled records first,
     * and NEVER deletes active, unacknowledged, non-expired SOS records.
     */
    suspend fun enforceSafeStorageCap(nowMs: Long = System.currentTimeMillis()): Int {
        val all = messageDao.getOldestFirst()
        if (all.size <= config.maxStoredMessages) return 0
        var excess = all.size - config.maxStoredMessages
        var deleted = 0

        // Only eligible for eviction: expired or cancelled records, oldest first
        val evictable = all.filter {
            it.expiresAtMs <= nowMs ||
                it.lifecycleState == MessageLifecycleStates.EXPIRED ||
                it.lifecycleState == MessageLifecycleStates.CANCELLED
        }.sortedBy { it.receivedAtMs }

        for (candidate in evictable) {
            if (excess <= 0) break
            // Never evict an active non-expired SOS
            if (candidate.messageType == MessageType.SOS.name &&
                candidate.expiresAtMs > nowMs &&
                (candidate.lifecycleState == MessageLifecycleStates.ACTIVE_OWN ||
                    candidate.lifecycleState == MessageLifecycleStates.ACTIVE_INCOMING)
            ) {
                continue
            }
            messageDao.deleteByKey(candidate.messageKey)
            deleted++
            excess--
        }
        return deleted
    }
}

/**
 * Bounded PII-free ring buffer for diagnostic routing/lifecycle logs (M4 Section N).
 */
class BoundedDiagnosticLogBuffer(
    private val maxEntries: Int = 100
) {
    private val entries = ArrayDeque<String>()

    @Synchronized
    fun record(event: String) {
        val sanitized = event.replace('\n', ' ').take(240)
        if (entries.size >= maxEntries) {
            entries.removeFirst()
        }
        entries.addLast(sanitized)
    }

    @Synchronized
    fun snapshot(): List<String> = entries.toList()

    @Synchronized
    fun size(): Int = entries.size
}
