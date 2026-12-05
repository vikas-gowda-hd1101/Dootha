package com.example.routing

import androidx.room.withTransaction
import com.example.core.DEFAULT_MESSAGE_TTL_MS
import com.example.core.DhootaMessage
import com.example.core.MAX_FUTURE_CLOCK_SKEW_MS
import com.example.core.MAX_RELAY_HOPS
import com.example.core.MessageType
import com.example.core.RadarMath
import com.example.core.SECURITY_PROTOCOL_VERSION
import com.example.persistence.CanonicalMessageKey
import com.example.persistence.DhootaDatabase
import com.example.persistence.MessageLifecycleStates
import com.example.persistence.RelayPathEventEntity
import com.example.persistence.RelayTransferResults
import com.example.persistence.ReplayRecordEntity
import com.example.persistence.RoutingStateEntity
import com.example.persistence.RoutingStateKinds
import com.example.persistence.SosSequenceEntity
import com.example.security.CustodyAckTypes
import com.example.security.DeviceIdentityCrypto
import com.example.security.DhootaMessageSigner
import com.example.security.SignatureVerificationResult
import java.util.concurrent.ConcurrentHashMap

/**
 * Explicit lifecycle freshness state distinguishing confirmed freshness, confirmed expiry,
 * and offline clock-skew quarantine (M4 Section I).
 */
enum class LifecycleFreshnessState {
    FRESH_CONFIRMED,
    EXPIRED,
    EXPIRY_UNCERTAIN_QUARANTINED
}

enum class ClockConfidence {
    CONFIDENT,
    UNCERTAIN_OFFLINE_DRIFT
}

data class ClockAssessment(
    val freshnessState: LifecycleFreshnessState,
    val clockConfidence: ClockConfidence,
    val originSentMs: Long,
    val originExpiresAtMs: Long,
    val localReceiveWallMs: Long,
    val localElapsedRealtimeMs: Long?,
    val rebootedSinceReceipt: Boolean,
    val remainingLocalCarryMs: Long,
    val reason: String
)

/**
 * Offline-aware TTL, expiry, and clock-confidence evaluator (M4 Section I).
 *
 * Explicitly separates:
 * - origin creation timestamp (`originSentMs`)
 * - origin expiry timestamp (`originExpiresAtMs`)
 * - local receive wall-clock timestamp (`localReceiveWallMs`)
 * - local monotonic elapsed realtime (`localElapsedRealtimeMs`)
 * - reboot indicator (`rebootedSinceReceipt`)
 * - local clock confidence (`clockConfidence`)
 *
 * Prevents both silent loss of valid emergencies under moderate offline clock skew AND
 * false "FRESH_CONFIRMED" classification when wall clocks disagree.
 */
object ClockConfidenceEvaluator {
    const val DEFAULT_MAX_QUARANTINE_SKEW_MS = 24L * 60L * 60_000L // 24h bounded quarantine window
    const val DEFAULT_MAX_LOCAL_CARRY_TTL_MS = DEFAULT_MESSAGE_TTL_MS

    fun evaluate(
        originSentMs: Long,
        originExpiresAtMs: Long,
        nowWallMs: Long,
        localReceiveWallMs: Long = nowWallMs,
        localReceiveElapsedRealtimeMs: Long? = null,
        nowElapsedRealtimeMs: Long? = null,
        rebootedSinceReceipt: Boolean = false,
        localClockConfidence: ClockConfidence = ClockConfidence.CONFIDENT,
        maxFutureSkewMs: Long = MAX_FUTURE_CLOCK_SKEW_MS,
        maxQuarantineSkewMs: Long = DEFAULT_MAX_QUARANTINE_SKEW_MS,
        maxLocalCarryTtlMs: Long = DEFAULT_MAX_LOCAL_CARRY_TTL_MS
    ): ClockAssessment {
        // 1. Validate origin timestamps sanity
        if (originSentMs <= 0L || originExpiresAtMs <= originSentMs) {
            return ClockAssessment(
                freshnessState = LifecycleFreshnessState.EXPIRED,
                clockConfidence = localClockConfidence,
                originSentMs = originSentMs,
                originExpiresAtMs = originExpiresAtMs,
                localReceiveWallMs = localReceiveWallMs,
                localElapsedRealtimeMs = nowElapsedRealtimeMs,
                rebootedSinceReceipt = rebootedSinceReceipt,
                remainingLocalCarryMs = 0L,
                reason = "Invalid origin timestamp or non-positive TTL window"
            )
        }

        // 2. Enforce monotonic local carry bound whenever elapsedRealtime is continuous (not rebooted)
        val localCarryElapsedMs = if (
            !rebootedSinceReceipt &&
            localReceiveElapsedRealtimeMs != null &&
            nowElapsedRealtimeMs != null &&
            nowElapsedRealtimeMs >= localReceiveElapsedRealtimeMs
        ) {
            nowElapsedRealtimeMs - localReceiveElapsedRealtimeMs
        } else {
            (nowWallMs - localReceiveWallMs).coerceAtLeast(0L)
        }
        val declaredTtlMs = (originExpiresAtMs - originSentMs).coerceAtMost(maxLocalCarryTtlMs)
        val remainingLocalCarryMs = (declaredTtlMs - localCarryElapsedMs).coerceAtLeast(0L)

        if (localCarryElapsedMs >= maxLocalCarryTtlMs || localCarryElapsedMs >= declaredTtlMs) {
            return ClockAssessment(
                freshnessState = LifecycleFreshnessState.EXPIRED,
                clockConfidence = localClockConfidence,
                originSentMs = originSentMs,
                originExpiresAtMs = originExpiresAtMs,
                localReceiveWallMs = localReceiveWallMs,
                localElapsedRealtimeMs = nowElapsedRealtimeMs,
                rebootedSinceReceipt = rebootedSinceReceipt,
                remainingLocalCarryMs = 0L,
                reason = "Local monotonic carry TTL exhausted (${localCarryElapsedMs}ms >= ${declaredTtlMs}ms)"
            )
        }

        // 3. Check if origin clock is ahead of local wall clock (offline clock drift)
        val futureDeltaMs = originSentMs - nowWallMs
        if (futureDeltaMs > maxFutureSkewMs) {
            return if (futureDeltaMs <= maxQuarantineSkewMs) {
                ClockAssessment(
                    freshnessState = LifecycleFreshnessState.EXPIRY_UNCERTAIN_QUARANTINED,
                    clockConfidence = ClockConfidence.UNCERTAIN_OFFLINE_DRIFT,
                    originSentMs = originSentMs,
                    originExpiresAtMs = originExpiresAtMs,
                    localReceiveWallMs = localReceiveWallMs,
                    localElapsedRealtimeMs = nowElapsedRealtimeMs,
                    rebootedSinceReceipt = rebootedSinceReceipt,
                    remainingLocalCarryMs = remainingLocalCarryMs,
                    reason = "Origin timestamp is ${futureDeltaMs / 1000L}s ahead of local wall clock; quarantined as EXPIRY_UNCERTAIN"
                )
            } else {
                ClockAssessment(
                    freshnessState = LifecycleFreshnessState.EXPIRED,
                    clockConfidence = ClockConfidence.UNCERTAIN_OFFLINE_DRIFT,
                    originSentMs = originSentMs,
                    originExpiresAtMs = originExpiresAtMs,
                    localReceiveWallMs = localReceiveWallMs,
                    localElapsedRealtimeMs = nowElapsedRealtimeMs,
                    rebootedSinceReceipt = rebootedSinceReceipt,
                    remainingLocalCarryMs = 0L,
                    reason = "Origin timestamp exceeds maximum quarantine skew bound"
                )
            }
        }

        // 4. Wall-clock expiry check (with explicit handling of uncertain offline wall clock)
        if (nowWallMs >= originExpiresAtMs) {
            val pastExpiryMs = nowWallMs - originExpiresAtMs
            if (localClockConfidence == ClockConfidence.UNCERTAIN_OFFLINE_DRIFT &&
                pastExpiryMs <= maxQuarantineSkewMs &&
                remainingLocalCarryMs > 0L
            ) {
                return ClockAssessment(
                    freshnessState = LifecycleFreshnessState.EXPIRY_UNCERTAIN_QUARANTINED,
                    clockConfidence = ClockConfidence.UNCERTAIN_OFFLINE_DRIFT,
                    originSentMs = originSentMs,
                    originExpiresAtMs = originExpiresAtMs,
                    localReceiveWallMs = localReceiveWallMs,
                    localElapsedRealtimeMs = nowElapsedRealtimeMs,
                    rebootedSinceReceipt = rebootedSinceReceipt,
                    remainingLocalCarryMs = remainingLocalCarryMs,
                    reason = "Local wall clock has UNCERTAIN_OFFLINE_DRIFT; expiry cannot be confirmed"
                )
            }
            return ClockAssessment(
                freshnessState = LifecycleFreshnessState.EXPIRED,
                clockConfidence = localClockConfidence,
                originSentMs = originSentMs,
                originExpiresAtMs = originExpiresAtMs,
                localReceiveWallMs = localReceiveWallMs,
                localElapsedRealtimeMs = nowElapsedRealtimeMs,
                rebootedSinceReceipt = rebootedSinceReceipt,
                remainingLocalCarryMs = 0L,
                reason = "Origin expiresAtMs passed under confident local clock"
            )
        }

        // 5. If local clock itself is flagged uncertain even within window, surface quarantine honesty
        if (localClockConfidence == ClockConfidence.UNCERTAIN_OFFLINE_DRIFT) {
            return ClockAssessment(
                freshnessState = LifecycleFreshnessState.EXPIRY_UNCERTAIN_QUARANTINED,
                clockConfidence = ClockConfidence.UNCERTAIN_OFFLINE_DRIFT,
                originSentMs = originSentMs,
                originExpiresAtMs = originExpiresAtMs,
                localReceiveWallMs = localReceiveWallMs,
                localElapsedRealtimeMs = nowElapsedRealtimeMs,
                rebootedSinceReceipt = rebootedSinceReceipt,
                remainingLocalCarryMs = remainingLocalCarryMs,
                reason = "Local clock marked UNCERTAIN_OFFLINE_DRIFT; quarantined rather than asserting FRESH_CONFIRMED"
            )
        }

        return ClockAssessment(
            freshnessState = LifecycleFreshnessState.FRESH_CONFIRMED,
            clockConfidence = ClockConfidence.CONFIDENT,
            originSentMs = originSentMs,
            originExpiresAtMs = originExpiresAtMs,
            localReceiveWallMs = localReceiveWallMs,
            localElapsedRealtimeMs = nowElapsedRealtimeMs,
            rebootedSinceReceipt = rebootedSinceReceipt,
            remainingLocalCarryMs = remainingLocalCarryMs,
            reason = if (rebootedSinceReceipt) {
                "Confirmed fresh against origin expiry after device reboot"
            } else {
                "Confirmed fresh against both origin expiry and local monotonic carry TTL"
            }
        )
    }
}

sealed class RelayTrailVerificationResult {
    data class Verified(val hopCountRecorded: Int, val trailNodeIds: List<String>) : RelayTrailVerificationResult()
    data class Rejected(val reason: String) : RelayTrailVerificationResult()
}

/**
 * Verifiable, PII-free relay path tracker (M4 Section G).
 *
 * Security invariants:
 * - NEVER stores victim names, phone numbers, coordinates, or medical notes.
 * - NEVER marks an unverified send attempt or forged attestation as a verified relay hop.
 * - Only records `verified = true` events after ECDSA attestation chain verification or
 *   cryptographically verified durable `CUSTODY_ACK`.
 */
class RelayPathTracker(private val database: DhootaDatabase) {
    private val dao = database.relayPathDao()

    /**
     * Verifies and records a signed relay attestation chain carried on an incoming message.
     * Fails closed if ANY hop in the attestation chain is forged, tampered, or exceeds bounds.
     */
    suspend fun recordVerifiedAttestationChain(
        msg: DhootaMessage,
        receivingNodeId: String
    ): RelayTrailVerificationResult {
        val messageId = msg.messageId ?: CanonicalMessageKey.forMessage(msg)
        if (msg.relayAttestation.isNullOrBlank()) {
            return RelayTrailVerificationResult.Verified(0, listOf(msg.senderId))
        }
        val verifiedChain = DhootaMessageSigner.verifyRelayAttestationChain(msg)
            ?: return RelayTrailVerificationResult.Rejected(
                "Relay attestation chain failed ECDSA signature, hop monotonicity, or length verification"
            )

        var previousNodeId = msg.senderId
        val trailNodes = mutableListOf(msg.senderId)
        for (entry in verifiedChain) {
            val eventId = "att|${msg.sosId}|$messageId|${entry.hopNumber}|${entry.relayNodeId}"
            dao.upsert(
                RelayPathEventEntity(
                    eventId = eventId,
                    sosId = msg.sosId,
                    messageId = messageId,
                    stableNodeId = entry.relayNodeId,
                    previousNodeId = previousNodeId,
                    nextNodeId = receivingNodeId,
                    hopNumber = entry.hopNumber,
                    transferResult = RelayTransferResults.ATTESTATION_VERIFIED,
                    custodyAckResult = CustodyAckTypes.DURABLE_CUSTODY,
                    verified = true,
                    timestampMs = entry.attestedAtMs
                )
            )
            previousNodeId = entry.relayNodeId
            trailNodes += entry.relayNodeId
        }
        return RelayTrailVerificationResult.Verified(verifiedChain.size, trailNodes)
    }

    /**
     * Records a custody-confirmed handoff hop ONLY AFTER durable `CUSTODY_ACK` verification.
     */
    suspend fun recordCustodyConfirmedHop(
        sosId: String,
        messageId: String,
        fromNodeId: String,
        toNodeId: String,
        hopNumber: Int,
        nowMs: Long = System.currentTimeMillis()
    ) {
        val boundedHop = hopNumber.coerceIn(0, MAX_RELAY_HOPS)
        val eventId = "cust|$sosId|$messageId|$boundedHop|$fromNodeId->$toNodeId"
        dao.upsert(
            RelayPathEventEntity(
                eventId = eventId,
                sosId = sosId,
                messageId = messageId,
                stableNodeId = toNodeId,
                previousNodeId = fromNodeId,
                nextNodeId = toNodeId,
                hopNumber = boundedHop,
                transferResult = RelayTransferResults.CUSTODY_CONFIRMED,
                custodyAckResult = CustodyAckTypes.DURABLE_CUSTODY,
                verified = true,
                timestampMs = nowMs
            )
        )
    }

    /**
     * Explicitly does NOT mark a mere send attempt as verified; returns false to confirm
     * unverified send attempts are excluded from the visible relay trail.
     */
    fun shouldExposeUnverifiedSendAttempt(): Boolean = false

    suspend fun getVerifiedTrailEvents(sosId: String): List<RelayPathEventEntity> =
        dao.getVerifiedTrailForSos(sosId)

    /**
     * Returns an ordered, deduplicated, PII-free list of verified node IDs in the relay path.
     */
    suspend fun getVerifiedNodeTrail(sosId: String, originNodeId: String? = null): List<String> {
        val events = dao.getVerifiedTrailForSos(sosId)
        if (events.isEmpty()) return emptyList()
        val ordered = LinkedHashSet<String>()
        if (!originNodeId.isNullOrBlank()) ordered.add(originNodeId)
        for (ev in events) {
            if (ev.previousNodeId.isNotBlank()) ordered.add(ev.previousNodeId)
            if (ev.stableNodeId.isNotBlank()) ordered.add(ev.stableNodeId)
        }
        return ordered.toList()
    }

    suspend fun formatPiiFreeTrail(sosId: String, originNodeId: String? = null): String {
        val nodes = getVerifiedNodeTrail(sosId, originNodeId)
        return if (nodes.isEmpty()) "" else nodes.joinToString(" -> ")
    }
}

/**
 * Explicit location availability state (M4 Section K).
 * Never fabricates coordinates when GPS is unavailable or permission is denied.
 */
enum class LocationAvailabilityState {
    LIVE_FIX,
    LAST_KNOWN_FIX,
    UNAVAILABLE_NO_PERMISSION,
    UNAVAILABLE_NO_FIX
}

data class LocationCoalescingConfig(
    val minUpdateIntervalMs: Long = 15_000L,
    val minDisplacementMeters: Double = 10.0,
    val maxUpdatesPerWindow: Int = 4,
    val rateWindowMs: Long = 60_000L,
    val staleFixThresholdMs: Long = 120_000L
)

data class LocationUpdateSample(
    val lat: Double?,
    val lon: Double?,
    val accM: Float?,
    val fixTimeMs: Long?,
    val live: Boolean,
    val availabilityState: LocationAvailabilityState
)

sealed class LocationUpdateDecision {
    data class Emit(
        val eventSeq: Long,
        val sample: LocationUpdateSample,
        val reason: String
    ) : LocationUpdateDecision()

    data class CoalescedSkip(val reason: String) : LocationUpdateDecision()
    data class RateLimitedSkip(val reason: String) : LocationUpdateDecision()
    data class DuplicateSkip(val reason: String) : LocationUpdateDecision()
    data class UnavailableKeepSosActive(
        val availabilityState: LocationAvailabilityState,
        val reason: String
    ) : LocationUpdateDecision()
}

/**
 * Ordered, coalesced, rate-limited location update coordinator (M4 Section K).
 *
 * Guarantees:
 * - Preserves exact `live` vs `last-known` indicator, true `fixTimeMs`, and `accM`.
 * - Never fabricates coordinates when location is unavailable; keeps SOS active without location.
 * - Coalesces rapid GPS jitter within `minUpdateIntervalMs` and `minDisplacementMeters`.
 * - Enforces bounded rate limits per SOS.
 * - Receiver-side ordering (`isNewerAcceptedLocationUpdate`) prevents older UPDATEs from
 *   overwriting newer location updates.
 */
class LocationUpdateCoordinator(
    val config: LocationCoalescingConfig = LocationCoalescingConfig()
) {
    private data class SosLocationTracker(
        var lastEmittedSeq: Long = 1L,
        var lastEmittedSample: LocationUpdateSample? = null,
        var lastEmitAtMs: Long = 0L,
        val emittedWindowMs: ArrayDeque<Long> = ArrayDeque()
    )

    private val perSos = ConcurrentHashMap<String, SosLocationTracker>()

    @Synchronized
    fun evaluateOutgoingUpdate(
        sosId: String,
        sample: LocationUpdateSample,
        nowMs: Long = System.currentTimeMillis()
    ): LocationUpdateDecision {
        // 1. Unavailable location -> NEVER fabricate coordinates; SOS remains active without location
        if (sample.lat == null || sample.lon == null ||
            sample.availabilityState == LocationAvailabilityState.UNAVAILABLE_NO_PERMISSION ||
            sample.availabilityState == LocationAvailabilityState.UNAVAILABLE_NO_FIX
        ) {
            return LocationUpdateDecision.UnavailableKeepSosActive(
                availabilityState = sample.availabilityState,
                reason = "Location unavailable (${sample.availabilityState.name}); SOS remains active without fabricated coordinates"
            )
        }

        val tracker = perSos.getOrPut(sosId) { SosLocationTracker() }
        val prev = tracker.lastEmittedSample

        // 2. Duplicate fix suppression (same coordinates + fixTimeMs + live flag)
        if (prev != null &&
            prev.lat == sample.lat &&
            prev.lon == sample.lon &&
            prev.fixTimeMs == sample.fixTimeMs &&
            prev.live == sample.live
        ) {
            return LocationUpdateDecision.DuplicateSkip("Identical location fix already emitted")
        }

        // 3. Coalescing check: skip if within minUpdateIntervalMs AND moved less than minDisplacementMeters
        //    (unless transitioning from last-known -> live fix, which is meaningful new information)
        if (prev != null && prev.lat != null && prev.lon != null) {
            val elapsedMs = (nowMs - tracker.lastEmitAtMs).coerceAtLeast(0L)
            val movedMeters = RadarMath.distanceMeters(prev.lat, prev.lon, sample.lat, sample.lon)
            val upgradedToLive = !prev.live && sample.live
            if (!upgradedToLive && elapsedMs < config.minUpdateIntervalMs && movedMeters < config.minDisplacementMeters) {
                return LocationUpdateDecision.CoalescedSkip(
                    "Coalesced high-frequency GPS sample (${elapsedMs}ms elapsed, ${"%.1f".format(movedMeters)}m displacement)"
                )
            }
            if (!upgradedToLive && elapsedMs < config.minUpdateIntervalMs / 2L) {
                return LocationUpdateDecision.CoalescedSkip(
                    "Coalesced within half minimum interval (${elapsedMs}ms)"
                )
            }
        }

        // 4. Sliding-window rate limit
        while (tracker.emittedWindowMs.isNotEmpty() && nowMs - tracker.emittedWindowMs.first() > config.rateWindowMs) {
            tracker.emittedWindowMs.removeFirst()
        }
        if (tracker.emittedWindowMs.size >= config.maxUpdatesPerWindow) {
            return LocationUpdateDecision.RateLimitedSkip(
                "Location update rate limit reached (${config.maxUpdatesPerWindow} per ${config.rateWindowMs / 1000L}s)"
            )
        }

        tracker.lastEmittedSeq += 1L
        tracker.lastEmittedSample = sample
        tracker.lastEmitAtMs = nowMs
        tracker.emittedWindowMs.addLast(nowMs)

        return LocationUpdateDecision.Emit(
            eventSeq = tracker.lastEmittedSeq,
            sample = sample,
            reason = if (sample.live) "Emitting live location update" else "Emitting last-known location update"
        )
    }

    /**
     * Receiver-side monotonic ordering check: rejects older or stale location UPDATEs so
     * out-of-order multi-hop arrival never regresses a newer fix.
     */
    fun isNewerAcceptedLocationUpdate(
        incomingEventSeq: Long,
        incomingSentMs: Long,
        incomingFixTimeMs: Long?,
        currentLatestEventSeq: Long,
        currentLatestSentMs: Long,
        currentLatestFixTimeMs: Long?
    ): Boolean {
        if (incomingEventSeq > 0L && currentLatestEventSeq > 0L) {
            if (incomingEventSeq < currentLatestEventSeq) return false
            if (incomingEventSeq == currentLatestEventSeq) return false
            return true
        }
        if (incomingFixTimeMs != null && currentLatestFixTimeMs != null && incomingFixTimeMs < currentLatestFixTimeMs) {
            return false
        }
        return incomingSentMs > currentLatestSentMs
    }

    @Synchronized
    fun initSosSequence(sosId: String, initialSeq: Long = 1L) {
        val tracker = perSos.getOrPut(sosId) { SosLocationTracker(lastEmittedSeq = initialSeq) }
        if (tracker.lastEmittedSeq < initialSeq) {
            tracker.lastEmittedSeq = initialSeq
        }
    }

    @Synchronized
    fun nextSequence(sosId: String): Long {
        val tracker = perSos.getOrPut(sosId) { SosLocationTracker(lastEmittedSeq = 1L) }
        tracker.lastEmittedSeq += 1L
        return tracker.lastEmittedSeq
    }

    @Synchronized
    fun clearSos(sosId: String) {
        perSos.remove(sosId)
    }
}

sealed class CancellationAdmissionResult {
    data class AcceptedAndCancelled(
        val sosId: String,
        val originNodeId: String,
        val propagateToPeers: Boolean,
        val alreadyCancelled: Boolean
    ) : CancellationAdmissionResult()

    data class Rejected(val code: String, val reason: String) : CancellationAdmissionResult()
}

/**
 * Origin-authenticated, replay-protected cancellation lifecycle coordinator (M4 Section J).
 *
 * Guarantees:
 * - CANCEL has strictly higher lifecycle precedence than SOS and UPDATE regardless of arrival order.
 * - Cross-origin CANCEL attempts (originNodeId != original SOS originNodeId) are ALWAYS rejected.
 * - Durable tombstone persists in Room (`routing_state` + `sos_sequence_state`) across restarts.
 * - CANCEL propagates even if the original SOS already expired, preventing stale resurrection.
 */
class CancellationLifecycleCoordinator(
    private val database: DhootaDatabase
) {
    private val messageDao = database.messageDao()
    private val routingDao = database.routingStateDao()
    private val replayDao = database.replayProtectionDao()

    suspend fun admitAuthenticatedCancel(
        cancelMsg: DhootaMessage,
        nowMs: Long = System.currentTimeMillis(),
        tombstoneRetentionMs: Long = 72L * 60L * 60_000L,
        requireSignedV2: Boolean = true
    ): CancellationAdmissionResult {
        if (cancelMsg.type != MessageType.CANCEL) {
            return CancellationAdmissionResult.Rejected("NOT_CANCEL", "Message type is ${cancelMsg.type}, expected CANCEL")
        }
        if (requireSignedV2) {
            if (cancelMsg.v < SECURITY_PROTOCOL_VERSION) {
                return CancellationAdmissionResult.Rejected("UNSIGNED_CANCEL_REJECTED", "Unsigned v1 CANCEL rejected")
            }
            when (val sigRes = DhootaMessageSigner.verifyOriginSignature(cancelMsg)) {
                is SignatureVerificationResult.Invalid -> {
                    return CancellationAdmissionResult.Rejected("INVALID_CANCEL_SIGNATURE", sigRes.reason)
                }
                is SignatureVerificationResult.Valid -> Unit
            }
        }

        val cancelOrigin = cancelMsg.senderId
        val msgId = cancelMsg.messageId ?: CanonicalMessageKey.forMessage(cancelMsg)

        return database.withTransaction {
            // 1. Cross-origin check against existing SOS/UPDATE messages or sequence record
            val existingSeq = replayDao.getSosSequence(cancelMsg.sosId)
            if (existingSeq != null && existingSeq.originNodeId != cancelOrigin) {
                return@withTransaction CancellationAdmissionResult.Rejected(
                    "CROSS_ORIGIN_CANCEL_REJECTED",
                    "CANCEL origin $cancelOrigin does not match original SOS origin ${existingSeq.originNodeId}"
                )
            }
            val existingMessages = messageDao.getBySosId(cancelMsg.sosId)
            val mismatched = existingMessages.firstOrNull {
                (it.messageType == MessageType.SOS.name || it.messageType == MessageType.UPDATE.name) &&
                    it.originNodeId != cancelOrigin
            }
            if (mismatched != null) {
                return@withTransaction CancellationAdmissionResult.Rejected(
                    "CROSS_ORIGIN_CANCEL_REJECTED",
                    "CANCEL origin $cancelOrigin does not match stored SOS origin ${mismatched.originNodeId}"
                )
            }

            // 2. Replay / duplicate check
            val existingReplay = replayDao.getReplayRecord(msgId)
            val alreadyTombstoned = routingDao.hasCancelTombstone(cancelMsg.sosId) || (existingSeq?.cancelled == true)
            if (existingReplay != null && alreadyTombstoned) {
                return@withTransaction CancellationAdmissionResult.AcceptedAndCancelled(
                    sosId = cancelMsg.sosId,
                    originNodeId = cancelOrigin,
                    propagateToPeers = false,
                    alreadyCancelled = true
                )
            }

            // 3. Record replay protection entry
            replayDao.insertReplayRecord(
                ReplayRecordEntity(
                    messageId = msgId,
                    sosId = cancelMsg.sosId,
                    originNodeId = cancelOrigin,
                    eventType = MessageType.CANCEL.name,
                    eventSeq = cancelMsg.eventSeq,
                    createdAtMs = cancelMsg.sentMs,
                    expiresAtMs = nowMs + tombstoneRetentionMs,
                    recordedAtMs = nowMs
                )
            )

            // 4. Write durable cancel tombstone and mark sos_sequence_state cancelled
            routingDao.upsert(
                RoutingStateEntity(
                    recordKey = "tombstone|${cancelMsg.sosId}",
                    kind = RoutingStateKinds.CANCEL_TOMBSTONE,
                    sosId = cancelMsg.sosId,
                    nodeId = cancelOrigin,
                    detail = "cancelled_seq=${cancelMsg.eventSeq};msgId=$msgId",
                    createdAtMs = nowMs,
                    expiresAtMs = nowMs + tombstoneRetentionMs
                )
            )
            val highestSeq = maxOf(existingSeq?.latestAcceptedSeq ?: 0L, cancelMsg.eventSeq)
            val latestTs = maxOf(existingSeq?.latestEventTimestampMs ?: 0L, cancelMsg.sentMs)
            replayDao.upsertSosSequence(
                SosSequenceEntity(
                    sosId = cancelMsg.sosId,
                    originNodeId = cancelOrigin,
                    latestAcceptedSeq = highestSeq,
                    latestEventTimestampMs = latestTs,
                    cancelled = true,
                    updatedAtMs = nowMs
                )
            )

            // 5. Transition all existing SOS / UPDATE rows for this sosId to CANCELLED
            messageDao.updateLifecycleBySosId(cancelMsg.sosId, MessageLifecycleStates.CANCELLED)

            CancellationAdmissionResult.AcceptedAndCancelled(
                sosId = cancelMsg.sosId,
                originNodeId = cancelOrigin,
                propagateToPeers = !alreadyTombstoned,
                alreadyCancelled = alreadyTombstoned
            )
        }
    }

    suspend fun isCancelled(sosId: String): Boolean {
        if (routingDao.hasCancelTombstone(sosId)) return true
        return replayDao.getSosSequence(sosId)?.cancelled == true
    }
}
