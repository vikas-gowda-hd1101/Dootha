package com.example.core

import android.util.Log

const val DHOOTA_M1_LOG_TAG = "DHOOTA_M1"

/**
 * Explicit transport attempt lifecycle for a single (message, targetNodeId) pair.
 *
 * Distinctions enforced across M1:
 * - [PENDING] means routing decided to transmit and created an attempt; it has NOT been sent yet.
 * - [TRANSPORT_IN_PROGRESS] means Nearby accepted the sendPayload request or reported IN_PROGRESS;
 *   it is NOT proof of transfer completion.
 * - [TRANSPORT_COMPLETED] means Nearby reported PayloadTransferUpdate.Status.SUCCESS;
 *   it is NOT proof of durable storage or application custody (deferred to M2).
 * - [TRANSPORT_FAILED] is the explicit failure state before releasing into [RETRY_ELIGIBLE].
 * - [RETRY_ELIGIBLE] means pending state is released and a later encounter or bounded retry may re-attempt.
 */
enum class TransferState {
    NOT_ATTEMPTED,
    PENDING,
    TRANSPORT_IN_PROGRESS,
    TRANSPORT_COMPLETED,
    TRANSPORT_FAILED,
    RETRY_ELIGIBLE
}

/**
 * Transport-agnostic mirror of Nearby Connections PayloadTransferUpdate.Status
 * so transfer lifecycle transitions are fully testable in JVM unit tests.
 */
enum class NearbyTransferStatus {
    IN_PROGRESS,
    SUCCESS,
    FAILURE,
    CANCELED
}

/**
 * Stable internal message-attempt identity derived purely from existing wire protocol fields
 * without changing the on-wire JSON format or protocol version.
 *
 * Ensures UPDATE messages for an existing SOS have their own transfer identity distinct
 * from the original SOS and from prior UPDATEs.
 */
data class TransferMessageKey(
    val sosId: String,
    val messageType: MessageType,
    val senderId: String,
    val sentMs: Long,
    val targetNodeId: String
) {
    val keyString: String
        get() = "${messageType.name}|$sosId|$senderId|$sentMs->$targetNodeId"

    companion object {
        fun from(message: DhootaMessage, targetNodeId: String): TransferMessageKey =
            TransferMessageKey(
                sosId = message.sosId,
                messageType = message.type,
                senderId = message.senderId,
                sentMs = message.sentMs,
                targetNodeId = targetNodeId
            )
    }
}

/**
 * Immutable snapshot of one tracked message-transfer attempt for a stable target node ID.
 */
data class TransferAttemptRecord(
    val key: TransferMessageKey,
    val message: DhootaMessage,
    val attemptNumber: Int,
    val state: TransferState,
    val payloadId: Long? = null,
    val endpointId: String? = null,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val lastFailureReason: String? = null,
    val consecutiveFailures: Int = 0,
    val nextRetryEarliestMs: Long = 0L,
    val inProgressLogged: Boolean = false
) {
    val isInFlight: Boolean
        get() = state == TransferState.PENDING || state == TransferState.TRANSPORT_IN_PROGRESS

    val isCompleted: Boolean
        get() = state == TransferState.TRANSPORT_COMPLETED

    val isRetryEligible: Boolean
        get() = state == TransferState.RETRY_ELIGIBLE
}

/**
 * Structured, PII-safe diagnostic event logged under tag [DHOOTA_M1_LOG_TAG].
 * Structurally excludes victim names, phone numbers, medical info, raw GPS coordinates,
 * and decrypted payload bodies.
 */
data class TransportDiagnosticEvent(
    val event: String,
    val timestampMs: Long,
    val messageKey: String,
    val sosId: String,
    val targetNodeId: String,
    val endpointId: String?,
    val messageType: MessageType,
    val attemptNumber: Int,
    val transferStatus: TransferState,
    val failureReason: String?
) {
    fun formatLogLine(): String =
        "event=$event ts=$timestampMs msgKey=$messageKey sosId=$sosId " +
            "targetNode=$targetNodeId endpoint=${endpointId ?: "none"} " +
            "type=${messageType.name} attempt=$attemptNumber " +
            "status=${transferStatus.name} reason=${failureReason ?: "none"}"
}

interface TransportDiagnosticLogger {
    fun log(event: TransportDiagnosticEvent)
}

object LogcatTransportDiagnosticLogger : TransportDiagnosticLogger {
    override fun log(event: TransportDiagnosticEvent) {
        val line = event.formatLogLine()
        runCatching {
            when (event.transferStatus) {
                TransferState.TRANSPORT_FAILED,
                TransferState.RETRY_ELIGIBLE -> Log.w(DHOOTA_M1_LOG_TAG, line)
                else -> Log.i(DHOOTA_M1_LOG_TAG, line)
            }
        }
    }
}

object NoOpTransportDiagnosticLogger : TransportDiagnosticLogger {
    override fun log(event: TransportDiagnosticEvent) = Unit
}

/**
 * Bounded retry backoff policy for the current running process.
 * Reconnect-triggered retries may fire immediately once the peer reconnects;
 * in-connection retries respect an exponential delay and max automatic retry count
 * so transient failures never create an unlimited tight loop.
 */
object TransportRetryPolicy {
    const val BASE_RETRY_DELAY_MS = 2_500L
    const val MAX_RETRY_DELAY_MS = 15_000L
    const val MAX_AUTO_RETRIES_PER_CONNECTION = 3

    fun computeNextRetryEarliestMs(nowMs: Long, consecutiveFailures: Int): Long {
        val shift = (consecutiveFailures - 1).coerceIn(0, 3)
        val delay = (BASE_RETRY_DELAY_MS shl shift).coerceAtMost(MAX_RETRY_DELAY_MS)
        return nowMs + delay
    }
}

/**
 * Pure state-transition helpers for [TransferAttemptRecord] maps keyed by [TransferMessageKey].
 * Never mutates inputs; returns updated maps and structured diagnostic events.
 */
object TransportAttemptStateMachine {

    data class ReserveOutcome(
        val allowed: Boolean,
        val attempts: Map<TransferMessageKey, TransferAttemptRecord>,
        val record: TransferAttemptRecord,
        val events: List<TransportDiagnosticEvent>
    )

    data class TransitionOutcome(
        val attempts: Map<TransferMessageKey, TransferAttemptRecord>,
        val payloadToKey: Map<Long, TransferMessageKey>,
        val updatedRecord: TransferAttemptRecord?,
        val events: List<TransportDiagnosticEvent>
    )

    fun stateFor(
        attempts: Map<TransferMessageKey, TransferAttemptRecord>,
        key: TransferMessageKey
    ): TransferState = attempts[key]?.state ?: TransferState.NOT_ATTEMPTED

    /**
     * Reserves a new PENDING transfer attempt if not already in-flight or completed.
     * Duplicate attempts while PENDING or TRANSPORT_IN_PROGRESS are suppressed.
     */
    fun reservePendingAttempt(
        attempts: Map<TransferMessageKey, TransferAttemptRecord>,
        message: DhootaMessage,
        targetNodeId: String,
        nowMs: Long
    ): ReserveOutcome {
        val key = TransferMessageKey.from(message, targetNodeId)
        val existing = attempts[key]

        if (existing != null && (existing.isInFlight || existing.isCompleted)) {
            val reason = if (existing.isCompleted) "ALREADY_COMPLETED" else "ALREADY_IN_FLIGHT"
            val dupEvent = buildEvent(
                event = "DUPLICATE_ATTEMPT_SUPPRESSED",
                record = existing,
                nowMs = nowMs,
                reason = reason
            )
            return ReserveOutcome(
                allowed = false,
                attempts = attempts,
                record = existing,
                events = listOf(dupEvent)
            )
        }

        val nextAttemptNumber = (existing?.attemptNumber ?: 0) + 1
        val created = TransferAttemptRecord(
            key = key,
            message = message,
            attemptNumber = nextAttemptNumber,
            state = TransferState.PENDING,
            payloadId = null,
            endpointId = null,
            createdAtMs = existing?.createdAtMs ?: nowMs,
            updatedAtMs = nowMs,
            lastFailureReason = null,
            consecutiveFailures = existing?.consecutiveFailures ?: 0,
            nextRetryEarliestMs = 0L,
            inProgressLogged = false
        )
        return ReserveOutcome(
            allowed = true,
            attempts = attempts + (key to created),
            record = created,
            events = listOf(
                buildEvent(
                    event = "ATTEMPT_CREATED",
                    record = created,
                    nowMs = nowMs,
                    reason = null
                )
            )
        )
    }

    /**
     * Binds the Nearby payloadId and resolved endpointId immediately before calling sendPayload()
     * so early PayloadTransferUpdate callbacks cannot race ahead of addOnSuccessListener().
     * Keeps state as PENDING until sendPayload() is accepted or PayloadTransferUpdate arrives.
     */
    fun bindOutgoingPayload(
        attempts: Map<TransferMessageKey, TransferAttemptRecord>,
        payloadToKey: Map<Long, TransferMessageKey>,
        key: TransferMessageKey,
        payloadId: Long,
        endpointId: String,
        nowMs: Long
    ): TransitionOutcome {
        val current = attempts[key] ?: return TransitionOutcome(attempts, payloadToKey, null, emptyList())
        if (current.isCompleted) {
            return TransitionOutcome(attempts, payloadToKey, current, emptyList())
        }
        val updated = current.copy(
            payloadId = payloadId,
            endpointId = endpointId,
            updatedAtMs = nowMs
        )
        return TransitionOutcome(
            attempts = attempts + (key to updated),
            payloadToKey = payloadToKey + (payloadId to key),
            updatedRecord = updated,
            events = listOf(
                buildEvent(
                    event = "TARGET_NODE_RESOLVED",
                    record = updated,
                    nowMs = nowMs,
                    reason = null
                )
            )
        )
    }

    /**
     * Records that ConnectionsClient.sendPayload() task succeeded (stack accepted the send request).
     * Moves PENDING -> TRANSPORT_IN_PROGRESS. Does NOT mark TRANSPORT_COMPLETED.
     * If PayloadTransferUpdate already completed or failed this attempt, does not regress state.
     */
    fun onSendPayloadAccepted(
        attempts: Map<TransferMessageKey, TransferAttemptRecord>,
        payloadToKey: Map<Long, TransferMessageKey>,
        key: TransferMessageKey,
        payloadId: Long,
        endpointId: String,
        nowMs: Long
    ): TransitionOutcome {
        val current = attempts[key] ?: return TransitionOutcome(attempts, payloadToKey, null, emptyList())
        if (current.isCompleted || current.isRetryEligible || current.state == TransferState.TRANSPORT_FAILED) {
            return TransitionOutcome(attempts, payloadToKey, current, emptyList())
        }
        val updated = current.copy(
            state = TransferState.TRANSPORT_IN_PROGRESS,
            payloadId = payloadId,
            endpointId = endpointId,
            updatedAtMs = nowMs,
            inProgressLogged = true
        )
        return TransitionOutcome(
            attempts = attempts + (key to updated),
            payloadToKey = payloadToKey + (payloadId to key),
            updatedRecord = updated,
            events = listOf(
                buildEvent(
                    event = "SEND_PAYLOAD_ACCEPTED",
                    record = updated,
                    nowMs = nowMs,
                    reason = null
                )
            )
        )
    }

    /**
     * Records an explicit failure (missing endpoint, sendPayload failure, transfer failure/cancel,
     * disconnect during transfer) and transitions TRANSPORT_FAILED -> RETRY_ELIGIBLE so pending
     * state is released for a future retry.
     */
    fun onTransferFailed(
        attempts: Map<TransferMessageKey, TransferAttemptRecord>,
        payloadToKey: Map<Long, TransferMessageKey>,
        key: TransferMessageKey,
        eventName: String,
        reason: String,
        nowMs: Long
    ): TransitionOutcome {
        val current = attempts[key] ?: return TransitionOutcome(attempts, payloadToKey, null, emptyList())
        if (current.isCompleted) {
            return TransitionOutcome(attempts, payloadToKey, current, emptyList())
        }
        val cleanedPayloadMap = current.payloadId?.let { payloadToKey - it } ?: payloadToKey
        val failures = current.consecutiveFailures + 1
        val failedSnapshot = current.copy(
            state = TransferState.TRANSPORT_FAILED,
            payloadId = null,
            updatedAtMs = nowMs,
            lastFailureReason = reason,
            consecutiveFailures = failures
        )
        val retryEligible = failedSnapshot.copy(
            state = TransferState.RETRY_ELIGIBLE,
            nextRetryEarliestMs = TransportRetryPolicy.computeNextRetryEarliestMs(nowMs, failures)
        )
        return TransitionOutcome(
            attempts = attempts + (key to retryEligible),
            payloadToKey = cleanedPayloadMap,
            updatedRecord = retryEligible,
            events = listOf(
                buildEvent(event = eventName, record = failedSnapshot, nowMs = nowMs, reason = reason),
                buildEvent(
                    event = "RETRY_ELIGIBILITY_RESTORED",
                    record = retryEligible,
                    nowMs = nowMs,
                    reason = reason
                )
            )
        )
    }

    /**
     * Processes a Nearby PayloadTransferUpdate for an outgoing payloadId.
     * Unmapped payloadIds (such as incoming BYTES updates) are ignored without error.
     */
    fun onPayloadTransferUpdate(
        attempts: Map<TransferMessageKey, TransferAttemptRecord>,
        payloadToKey: Map<Long, TransferMessageKey>,
        payloadId: Long,
        status: NearbyTransferStatus,
        nowMs: Long
    ): TransitionOutcome {
        val key = payloadToKey[payloadId]
            ?: return TransitionOutcome(attempts, payloadToKey, null, emptyList())
        val current = attempts[key]
            ?: return TransitionOutcome(attempts, payloadToKey - payloadId, null, emptyList())

        return when (status) {
            NearbyTransferStatus.IN_PROGRESS -> {
                if (current.isCompleted) {
                    TransitionOutcome(attempts, payloadToKey, current, emptyList())
                } else {
                    val shouldLog = !current.inProgressLogged
                    val updated = current.copy(
                        state = TransferState.TRANSPORT_IN_PROGRESS,
                        updatedAtMs = nowMs,
                        inProgressLogged = true
                    )
                    val events = if (shouldLog) {
                        listOf(
                            buildEvent(
                                event = "PAYLOAD_TRANSFER_IN_PROGRESS",
                                record = updated,
                                nowMs = nowMs,
                                reason = null
                            )
                        )
                    } else {
                        emptyList()
                    }
                    TransitionOutcome(attempts + (key to updated), payloadToKey, updated, events)
                }
            }

            NearbyTransferStatus.SUCCESS -> {
                val completed = current.copy(
                    state = TransferState.TRANSPORT_COMPLETED,
                    payloadId = payloadId,
                    updatedAtMs = nowMs,
                    lastFailureReason = null,
                    consecutiveFailures = 0,
                    nextRetryEarliestMs = 0L
                )
                TransitionOutcome(
                    attempts = attempts + (key to completed),
                    payloadToKey = payloadToKey - payloadId,
                    updatedRecord = completed,
                    events = listOf(
                        buildEvent(
                            event = "PAYLOAD_TRANSFER_COMPLETED",
                            record = completed,
                            nowMs = nowMs,
                            reason = null
                        )
                    )
                )
            }

            NearbyTransferStatus.FAILURE -> onTransferFailed(
                attempts = attempts,
                payloadToKey = payloadToKey,
                key = key,
                eventName = "PAYLOAD_TRANSFER_FAILED",
                reason = "NEARBY_TRANSFER_FAILURE",
                nowMs = nowMs
            )

            NearbyTransferStatus.CANCELED -> onTransferFailed(
                attempts = attempts,
                payloadToKey = payloadToKey,
                key = key,
                eventName = "PAYLOAD_TRANSFER_FAILED",
                reason = "NEARBY_TRANSFER_CANCELED",
                nowMs = nowMs
            )
        }
    }

    /**
     * Releases all in-flight attempts targeting [disconnectedNodeId] (or bound to [endpointId])
     * into RETRY_ELIGIBLE when a peer disconnects mid-transfer.
     */
    fun onPeerDisconnected(
        attempts: Map<TransferMessageKey, TransferAttemptRecord>,
        payloadToKey: Map<Long, TransferMessageKey>,
        disconnectedNodeId: String?,
        endpointId: String,
        nowMs: Long
    ): TransitionOutcome {
        var workingAttempts = attempts
        var workingPayloadMap = payloadToKey
        val allEvents = mutableListOf<TransportDiagnosticEvent>()
        var lastUpdated: TransferAttemptRecord? = null

        val impactedKeys = workingAttempts.values
            .filter { record ->
                record.isInFlight && (
                    (disconnectedNodeId != null && record.key.targetNodeId == disconnectedNodeId) ||
                        record.endpointId == endpointId
                    )
            }
            .map { it.key }

        for (key in impactedKeys) {
            val res = onTransferFailed(
                attempts = workingAttempts,
                payloadToKey = workingPayloadMap,
                key = key,
                eventName = "PEER_DISCONNECTED_DURING_TRANSFER",
                reason = "PEER_DISCONNECTED_DURING_TRANSFER",
                nowMs = nowMs
            )
            workingAttempts = res.attempts
            workingPayloadMap = res.payloadToKey
            lastUpdated = res.updatedRecord
            allEvents += res.events
        }

        return TransitionOutcome(workingAttempts, workingPayloadMap, lastUpdated, allEvents)
    }

    private fun buildEvent(
        event: String,
        record: TransferAttemptRecord,
        nowMs: Long,
        reason: String?
    ): TransportDiagnosticEvent = TransportDiagnosticEvent(
        event = event,
        timestampMs = nowMs,
        messageKey = record.key.keyString,
        sosId = record.key.sosId,
        targetNodeId = record.key.targetNodeId,
        endpointId = record.endpointId,
        messageType = record.key.messageType,
        attemptNumber = record.attemptNumber,
        transferStatus = record.state,
        failureReason = reason
    )
}
