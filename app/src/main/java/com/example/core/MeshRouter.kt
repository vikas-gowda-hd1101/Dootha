package com.example.core

data class FeedbackKey(
    val type: MessageType,
    val sosId: String,
    val senderId: String
)

sealed interface RouterAction {
    data class SendToNode(
        val targetNodeId: String,
        val message: DhootaMessage,
        val attemptKey: TransferMessageKey = TransferMessageKey.from(message, targetNodeId),
        val attemptNumber: Int = 1
    ) : RouterAction

    data class TriggerIncomingAlert(val alert: HeldAlert) : RouterAction
    data class StopAlarmAndCancelNotification(val sosId: String) : RouterAction
    data class CloseAlertScreen(val sosId: String) : RouterAction
}

data class MeshRoutingState(
    val localNodeId: String,
    val localDisplayName: String,
    val ownSos: ActiveSosState? = null,
    val heldAlerts: Map<String, HeldAlert> = emptyMap(),
    val cancelledSosIds: Set<String> = emptySet(),
    val upstreamRoutesBySos: Map<String, Set<String>> = emptyMap(),
    /**
     * Nodes excluded from future SOS forwarding because they originated the SOS,
     * delivered it upstream to this node, or completed a genuine TRANSPORT_COMPLETED transfer.
     * Creating a SendToNode action NEVER adds a node here prematurely.
     */
    val completedForwardedNodesBySos: Map<String, Set<String>> = emptyMap(),
    /** Tracked transfer attempts keyed by stable TransferMessageKey. */
    val transferAttempts: Map<TransferMessageKey, TransferAttemptRecord> = emptyMap(),
    /** Outgoing Nearby payloadId -> TransferMessageKey map for PayloadTransferUpdate callbacks. */
    val outgoingPayloadToKey: Map<Long, TransferMessageKey> = emptyMap(),
    /** Targets that returned a matching durable CUSTODY_ACK for a given SOS (keyed by sosId). */
    val custodyConfirmedNodesBySos: Map<String, Set<String>> = emptyMap(),
    val seenFeedback: Set<FeedbackKey> = emptySet(),
    /** Canonical CANCEL envelopes retained so offline/later-reconnecting carriers receive cancellation. */
    val pendingCancelEnvelopesBySos: Map<String, DhootaMessage> = emptyMap()
) {
    fun transferStateOf(key: TransferMessageKey): TransferState =
        TransportAttemptStateMachine.stateFor(transferAttempts, key)

    fun hasCompletedForward(sosId: String, targetNodeId: String): Boolean =
        targetNodeId in completedForwardedNodesBySos[sosId].orEmpty()

    fun hasInFlightSosForward(sosId: String, targetNodeId: String): Boolean =
        transferAttempts.values.any {
            it.key.sosId == sosId &&
                it.key.targetNodeId == targetNodeId &&
                it.key.messageType == MessageType.SOS &&
                it.isInFlight
        }
}

data class RoutingResult(
    val state: MeshRoutingState,
    val actions: List<RouterAction>,
    val diagnosticEvents: List<TransportDiagnosticEvent> = emptyList()
)

/**
 * Pure, deterministic store-and-forward router keyed strictly by stable 8-char nodeId.
 *
 * M1 Transport Reliability Guarantees:
 * - Creating a RouterAction.SendToNode reserves a PENDING attempt and NEVER marks a target
 *   as transferred/forwarded until genuine PayloadTransferUpdate.Status.SUCCESS arrives.
 * - Duplicate concurrent attempts while PENDING or TRANSPORT_IN_PROGRESS are suppressed.
 * - Missing endpoint, sendPayload failure, PayloadTransferUpdate FAILURE/CANCELED, and
 *   mid-transfer disconnect all release PENDING state into RETRY_ELIGIBLE.
 * - Reconnect and bounded retry re-attempt RETRY_ELIGIBLE transfers.
 * - Preserves existing 3-hop routing policy and wire protocol compatibility.
 */
object MeshRouter {

    fun onPeerConnected(
        state: MeshRoutingState,
        peerNodeId: String,
        nowMs: Long,
        allowThirdPartyRelay: Boolean = true
    ): RoutingResult {
        val actions = mutableListOf<RouterAction>()
        val events = mutableListOf<TransportDiagnosticEvent>()
        var workingAttempts = state.transferAttempts
        var updatedOwnSos = state.ownSos

        // 1. Recovery: if ownSos is active, schedule SOS send to newly connected peer if not completed/in-flight
        val activeSos = updatedOwnSos
        if (activeSos != null && activeSos.phase == SosPhase.ACTIVE && peerNodeId != state.localNodeId) {
            val fix = activeSos.locationFix
            val effectiveSentMs = activeSos.sentMs ?: nowMs
            val sosMsg = activeSos.signedWireEnvelope ?: DhootaMessage(
                type = MessageType.SOS,
                sosId = activeSos.sosId,
                senderId = state.localNodeId,
                name = state.localDisplayName,
                lat = fix?.lat,
                lon = fix?.lon,
                accM = fix?.accM,
                fixTimeMs = fix?.fixTimeMs,
                live = fix?.live ?: false,
                sentMs = effectiveSentMs,
                hops = 0,
                eventSeq = activeSos.eventSeq
            )
            updatedOwnSos = activeSos.copy(sentMs = effectiveSentMs, signedWireEnvelope = sosMsg)
            val outcome = TransportAttemptStateMachine.reservePendingAttempt(
                attempts = workingAttempts,
                message = sosMsg,
                targetNodeId = peerNodeId,
                nowMs = nowMs
            )
            workingAttempts = outcome.attempts
            events += outcome.events
            if (outcome.allowed) {
                actions += RouterAction.SendToNode(
                    targetNodeId = peerNodeId,
                    message = sosMsg,
                    attemptKey = outcome.record.key,
                    attemptNumber = outcome.record.attemptNumber
                )
            }
        }

        // 2. Propagate pending CANCEL envelopes to reconnecting peers (even across offline cancellations)
        for ((cancelSosId, cancelMsg) in state.pendingCancelEnvelopesBySos) {
            if (peerNodeId == state.localNodeId || peerNodeId == cancelMsg.senderId) continue
            val nextHops = cancelMsg.hops
            if (nextHops > MAX_RELAY_HOPS) continue
            val cancelKey = TransferMessageKey.from(cancelMsg, peerNodeId)
            if (workingAttempts[cancelKey]?.isCompleted == true) continue
            val outcome = TransportAttemptStateMachine.reservePendingAttempt(
                attempts = workingAttempts,
                message = cancelMsg,
                targetNodeId = peerNodeId,
                nowMs = nowMs
            )
            workingAttempts = outcome.attempts
            events += outcome.events
            if (outcome.allowed) {
                actions += RouterAction.SendToNode(
                    targetNodeId = peerNodeId,
                    message = cancelMsg,
                    attemptKey = outcome.record.key,
                    attemptNumber = outcome.record.attemptNumber
                )
            }
        }

        // 3. Store-and-forward: forward every non-expired fresh held alert when carrier relay is enabled
        if (allowThirdPartyRelay) {
            for ((sosId, alert) in state.heldAlerts) {
                if (alert.isDebugPreview) continue
                if (sosId in state.cancelledSosIds) continue
                if (alert.originNodeId == peerNodeId) continue
                if (alert.freshnessState != com.example.routing.LifecycleFreshnessState.FRESH_CONFIRMED.name) continue
                if (alert.expiresAtMs != null && nowMs >= alert.expiresAtMs) continue
                if (alert.hops >= MAX_RELAY_HOPS) continue
                if (peerNodeId in state.completedForwardedNodesBySos[sosId].orEmpty()) continue

                val nextHops = alert.hops + 1
                if (nextHops <= MAX_RELAY_HOPS) {
                    val forwardMsg = alert.toForwardMessage(nextHops)
                    val outcome = TransportAttemptStateMachine.reservePendingAttempt(
                        attempts = workingAttempts,
                        message = forwardMsg,
                        targetNodeId = peerNodeId,
                        nowMs = nowMs
                    )
                    workingAttempts = outcome.attempts
                    events += outcome.events
                    if (outcome.allowed) {
                        actions += RouterAction.SendToNode(
                            targetNodeId = peerNodeId,
                            message = forwardMsg,
                            attemptKey = outcome.record.key,
                            attemptNumber = outcome.record.attemptNumber
                        )
                    }
                }
            }
        }

        // 3. Reconnect-triggered retry for any other RETRY_ELIGIBLE attempts targeting this peer
        // (e.g., UPDATE, CANCEL, RECEIPT, GOING that previously failed/disconnected)
        val retryableNonSos = workingAttempts.values
            .filter { record ->
                record.key.targetNodeId == peerNodeId &&
                    record.isRetryEligible &&
                    record.key.messageType != MessageType.SOS &&
                    isAttemptStillRelevant(state, record)
            }
            .sortedBy { it.createdAtMs }

        for (record in retryableNonSos) {
            val outcome = TransportAttemptStateMachine.reservePendingAttempt(
                attempts = workingAttempts,
                message = record.message,
                targetNodeId = peerNodeId,
                nowMs = nowMs
            )
            workingAttempts = outcome.attempts
            events += outcome.events
            if (outcome.allowed) {
                actions += RouterAction.SendToNode(
                    targetNodeId = peerNodeId,
                    message = record.message,
                    attemptKey = outcome.record.key,
                    attemptNumber = outcome.record.attemptNumber
                )
            }
        }

        val syncedOwnSos = syncOwnSosTransferSets(updatedOwnSos, workingAttempts)
        return RoutingResult(
            state = state.copy(
                ownSos = syncedOwnSos,
                transferAttempts = workingAttempts
            ),
            actions = actions,
            diagnosticEvents = events
        )
    }

    /**
     * Collects bounded timer-based retries for currently connected peers whose RETRY_ELIGIBLE
     * backoff window has elapsed and whose consecutive failures have not exceeded the automatic cap.
     */
    fun collectDueRetries(
        state: MeshRoutingState,
        connectedNodeIds: Set<String>,
        nowMs: Long
    ): RoutingResult {
        val actions = mutableListOf<RouterAction>()
        val events = mutableListOf<TransportDiagnosticEvent>()
        var workingAttempts = state.transferAttempts

        val dueRecords = workingAttempts.values
            .filter { record ->
                record.isRetryEligible &&
                    record.key.targetNodeId in connectedNodeIds &&
                    record.consecutiveFailures <= TransportRetryPolicy.MAX_AUTO_RETRIES_PER_CONNECTION &&
                    nowMs >= record.nextRetryEarliestMs &&
                    isAttemptStillRelevant(state, record)
            }
            .sortedBy { it.nextRetryEarliestMs }

        for (record in dueRecords) {
            val outcome = TransportAttemptStateMachine.reservePendingAttempt(
                attempts = workingAttempts,
                message = record.message,
                targetNodeId = record.key.targetNodeId,
                nowMs = nowMs
            )
            workingAttempts = outcome.attempts
            events += outcome.events
            if (outcome.allowed) {
                actions += RouterAction.SendToNode(
                    targetNodeId = record.key.targetNodeId,
                    message = record.message,
                    attemptKey = outcome.record.key,
                    attemptNumber = outcome.record.attemptNumber
                )
            }
        }

        val syncedOwnSos = syncOwnSosTransferSets(state.ownSos, workingAttempts)
        return RoutingResult(
            state = state.copy(
                ownSos = syncedOwnSos,
                transferAttempts = workingAttempts
            ),
            actions = actions,
            diagnosticEvents = events
        )
    }

    fun onTargetPayloadBound(
        state: MeshRoutingState,
        key: TransferMessageKey,
        payloadId: Long,
        endpointId: String,
        nowMs: Long
    ): RoutingResult {
        val outcome = TransportAttemptStateMachine.bindOutgoingPayload(
            attempts = state.transferAttempts,
            payloadToKey = state.outgoingPayloadToKey,
            key = key,
            payloadId = payloadId,
            endpointId = endpointId,
            nowMs = nowMs
        )
        return RoutingResult(
            state = state.copy(
                transferAttempts = outcome.attempts,
                outgoingPayloadToKey = outcome.payloadToKey
            ),
            actions = emptyList(),
            diagnosticEvents = outcome.events
        )
    }

    fun onSendPayloadAccepted(
        state: MeshRoutingState,
        key: TransferMessageKey,
        payloadId: Long,
        endpointId: String,
        nowMs: Long
    ): RoutingResult {
        val outcome = TransportAttemptStateMachine.onSendPayloadAccepted(
            attempts = state.transferAttempts,
            payloadToKey = state.outgoingPayloadToKey,
            key = key,
            payloadId = payloadId,
            endpointId = endpointId,
            nowMs = nowMs
        )
        val syncedOwnSos = syncOwnSosTransferSets(state.ownSos, outcome.attempts)
        return RoutingResult(
            state = state.copy(
                ownSos = syncedOwnSos,
                transferAttempts = outcome.attempts,
                outgoingPayloadToKey = outcome.payloadToKey
            ),
            actions = emptyList(),
            diagnosticEvents = outcome.events
        )
    }

    fun onMissingEndpointMapping(
        state: MeshRoutingState,
        key: TransferMessageKey,
        nowMs: Long
    ): RoutingResult {
        val outcome = TransportAttemptStateMachine.onTransferFailed(
            attempts = state.transferAttempts,
            payloadToKey = state.outgoingPayloadToKey,
            key = key,
            eventName = "MISSING_ENDPOINT_MAPPING",
            reason = "MISSING_ENDPOINT_MAPPING",
            nowMs = nowMs
        )
        val syncedOwnSos = syncOwnSosTransferSets(state.ownSos, outcome.attempts)
        return RoutingResult(
            state = state.copy(
                ownSos = syncedOwnSos,
                transferAttempts = outcome.attempts,
                outgoingPayloadToKey = outcome.payloadToKey
            ),
            actions = emptyList(),
            diagnosticEvents = outcome.events
        )
    }

    fun onSendPayloadTaskFailed(
        state: MeshRoutingState,
        key: TransferMessageKey,
        reason: String,
        nowMs: Long
    ): RoutingResult {
        val outcome = TransportAttemptStateMachine.onTransferFailed(
            attempts = state.transferAttempts,
            payloadToKey = state.outgoingPayloadToKey,
            key = key,
            eventName = "SEND_PAYLOAD_FAILED",
            reason = reason,
            nowMs = nowMs
        )
        val syncedOwnSos = syncOwnSosTransferSets(state.ownSos, outcome.attempts)
        return RoutingResult(
            state = state.copy(
                ownSos = syncedOwnSos,
                transferAttempts = outcome.attempts,
                outgoingPayloadToKey = outcome.payloadToKey
            ),
            actions = emptyList(),
            diagnosticEvents = outcome.events
        )
    }

    fun onPayloadTransferUpdate(
        state: MeshRoutingState,
        payloadId: Long,
        status: NearbyTransferStatus,
        nowMs: Long
    ): RoutingResult {
        val outcome = TransportAttemptStateMachine.onPayloadTransferUpdate(
            attempts = state.transferAttempts,
            payloadToKey = state.outgoingPayloadToKey,
            payloadId = payloadId,
            status = status,
            nowMs = nowMs
        )

        var updatedCompletedForwarded = state.completedForwardedNodesBySos
        val record = outcome.updatedRecord
        if (status == NearbyTransferStatus.SUCCESS && record != null && record.isCompleted) {
            if (record.key.messageType == MessageType.SOS && record.key.sosId != state.ownSos?.sosId) {
                val sosId = record.key.sosId
                val existingSet = updatedCompletedForwarded[sosId].orEmpty()
                updatedCompletedForwarded = updatedCompletedForwarded + (sosId to (existingSet + record.key.targetNodeId))
            }
        }

        val syncedOwnSos = syncOwnSosTransferSets(state.ownSos, outcome.attempts)
        return RoutingResult(
            state = state.copy(
                ownSos = syncedOwnSos,
                completedForwardedNodesBySos = updatedCompletedForwarded,
                transferAttempts = outcome.attempts,
                outgoingPayloadToKey = outcome.payloadToKey
            ),
            actions = emptyList(),
            diagnosticEvents = outcome.events
        )
    }

    fun onPeerDisconnected(
        state: MeshRoutingState,
        disconnectedNodeId: String?,
        endpointId: String,
        nowMs: Long
    ): RoutingResult {
        val outcome = TransportAttemptStateMachine.onPeerDisconnected(
            attempts = state.transferAttempts,
            payloadToKey = state.outgoingPayloadToKey,
            disconnectedNodeId = disconnectedNodeId,
            endpointId = endpointId,
            nowMs = nowMs
        )
        val syncedOwnSos = syncOwnSosTransferSets(state.ownSos, outcome.attempts)
        return RoutingResult(
            state = state.copy(
                ownSos = syncedOwnSos,
                transferAttempts = outcome.attempts,
                outgoingPayloadToKey = outcome.payloadToKey
            ),
            actions = emptyList(),
            diagnosticEvents = outcome.events
        )
    }

    fun onIncomingMessage(
        state: MeshRoutingState,
        fromNodeId: String,
        message: DhootaMessage,
        connectedNodeIds: Set<String>,
        nowMs: Long,
        allowThirdPartyRelay: Boolean = true
    ): RoutingResult {
        return when (message.type) {
            MessageType.SOS -> handleIncomingSosOrNewUpdate(
                state,
                fromNodeId,
                message,
                if (allowThirdPartyRelay) connectedNodeIds else emptySet(),
                nowMs
            )
            MessageType.UPDATE -> handleIncomingUpdate(
                state,
                fromNodeId,
                message,
                if (allowThirdPartyRelay) connectedNodeIds else emptySet(),
                nowMs
            )
            MessageType.CANCEL -> handleIncomingCancel(state, fromNodeId, message, connectedNodeIds, nowMs)
            MessageType.CUSTODY_ACK -> handleIncomingCustodyAck(state, fromNodeId, message, nowMs)
            MessageType.RECEIPT, MessageType.GOING ->
                handleIncomingReturnFeedback(state, fromNodeId, message, connectedNodeIds, nowMs)
            MessageType.IDENTITY_HANDSHAKE -> RoutingResult(state, emptyList())
        }
    }

    /**
     * Processes a durable CUSTODY_ACK from a peer.
     * - Verifies it matches an existing tracked transfer to the expected target node.
     * - Rejects ACKs from unexpected/mismatched nodes.
     * - Marks custody confirmed ONLY for the matching target node; preserves the message for other peers.
     */
    fun handleIncomingCustodyAck(
        state: MeshRoutingState,
        fromNodeId: String,
        message: DhootaMessage,
        nowMs: Long
    ): RoutingResult {
        val ackMsgKey = message.ackMessageKey ?: return RoutingResult(state, emptyList())
        // Sender must match the peer that delivered this ACK
        if (message.senderId != fromNodeId) {
            return RoutingResult(state, emptyList())
        }

        // Find matching transfer attempt for this exact messageKey + expected target node
        val matchingEntry = state.transferAttempts.entries.firstOrNull { (k, _) ->
            val canonicalPrefix = "${k.messageType.name}|${k.sosId}|${k.senderId}|${k.sentMs}"
            canonicalPrefix == ackMsgKey && k.targetNodeId == fromNodeId
        } ?: return RoutingResult(state, emptyList())

        val matchedKey = matchingEntry.key
        val matchedRecord = matchingEntry.value
        val completedRecord = matchedRecord.copy(
            state = TransferState.TRANSPORT_COMPLETED,
            updatedAtMs = nowMs,
            lastFailureReason = null,
            consecutiveFailures = 0,
            nextRetryEarliestMs = 0L
        )
        val updatedAttempts = state.transferAttempts + (matchedKey to completedRecord)
        val cleanedPayloadMap = matchedRecord.payloadId?.let { state.outgoingPayloadToKey - it } ?: state.outgoingPayloadToKey

        val sosId = matchedKey.sosId
        val updatedCustody = state.custodyConfirmedNodesBySos + (
            sosId to (state.custodyConfirmedNodesBySos[sosId].orEmpty() + fromNodeId)
            )
        val updatedForwarded = if (matchedKey.messageType == MessageType.SOS && sosId != state.ownSos?.sosId) {
            state.completedForwardedNodesBySos + (
                sosId to (state.completedForwardedNodesBySos[sosId].orEmpty() + fromNodeId)
                )
        } else {
            state.completedForwardedNodesBySos
        }

        val updatedOwn = state.ownSos?.let { own ->
            if (own.sosId == sosId) {
                syncOwnSosTransferSets(
                    own.copy(custodyConfirmedNodeIds = own.custodyConfirmedNodeIds + fromNodeId),
                    updatedAttempts
                )
            } else {
                own
            }
        }

        val event = TransportDiagnosticEvent(
            event = "CUSTODY_ACK_CONFIRMED",
            timestampMs = nowMs,
            messageKey = matchedKey.keyString,
            sosId = sosId,
            targetNodeId = fromNodeId,
            endpointId = matchedRecord.endpointId,
            messageType = MessageType.CUSTODY_ACK,
            attemptNumber = matchedRecord.attemptNumber,
            transferStatus = TransferState.TRANSPORT_COMPLETED,
            failureReason = null
        )

        return RoutingResult(
            state = state.copy(
                ownSos = updatedOwn,
                completedForwardedNodesBySos = updatedForwarded,
                custodyConfirmedNodesBySos = updatedCustody,
                transferAttempts = updatedAttempts,
                outgoingPayloadToKey = cleanedPayloadMap
            ),
            actions = emptyList(),
            diagnosticEvents = listOf(event)
        )
    }

    /**
     * Reserves a tracked M1 transfer attempt for an outbound durable CUSTODY_ACK
     * ONLY AFTER the caller has committed the incoming message inside a Room transaction.
     */
    fun reserveCustodyAckSend(
        state: MeshRoutingState,
        targetNodeId: String,
        ackMessage: DhootaMessage,
        nowMs: Long
    ): RoutingResult {
        val outcome = TransportAttemptStateMachine.reservePendingAttempt(
            attempts = state.transferAttempts,
            message = ackMessage,
            targetNodeId = targetNodeId,
            nowMs = nowMs
        )
        val actions = if (outcome.allowed) {
            listOf(
                RouterAction.SendToNode(
                    targetNodeId = targetNodeId,
                    message = ackMessage,
                    attemptKey = outcome.record.key,
                    attemptNumber = outcome.record.attemptNumber
                )
            )
        } else {
            emptyList()
        }
        return RoutingResult(
            state = state.copy(transferAttempts = outcome.attempts),
            actions = actions,
            diagnosticEvents = outcome.events
        )
    }

    /**
     * Releases a TRANSPORT_COMPLETED attempt that did NOT receive a matching CUSTODY_ACK
     * back into RETRY_ELIGIBLE (bounded by TransportRetryPolicy.MAX_AUTO_RETRIES_PER_CONNECTION)
     * so the sender retries and the receiver can re-ACK without creating a second incident.
     */
    fun requeueAwaitingCustodyAttempt(
        state: MeshRoutingState,
        transferKeyString: String,
        nowMs: Long
    ): RoutingResult {
        val entry = state.transferAttempts.entries.firstOrNull { (k, _) -> k.keyString == transferKeyString }
            ?: return RoutingResult(state, emptyList())
        val key = entry.key
        val record = entry.value
        if (key.targetNodeId in state.custodyConfirmedNodesBySos[key.sosId].orEmpty()) {
            return RoutingResult(state, emptyList())
        }
        if (record.attemptNumber > TransportRetryPolicy.MAX_AUTO_RETRIES_PER_CONNECTION) {
            return RoutingResult(state, emptyList())
        }
        val retryRecord = record.copy(
            state = TransferState.RETRY_ELIGIBLE,
            payloadId = null,
            updatedAtMs = nowMs,
            lastFailureReason = "CUSTODY_ACK_TIMEOUT",
            consecutiveFailures = (record.consecutiveFailures + 1).coerceAtMost(TransportRetryPolicy.MAX_AUTO_RETRIES_PER_CONNECTION),
            nextRetryEarliestMs = nowMs
        )
        val updatedAttempts = state.transferAttempts + (key to retryRecord)
        val updatedForwarded = if (key.messageType == MessageType.SOS) {
            val existingSet = state.completedForwardedNodesBySos[key.sosId].orEmpty()
            state.completedForwardedNodesBySos + (key.sosId to (existingSet - key.targetNodeId))
        } else {
            state.completedForwardedNodesBySos
        }
        val syncedOwn = syncOwnSosTransferSets(state.ownSos, updatedAttempts)
        val event = TransportDiagnosticEvent(
            event = "CUSTODY_ACK_TIMEOUT_REQUEUE",
            timestampMs = nowMs,
            messageKey = key.keyString,
            sosId = key.sosId,
            targetNodeId = key.targetNodeId,
            endpointId = record.endpointId,
            messageType = key.messageType,
            attemptNumber = record.attemptNumber,
            transferStatus = TransferState.RETRY_ELIGIBLE,
            failureReason = "CUSTODY_ACK_TIMEOUT"
        )
        return RoutingResult(
            state = state.copy(
                ownSos = syncedOwn,
                completedForwardedNodesBySos = updatedForwarded,
                transferAttempts = updatedAttempts
            ),
            actions = emptyList(),
            diagnosticEvents = listOf(event)
        )
    }

    private fun handleIncomingSosOrNewUpdate(
        state: MeshRoutingState,
        fromNodeId: String,
        message: DhootaMessage,
        connectedNodeIds: Set<String>,
        nowMs: Long
    ): RoutingResult {
        val sosId = message.sosId
        // Never alert for own SOS or already-cancelled SOS
        if (state.ownSos?.sosId == sosId || message.senderId == state.localNodeId) {
            return RoutingResult(state, emptyList())
        }
        if (sosId in state.cancelledSosIds) {
            return RoutingResult(state, emptyList())
        }

        val actions = mutableListOf<RouterAction>()
        val events = mutableListOf<TransportDiagnosticEvent>()
        var workingAttempts = state.transferAttempts

        val updatedUpstream = state.upstreamRoutesBySos.toMutableMap()
        updatedUpstream[sosId] = updatedUpstream[sosId].orEmpty() + fromNodeId

        // Send volatile in-memory application RECEIPT back to sender/relay (NOT durable custody)
        val receipt = DhootaMessage(
            type = MessageType.RECEIPT,
            sosId = sosId,
            senderId = state.localNodeId,
            name = state.localDisplayName,
            sentMs = nowMs,
            hops = 0
        )
        val receiptOutcome = TransportAttemptStateMachine.reservePendingAttempt(
            attempts = workingAttempts,
            message = receipt,
            targetNodeId = fromNodeId,
            nowMs = nowMs
        )
        workingAttempts = receiptOutcome.attempts
        events += receiptOutcome.events
        if (receiptOutcome.allowed) {
            actions += RouterAction.SendToNode(
                targetNodeId = fromNodeId,
                message = receipt,
                attemptKey = receiptOutcome.record.key,
                attemptNumber = receiptOutcome.record.attemptNumber
            )
        }

        // Record origin & upstream sender so we never echo back to them, WITHOUT adding relay targets prematurely!
        val updatedCompleted = state.completedForwardedNodesBySos.toMutableMap()
        val excludedTargets = updatedCompleted[sosId].orEmpty() + fromNodeId + message.senderId
        updatedCompleted[sosId] = excludedTargets

        // Dedupe by sosId: if already held, keep upstream route and receipt without re-ringing
        val existing = state.heldAlerts[sosId]
        if (existing != null) {
            return RoutingResult(
                state = state.copy(
                    upstreamRoutesBySos = updatedUpstream,
                    completedForwardedNodesBySos = updatedCompleted,
                    transferAttempts = workingAttempts
                ),
                actions = actions,
                diagnosticEvents = events
            )
        }

        val isEncryptedForOthers =
            message.destinationPolicy == com.example.security.DestinationPolicies.E2EE_AUTHORIZED_RECIPIENTS &&
                message.name.isBlank()
        val newAlert = HeldAlert(
            sosId = sosId,
            originNodeId = message.senderId,
            victimName = if (isEncryptedForOthers) {
                "Protected SOS (Encrypted)"
            } else {
                message.name.ifBlank { "Nearby Person" }
            },
            lat = message.lat,
            lon = message.lon,
            accM = message.accM,
            fixTimeMs = message.fixTimeMs,
            live = message.live,
            sentMs = message.sentMs,
            receivedAtMs = nowMs,
            hops = message.hops,
            originVerified = message.v >= SECURITY_PROTOCOL_VERSION && !message.originSignature.isNullOrBlank(),
            payloadEncryptedForOthers = isEncryptedForOthers,
            eventSeq = message.eventSeq,
            messageId = message.messageId.orEmpty(),
            wireEnvelope = if (message.v >= SECURITY_PROTOCOL_VERSION) message else null
        )
        actions += RouterAction.TriggerIncomingAlert(newAlert)

        val nextHops = message.hops + 1
        if (nextHops <= MAX_RELAY_HOPS) {
            val forwardMsg = newAlert.toForwardMessage(nextHops)
            for (targetNodeId in connectedNodeIds) {
                if (targetNodeId == state.localNodeId) continue
                if (targetNodeId in excludedTargets) continue
                val outcome = TransportAttemptStateMachine.reservePendingAttempt(
                    attempts = workingAttempts,
                    message = forwardMsg,
                    targetNodeId = targetNodeId,
                    nowMs = nowMs
                )
                workingAttempts = outcome.attempts
                events += outcome.events
                if (outcome.allowed) {
                    actions += RouterAction.SendToNode(
                        targetNodeId = targetNodeId,
                        message = forwardMsg,
                        attemptKey = outcome.record.key,
                        attemptNumber = outcome.record.attemptNumber
                    )
                }
            }
        }

        return RoutingResult(
            state = state.copy(
                heldAlerts = state.heldAlerts + (sosId to newAlert),
                upstreamRoutesBySos = updatedUpstream,
                completedForwardedNodesBySos = updatedCompleted,
                transferAttempts = workingAttempts
            ),
            actions = actions,
            diagnosticEvents = events
        )
    }

    private fun handleIncomingUpdate(
        state: MeshRoutingState,
        fromNodeId: String,
        message: DhootaMessage,
        connectedNodeIds: Set<String>,
        nowMs: Long
    ): RoutingResult {
        val sosId = message.sosId
        if (state.ownSos?.sosId == sosId || message.senderId == state.localNodeId) {
            return RoutingResult(state, emptyList())
        }
        if (sosId in state.cancelledSosIds) {
            return RoutingResult(state, emptyList())
        }

        val existing = state.heldAlerts[sosId]
        if (existing == null) {
            // Unknown, non-cancelled UPDATE is treated as a brand new SOS!
            return handleIncomingSosOrNewUpdate(
                state = state,
                fromNodeId = fromNodeId,
                message = message.copy(type = MessageType.SOS),
                connectedNodeIds = connectedNodeIds,
                nowMs = nowMs
            )
        }

        // Ignore stale or duplicate UPDATE timestamps / monotonic sequences
        if (message.v >= SECURITY_PROTOCOL_VERSION && existing.wireEnvelope != null && message.eventSeq <= existing.eventSeq) {
            return RoutingResult(state, emptyList())
        }
        if (message.sentMs <= existing.sentMs && message.eventSeq <= existing.eventSeq) {
            return RoutingResult(state, emptyList())
        }

        val updatedUpstream = state.upstreamRoutesBySos.toMutableMap()
        updatedUpstream[sosId] = updatedUpstream[sosId].orEmpty() + fromNodeId

        val updatedAlert = existing.copy(
            victimName = message.name.ifBlank { existing.victimName },
            lat = message.lat ?: existing.lat,
            lon = message.lon ?: existing.lon,
            accM = message.accM ?: existing.accM,
            fixTimeMs = message.fixTimeMs ?: existing.fixTimeMs,
            live = message.live,
            sentMs = message.sentMs,
            eventSeq = maxOf(existing.eventSeq, message.eventSeq),
            messageId = message.messageId ?: existing.messageId,
            wireEnvelope = if (message.v >= SECURITY_PROTOCOL_VERSION) message else existing.wireEnvelope
        )

        val actions = mutableListOf<RouterAction>()
        val events = mutableListOf<TransportDiagnosticEvent>()
        var workingAttempts = state.transferAttempts

        val nextHops = message.hops + 1
        if (nextHops <= MAX_RELAY_HOPS) {
            val relayUpdate = message.copy(hops = nextHops)
            for (targetNodeId in connectedNodeIds) {
                if (targetNodeId == state.localNodeId) continue
                if (targetNodeId == fromNodeId || targetNodeId == existing.originNodeId) continue
                val outcome = TransportAttemptStateMachine.reservePendingAttempt(
                    attempts = workingAttempts,
                    message = relayUpdate,
                    targetNodeId = targetNodeId,
                    nowMs = nowMs
                )
                workingAttempts = outcome.attempts
                events += outcome.events
                if (outcome.allowed) {
                    actions += RouterAction.SendToNode(
                        targetNodeId = targetNodeId,
                        message = relayUpdate,
                        attemptKey = outcome.record.key,
                        attemptNumber = outcome.record.attemptNumber
                    )
                }
            }
        }

        return RoutingResult(
            state = state.copy(
                heldAlerts = state.heldAlerts + (sosId to updatedAlert),
                upstreamRoutesBySos = updatedUpstream,
                transferAttempts = workingAttempts
            ),
            actions = actions,
            diagnosticEvents = events
        )
    }

    private fun handleIncomingCancel(
        state: MeshRoutingState,
        fromNodeId: String,
        message: DhootaMessage,
        connectedNodeIds: Set<String>,
        nowMs: Long
    ): RoutingResult {
        val sosId = message.sosId
        if (state.ownSos?.sosId == sosId || message.senderId == state.localNodeId) {
            return RoutingResult(state, emptyList())
        }
        if (sosId in state.cancelledSosIds) {
            return RoutingResult(state, emptyList())
        }

        val actions = mutableListOf<RouterAction>()
        val events = mutableListOf<TransportDiagnosticEvent>()
        var workingAttempts = state.transferAttempts

        if (sosId in state.heldAlerts) {
            actions += RouterAction.StopAlarmAndCancelNotification(sosId)
            actions += RouterAction.CloseAlertScreen(sosId)
        }

        var updatedPendingCancels = state.pendingCancelEnvelopesBySos
        val nextHops = message.hops + 1
        if (nextHops <= MAX_RELAY_HOPS) {
            val relayCancel = message.copy(hops = nextHops)
            updatedPendingCancels = updatedPendingCancels + (sosId to relayCancel)
            for (targetNodeId in connectedNodeIds) {
                if (targetNodeId == state.localNodeId) continue
                if (targetNodeId == fromNodeId || targetNodeId == message.senderId) continue
                val outcome = TransportAttemptStateMachine.reservePendingAttempt(
                    attempts = workingAttempts,
                    message = relayCancel,
                    targetNodeId = targetNodeId,
                    nowMs = nowMs
                )
                workingAttempts = outcome.attempts
                events += outcome.events
                if (outcome.allowed) {
                    actions += RouterAction.SendToNode(
                        targetNodeId = targetNodeId,
                        message = relayCancel,
                        attemptKey = outcome.record.key,
                        attemptNumber = outcome.record.attemptNumber
                    )
                }
            }
        }

        return RoutingResult(
            state = state.copy(
                heldAlerts = state.heldAlerts - sosId,
                cancelledSosIds = state.cancelledSosIds + sosId,
                transferAttempts = workingAttempts,
                pendingCancelEnvelopesBySos = updatedPendingCancels
            ),
            actions = actions,
            diagnosticEvents = events
        )
    }

    private fun handleIncomingReturnFeedback(
        state: MeshRoutingState,
        fromNodeId: String,
        message: DhootaMessage,
        connectedNodeIds: Set<String>,
        nowMs: Long
    ): RoutingResult {
        val key = FeedbackKey(message.type, message.sosId, message.senderId)
        if (key in state.seenFeedback) {
            return RoutingResult(state, emptyList())
        }
        val updatedSeen = state.seenFeedback + key

        // If this phone is the victim who originated the SOS, update live status!
        val own = state.ownSos
        if (own != null && own.sosId == message.sosId && own.phase == SosPhase.ACTIVE) {
            val updatedOwn = when (message.type) {
                MessageType.RECEIPT -> own.copy(
                    receiptSenderIds = own.receiptSenderIds + message.senderId
                )
                MessageType.GOING -> own.copy(
                    receiptSenderIds = own.receiptSenderIds + message.senderId,
                    goingHelpers = own.goingHelpers + (message.senderId to message.name.ifBlank { "Nearby Helper" })
                )
                else -> own
            }
            return RoutingResult(
                state = state.copy(ownSos = updatedOwn, seenFeedback = updatedSeen),
                actions = emptyList()
            )
        }

        // Otherwise, route RECEIPT/GOING back upstream toward the victim (max 3 hops)
        val actions = mutableListOf<RouterAction>()
        val events = mutableListOf<TransportDiagnosticEvent>()
        var workingAttempts = state.transferAttempts
        val nextHops = message.hops + 1
        if (nextHops <= MAX_RELAY_HOPS) {
            val upstreamNodes = state.upstreamRoutesBySos[message.sosId].orEmpty()
            val relayFeedback = message.copy(hops = nextHops)
            for (upstreamNodeId in upstreamNodes) {
                if (upstreamNodeId == fromNodeId || upstreamNodeId == state.localNodeId) continue
                if (upstreamNodeId !in connectedNodeIds) continue
                val outcome = TransportAttemptStateMachine.reservePendingAttempt(
                    attempts = workingAttempts,
                    message = relayFeedback,
                    targetNodeId = upstreamNodeId,
                    nowMs = nowMs
                )
                workingAttempts = outcome.attempts
                events += outcome.events
                if (outcome.allowed) {
                    actions += RouterAction.SendToNode(
                        targetNodeId = upstreamNodeId,
                        message = relayFeedback,
                        attemptKey = outcome.record.key,
                        attemptNumber = outcome.record.attemptNumber
                    )
                }
            }
        }

        return RoutingResult(
            state = state.copy(
                seenFeedback = updatedSeen,
                transferAttempts = workingAttempts
            ),
            actions = actions,
            diagnosticEvents = events
        )
    }

    fun startOwnSosBroadcast(
        state: MeshRoutingState,
        sosId: String,
        fix: LocationFix?,
        connectedNodeIds: Set<String>,
        nowMs: Long,
        preparedMessage: DhootaMessage? = null
    ): RoutingResult {
        val targets = connectedNodeIds.filter { it != state.localNodeId }.toSet()
        val msg = preparedMessage ?: DhootaMessage(
            type = MessageType.SOS,
            sosId = sosId,
            senderId = state.localNodeId,
            name = state.localDisplayName,
            lat = fix?.lat,
            lon = fix?.lon,
            accM = fix?.accM,
            fixTimeMs = fix?.fixTimeMs,
            live = fix?.live ?: false,
            sentMs = nowMs,
            hops = 0
        )

        val actions = mutableListOf<RouterAction>()
        val events = mutableListOf<TransportDiagnosticEvent>()
        var workingAttempts = state.transferAttempts

        for (target in targets) {
            val outcome = TransportAttemptStateMachine.reservePendingAttempt(
                attempts = workingAttempts,
                message = msg,
                targetNodeId = target,
                nowMs = nowMs
            )
            workingAttempts = outcome.attempts
            events += outcome.events
            if (outcome.allowed) {
                actions += RouterAction.SendToNode(
                    targetNodeId = target,
                    message = msg,
                    attemptKey = outcome.record.key,
                    attemptNumber = outcome.record.attemptNumber
                )
            }
        }

        val existing = state.ownSos?.takeIf { it.sosId == sosId }
        val baseOwn = ActiveSosState(
            sosId = sosId,
            phase = SosPhase.ACTIVE,
            countdownSeconds = 0,
            locationChecked = true,
            locationFix = fix,
            sentMs = msg.sentMs,
            pendingNodeIds = existing?.pendingNodeIds.orEmpty(),
            transportCompletedNodeIds = existing?.transportCompletedNodeIds.orEmpty(),
            retryEligibleNodeIds = existing?.retryEligibleNodeIds.orEmpty(),
            receiptSenderIds = existing?.receiptSenderIds.orEmpty(),
            goingHelpers = existing?.goingHelpers.orEmpty(),
            eventSeq = msg.eventSeq,
            signedWireEnvelope = preparedMessage
        )
        val syncedOwn = syncOwnSosTransferSets(baseOwn, workingAttempts)
        return RoutingResult(
            state = state.copy(
                ownSos = syncedOwn,
                transferAttempts = workingAttempts
            ),
            actions = actions,
            diagnosticEvents = events
        )
    }

    fun sendOwnSosUpdate(
        state: MeshRoutingState,
        fix: LocationFix,
        connectedNodeIds: Set<String>,
        nowMs: Long,
        preparedMessage: DhootaMessage? = null
    ): RoutingResult {
        val own = state.ownSos ?: return RoutingResult(state, emptyList())
        if (own.phase != SosPhase.ACTIVE) return RoutingResult(state, emptyList())
        val targets = connectedNodeIds.filter { it != state.localNodeId }.toSet()
        val msg = preparedMessage ?: DhootaMessage(
            type = MessageType.UPDATE,
            sosId = own.sosId,
            senderId = state.localNodeId,
            name = state.localDisplayName,
            lat = fix.lat,
            lon = fix.lon,
            accM = fix.accM,
            fixTimeMs = fix.fixTimeMs,
            live = fix.live,
            sentMs = nowMs,
            hops = 0
        )

        val actions = mutableListOf<RouterAction>()
        val events = mutableListOf<TransportDiagnosticEvent>()
        var workingAttempts = state.transferAttempts

        for (target in targets) {
            val outcome = TransportAttemptStateMachine.reservePendingAttempt(
                attempts = workingAttempts,
                message = msg,
                targetNodeId = target,
                nowMs = nowMs
            )
            workingAttempts = outcome.attempts
            events += outcome.events
            if (outcome.allowed) {
                actions += RouterAction.SendToNode(
                    targetNodeId = target,
                    message = msg,
                    attemptKey = outcome.record.key,
                    attemptNumber = outcome.record.attemptNumber
                )
            }
        }

        val updatedOwn = syncOwnSosTransferSets(
            own.copy(
                locationChecked = true,
                locationFix = fix,
                eventSeq = maxOf(own.eventSeq, msg.eventSeq),
                signedWireEnvelope = preparedMessage ?: own.signedWireEnvelope
            ),
            workingAttempts
        )
        return RoutingResult(
            state = state.copy(
                ownSos = updatedOwn,
                transferAttempts = workingAttempts
            ),
            actions = actions,
            diagnosticEvents = events
        )
    }

    fun cancelOwnSos(
        state: MeshRoutingState,
        connectedNodeIds: Set<String>,
        nowMs: Long,
        preparedMessage: DhootaMessage? = null
    ): RoutingResult {
        val own = state.ownSos ?: return RoutingResult(state, emptyList())
        val targets = connectedNodeIds.filter { it != state.localNodeId }.toSet()
        val actions = mutableListOf<RouterAction>()
        val events = mutableListOf<TransportDiagnosticEvent>()
        var workingAttempts = state.transferAttempts
        var updatedCancels = state.pendingCancelEnvelopesBySos

        if (own.phase == SosPhase.ACTIVE) {
            val msg = preparedMessage ?: DhootaMessage(
                type = MessageType.CANCEL,
                sosId = own.sosId,
                senderId = state.localNodeId,
                name = state.localDisplayName,
                sentMs = nowMs,
                hops = 0
            )
            updatedCancels = updatedCancels + (own.sosId to msg)
            for (target in targets) {
                val outcome = TransportAttemptStateMachine.reservePendingAttempt(
                    attempts = workingAttempts,
                    message = msg,
                    targetNodeId = target,
                    nowMs = nowMs
                )
                workingAttempts = outcome.attempts
                events += outcome.events
                if (outcome.allowed) {
                    actions += RouterAction.SendToNode(
                        targetNodeId = target,
                        message = msg,
                        attemptKey = outcome.record.key,
                        attemptNumber = outcome.record.attemptNumber
                    )
                }
            }
        }

        return RoutingResult(
            state = state.copy(
                ownSos = null,
                cancelledSosIds = state.cancelledSosIds + own.sosId,
                transferAttempts = workingAttempts,
                pendingCancelEnvelopesBySos = updatedCancels
            ),
            actions = actions,
            diagnosticEvents = events
        )
    }

    fun markCarrierGoing(
        state: MeshRoutingState,
        sosId: String,
        connectedNodeIds: Set<String>,
        nowMs: Long
    ): RoutingResult {
        val alert = state.heldAlerts[sosId] ?: return RoutingResult(state, emptyList())
        val updatedAlert = alert.copy(carrierResponded = true, dismissedByCarrier = false)
        val actions = mutableListOf<RouterAction>(
            RouterAction.StopAlarmAndCancelNotification(sosId)
        )
        val events = mutableListOf<TransportDiagnosticEvent>()
        var workingAttempts = state.transferAttempts

        if (!alert.isDebugPreview) {
            val goingMsg = DhootaMessage(
                type = MessageType.GOING,
                sosId = sosId,
                senderId = state.localNodeId,
                name = state.localDisplayName,
                sentMs = nowMs,
                hops = 0
            )
            val targets = state.upstreamRoutesBySos[sosId]
                .orEmpty()
                .filter { it in connectedNodeIds && it != state.localNodeId }
                .ifEmpty { connectedNodeIds.filter { it != state.localNodeId } }
            for (target in targets) {
                val outcome = TransportAttemptStateMachine.reservePendingAttempt(
                    attempts = workingAttempts,
                    message = goingMsg,
                    targetNodeId = target,
                    nowMs = nowMs
                )
                workingAttempts = outcome.attempts
                events += outcome.events
                if (outcome.allowed) {
                    actions += RouterAction.SendToNode(
                        targetNodeId = target,
                        message = goingMsg,
                        attemptKey = outcome.record.key,
                        attemptNumber = outcome.record.attemptNumber
                    )
                }
            }
        }
        return RoutingResult(
            state = state.copy(
                heldAlerts = state.heldAlerts + (sosId to updatedAlert),
                transferAttempts = workingAttempts
            ),
            actions = actions,
            diagnosticEvents = events
        )
    }

    fun dismissCarrierAlert(
        state: MeshRoutingState,
        sosId: String
    ): RoutingResult {
        val alert = state.heldAlerts[sosId] ?: return RoutingResult(state, emptyList())
        // Keep stored & relaying silently in "Alerts held"
        val updatedAlert = alert.copy(dismissedByCarrier = true)
        return RoutingResult(
            state = state.copy(heldAlerts = state.heldAlerts + (sosId to updatedAlert)),
            actions = listOf(
                RouterAction.StopAlarmAndCancelNotification(sosId),
                RouterAction.CloseAlertScreen(sosId)
            )
        )
    }

    private fun isAttemptStillRelevant(
        state: MeshRoutingState,
        record: TransferAttemptRecord
    ): Boolean {
        val sosId = record.key.sosId
        return when (record.key.messageType) {
            MessageType.CANCEL -> true
            MessageType.SOS, MessageType.UPDATE -> {
                if (sosId in state.cancelledSosIds) return false
                val isActiveOwn = state.ownSos?.sosId == sosId && state.ownSos.phase == SosPhase.ACTIVE
                val heldAlert = state.heldAlerts[sosId]
                val isFreshHeld = heldAlert != null &&
                    heldAlert.freshnessState == com.example.routing.LifecycleFreshnessState.FRESH_CONFIRMED.name &&
                    (heldAlert.expiresAtMs == null || System.currentTimeMillis() < heldAlert.expiresAtMs)
                isActiveOwn || isFreshHeld
            }
            MessageType.RECEIPT, MessageType.CUSTODY_ACK, MessageType.GOING -> sosId !in state.cancelledSosIds
            MessageType.IDENTITY_HANDSHAKE -> false
        }
    }

    private fun syncOwnSosTransferSets(
        ownSos: ActiveSosState?,
        attempts: Map<TransferMessageKey, TransferAttemptRecord>
    ): ActiveSosState? {
        if (ownSos == null || ownSos.phase != SosPhase.ACTIVE) return ownSos
        val relevant = attempts.values.filter {
            it.key.sosId == ownSos.sosId &&
                (it.key.messageType == MessageType.SOS || it.key.messageType == MessageType.UPDATE)
        }
        val completed = relevant.filter { it.isCompleted }.map { it.key.targetNodeId }.toSet()
        val pending = relevant.filter { it.isInFlight }.map { it.key.targetNodeId }.toSet()
        val retryEligible = relevant
            .filter { it.isRetryEligible }
            .map { it.key.targetNodeId }
            .toSet() - completed - pending

        return ownSos.copy(
            pendingNodeIds = pending,
            transportCompletedNodeIds = completed,
            retryEligibleNodeIds = retryEligible
        )
    }
}
