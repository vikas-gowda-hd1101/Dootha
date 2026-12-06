package com.example.persistence

import androidx.room.withTransaction
import com.example.core.ActiveSosState
import com.example.core.DhootaMessage
import com.example.core.DhootaProtocol
import com.example.core.EmergencyOriginType
import com.example.core.FeedbackKey
import com.example.core.HeldAlert
import com.example.core.LocationFix
import com.example.core.MAX_RELAY_HOPS
import com.example.core.MessageType
import com.example.core.SECURITY_PROTOCOL_VERSION
import com.example.core.SosPhase
import com.example.core.TransferAttemptRecord
import com.example.core.TransferMessageKey
import com.example.core.TransferState
import com.example.core.TransportRetryPolicy
import com.example.routing.ClockConfidenceEvaluator
import com.example.routing.LifecycleFreshnessState
import com.example.security.DeviceIdentityManager
import com.example.security.DhootaMessageSigner
import com.example.security.DhootaPayloadEncryptor
import com.example.security.PayloadDecryptionResult
import com.example.security.SignatureVerificationResult

sealed interface OwnSosPersistResult {
    data class Success(val messageKey: String) : OwnSosPersistResult
    data class Failed(val errorMessage: String, val keyInvalidated: Boolean) : OwnSosPersistResult
}

sealed interface IncomingAdmissionResult {
    data class AdmittedNew(
        val messageKey: String,
        val heldAlert: HeldAlert,
        val custodyAckMessage: DhootaMessage,
        val forwardTargets: List<String>
    ) : IncomingAdmissionResult

    data class AdmittedUpdate(
        val messageKey: String,
        val custodyAckMessage: DhootaMessage,
        val forwardTargets: List<String>
    ) : IncomingAdmissionResult

    data class DuplicateReAck(
        val messageKey: String,
        val custodyAckMessage: DhootaMessage
    ) : IncomingAdmissionResult

    data class IntegrityConflict(val messageKey: String) : IncomingAdmissionResult
    data object RejectedCancelled : IncomingAdmissionResult
    data class PersistenceFailed(val errorMessage: String, val keyInvalidated: Boolean) : IncomingAdmissionResult
}

sealed interface CustodyAckProcessResult {
    data class Confirmed(
        val sosId: String,
        val transferKey: String,
        val fromNodeId: String
    ) : CustodyAckProcessResult

    data class Rejected(val reason: String) : CustodyAckProcessResult
}

data class PendingOutboundCustodyAck(
    val targetNodeId: String,
    val message: DhootaMessage
)

data class RecoveredPersistenceSnapshot(
    val ownSos: ActiveSosState?,
    val heldAlerts: Map<String, HeldAlert>,
    val cancelledSosIds: Set<String>,
    val upstreamRoutesBySos: Map<String, Set<String>>,
    val completedForwardedNodesBySos: Map<String, Set<String>>,
    val custodyConfirmedNodesBySos: Map<String, Set<String>>,
    val seenFeedback: Set<FeedbackKey>,
    val recoveredAttempts: Map<TransferMessageKey, TransferAttemptRecord>,
    val pendingOutboundCustodyAcks: List<PendingOutboundCustodyAck>,
    val pendingOutboxCount: Int,
    val pendingCustodyAckCount: Int,
    val storageError: String?
)

data class RetentionCleanupReport(
    val deletedExpiredMessages: Int,
    val prunedOverflowMessages: Int,
    val prunedTombstones: Int,
    val prunedCompletedAttempts: Int,
    val protectedPendingCount: Int
)

/**
 * Transactional Room persistence coordinator for DHOOTA M2.
 *
 * Guarantees:
 * - Sensitive emergency payloads are encrypted with AES-GCM (fresh random IV per record)
 *   and validated against maxEncryptedPayloadBytes before writing to SQLite.
 * - Incoming SOS/UPDATE admission runs inside a single Room transaction (`withTransaction`).
 * - Outbound CUSTODY_ACK messages are emitted ONLY AFTER the Room transaction commits.
 * - Duplicate message keys with matching SHA-256 hash do NOT create duplicate incidents,
 *   but DO re-emit a durable CUSTODY_ACK.
 * - Conflicting payload hashes for an existing message key are rejected and recorded as
 *   INTEGRITY_CONFLICT without overwriting the original stored message.
 * - Key invalidation / decryption errors NEVER wipe or overwrite encrypted records.
 */
class DhootaPersistenceCoordinator(
    val database: DhootaDatabase,
    private val cipher: PayloadCipher,
    val retentionPolicy: LocalRetentionPolicy = LocalRetentionPolicy()
) {
    private val messageDao = database.messageDao()
    private val outboxDao = database.outboxDao()
    private val inboxDao = database.inboxDao()
    private val custodyAckDao = database.custodyAckDao()
    private val transferAttemptDao = database.transferAttemptDao()
    private val routingStateDao = database.routingStateDao()

    suspend fun persistOwnSosTransactionally(
        message: DhootaMessage,
        connectedTargets: Set<String>,
        nowMs: Long = System.currentTimeMillis()
    ): OwnSosPersistResult {
        val messageKey = CanonicalMessageKey.forMessage(message)
        val integrityHash = PayloadIntegrity.computeIntegrityHash(message)
        val encrypted = try {
            encryptAndValidatePayload(message)
        } catch (e: LocalEncryptionException) {
            return OwnSosPersistResult.Failed(e.message ?: "Local encryption error", e.keyInvalidated)
        } catch (t: Throwable) {
            return OwnSosPersistResult.Failed(t.message ?: "Local payload serialization error", false)
        }

        return try {
            database.withTransaction {
                messageDao.upsert(
                    MessageEntity(
                        messageKey = messageKey,
                        sosId = message.sosId,
                        messageType = message.type.name,
                        originNodeId = message.senderId,
                        immediateSenderNodeId = null,
                        createdAtMs = message.sentMs,
                        expiresAtMs = nowMs + retentionPolicy.messageRetentionMs,
                        hopCount = message.hops,
                        maxHopCount = MAX_RELAY_HOPS,
                        encryptedPayloadBlob = encrypted.ciphertext,
                        payloadIv = encrypted.iv,
                        payloadIntegrityHash = integrityHash,
                        receivedAtMs = nowMs,
                        lifecycleState = MessageLifecycleStates.ACTIVE_OWN,
                        isOwnMessage = true
                    )
                )
                for (target in connectedTargets) {
                    if (target == message.senderId) continue
                    val key = TransferMessageKey.from(message, target)
                    val existingOutbox = outboxDao.getByKey(key.keyString)
                    if (existingOutbox == null) {
                        outboxDao.upsert(
                            OutboxEntity(
                                transferKey = key.keyString,
                                messageKey = messageKey,
                                sosId = message.sosId,
                                messageType = message.type.name,
                                senderId = message.senderId,
                                sentMs = message.sentMs,
                                targetNodeId = target,
                                transferState = OutboxDeliveryStates.PENDING,
                                attemptCount = 1,
                                nextRetryAtMs = 0L,
                                lastAttemptAtMs = nowMs,
                                lastFailureReason = null,
                                createdAtMs = nowMs,
                                custodyConfirmedAtMs = null,
                                lastReconciledAtMs = nowMs
                            )
                        )
                    }
                }
            }
            OwnSosPersistResult.Success(messageKey)
        } catch (e: LocalEncryptionException) {
            OwnSosPersistResult.Failed(e.message ?: "Local encryption error", e.keyInvalidated)
        } catch (t: Throwable) {
            OwnSosPersistResult.Failed(t.message ?: "Local database save failed", false)
        }
    }

    suspend fun admitIncomingMessageTransactionally(
        fromNodeId: String,
        localNodeId: String,
        message: DhootaMessage,
        connectedTargets: Set<String>,
        nowMs: Long = System.currentTimeMillis(),
        simulateTransactionFailure: Boolean = false
    ): IncomingAdmissionResult {
        if (message.type != MessageType.SOS && message.type != MessageType.UPDATE) {
            return IncomingAdmissionResult.PersistenceFailed("Unsupported incoming message type for admission", false)
        }
        val sosId = message.sosId
        val incomingKey = CanonicalMessageKey.forMessage(message)
        val incomingHash = PayloadIntegrity.computeIntegrityHash(message)

        return try {
            val txOutcome = database.withTransaction {
                if (routingStateDao.hasCancelTombstone(sosId)) {
                    return@withTransaction TxAdmissionOutcome.Cancelled
                }

                // Check exact canonical key first for duplicate / integrity conflict
                val existingByKey = messageDao.getByKey(incomingKey)
                if (existingByKey != null) {
                    if (existingByKey.payloadIntegrityHash != incomingHash) {
                        routingStateDao.upsert(
                            RoutingStateEntity(
                                recordKey = "conflict|$incomingKey",
                                kind = RoutingStateKinds.INTEGRITY_CONFLICT,
                                sosId = sosId,
                                nodeId = fromNodeId,
                                detail = "expected=${existingByKey.payloadIntegrityHash.take(12)} incoming=${incomingHash.take(12)}",
                                createdAtMs = nowMs,
                                expiresAtMs = nowMs + retentionPolicy.tombstoneRetentionMs
                            )
                        )
                        inboxDao.upsert(
                            InboxEntity(
                                messageKey = incomingKey,
                                sosId = sosId,
                                immediateSenderNodeId = fromNodeId,
                                persistedAtMs = nowMs,
                                admissionState = InboxAdmissionStates.INTEGRITY_CONFLICT,
                                alertPresented = false,
                                ackState = InboxAckStates.PENDING_ACK
                            )
                        )
                        return@withTransaction TxAdmissionOutcome.IntegrityConflict
                    }

                    // Exact duplicate with matching hash: do NOT create second incident, DO queue re-ACK
                    val ackMsg = DhootaProtocol.createCustodyAck(
                        acknowledgedMessageKey = incomingKey,
                        sosId = sosId,
                        originalSenderNodeId = message.senderId,
                        acknowledgingNodeId = localNodeId,
                        nowMs = nowMs
                    )
                    custodyAckDao.upsert(
                        CustodyAckEntity(
                            ackId = ackMsg.ackId!!,
                            acknowledgedMessageKey = incomingKey,
                            sosId = sosId,
                            originalSenderNodeId = message.senderId,
                            acknowledgingNodeId = localNodeId,
                            direction = CustodyAckDirections.OUTBOUND_TO_PEER,
                            targetNodeId = fromNodeId,
                            createdAtMs = nowMs,
                            deliveryState = CustodyAckDeliveryStates.PENDING,
                            retryAtMs = 0L,
                            attemptCount = 1
                        )
                    )
                    inboxDao.upsert(
                        InboxEntity(
                            messageKey = incomingKey,
                            sosId = sosId,
                            immediateSenderNodeId = fromNodeId,
                            persistedAtMs = nowMs,
                            admissionState = InboxAdmissionStates.DUPLICATE_REACKED,
                            alertPresented = true,
                            ackState = InboxAckStates.ACK_QUEUED
                        )
                    )
                    return@withTransaction TxAdmissionOutcome.DuplicateReAck(ackMsg)
                }

                // Encrypt sensitive payload BEFORE writing to Room
                val encrypted = encryptAndValidatePayload(message)

                val existingForSos = messageDao.getBySosId(sosId)
                val isUpdateForExistingSos = message.type == MessageType.UPDATE && existingForSos.isNotEmpty()
                val canonicalStoreMsg = if (message.type == MessageType.UPDATE && existingForSos.isEmpty()) {
                    // Unknown non-cancelled UPDATE is admitted as a new emergency!
                    message
                } else {
                    message
                }

                messageDao.insertStrict(
                    MessageEntity(
                        messageKey = incomingKey,
                        sosId = sosId,
                        messageType = canonicalStoreMsg.type.name,
                        originNodeId = canonicalStoreMsg.senderId,
                        immediateSenderNodeId = fromNodeId,
                        createdAtMs = canonicalStoreMsg.sentMs,
                        expiresAtMs = nowMs + retentionPolicy.messageRetentionMs,
                        hopCount = canonicalStoreMsg.hops,
                        maxHopCount = MAX_RELAY_HOPS,
                        encryptedPayloadBlob = encrypted.ciphertext,
                        payloadIv = encrypted.iv,
                        payloadIntegrityHash = incomingHash,
                        receivedAtMs = nowMs,
                        lifecycleState = MessageLifecycleStates.ACTIVE_INCOMING,
                        isOwnMessage = false
                    )
                )

                inboxDao.upsert(
                    InboxEntity(
                        messageKey = incomingKey,
                        sosId = sosId,
                        immediateSenderNodeId = fromNodeId,
                        persistedAtMs = nowMs,
                        admissionState = InboxAdmissionStates.ADMITTED,
                        alertPresented = !isUpdateForExistingSos,
                        ackState = InboxAckStates.ACK_QUEUED
                    )
                )

                routingStateDao.upsert(
                    RoutingStateEntity(
                        recordKey = "upstream|$sosId|$fromNodeId",
                        kind = RoutingStateKinds.UPSTREAM_NODE,
                        sosId = sosId,
                        nodeId = fromNodeId,
                        detail = "from=$fromNodeId",
                        createdAtMs = nowMs,
                        expiresAtMs = nowMs + retentionPolicy.messageRetentionMs
                    )
                )
                routingStateDao.upsert(
                    RoutingStateEntity(
                        recordKey = "forwarded|$sosId|$fromNodeId",
                        kind = RoutingStateKinds.FORWARDED_NODE,
                        sosId = sosId,
                        nodeId = fromNodeId,
                        detail = "upstream",
                        createdAtMs = nowMs,
                        expiresAtMs = nowMs + retentionPolicy.messageRetentionMs
                    )
                )
                routingStateDao.upsert(
                    RoutingStateEntity(
                        recordKey = "forwarded|$sosId|${canonicalStoreMsg.senderId}",
                        kind = RoutingStateKinds.FORWARDED_NODE,
                        sosId = sosId,
                        nodeId = canonicalStoreMsg.senderId,
                        detail = "origin",
                        createdAtMs = nowMs,
                        expiresAtMs = nowMs + retentionPolicy.messageRetentionMs
                    )
                )

                val ackMsg = DhootaProtocol.createCustodyAck(
                    acknowledgedMessageKey = incomingKey,
                    sosId = sosId,
                    originalSenderNodeId = canonicalStoreMsg.senderId,
                    acknowledgingNodeId = localNodeId,
                    nowMs = nowMs
                )
                custodyAckDao.upsert(
                    CustodyAckEntity(
                        ackId = ackMsg.ackId!!,
                        acknowledgedMessageKey = incomingKey,
                        sosId = sosId,
                        originalSenderNodeId = canonicalStoreMsg.senderId,
                        acknowledgingNodeId = localNodeId,
                        direction = CustodyAckDirections.OUTBOUND_TO_PEER,
                        targetNodeId = fromNodeId,
                        createdAtMs = nowMs,
                        deliveryState = CustodyAckDeliveryStates.PENDING,
                        retryAtMs = 0L,
                        attemptCount = 1
                    )
                )

                // Queue forwarding outbox rows for other eligible connected peers (preserving 3-hop rule)
                val forwardTargets = mutableListOf<String>()
                val nextHops = canonicalStoreMsg.hops + 1
                if (nextHops <= MAX_RELAY_HOPS) {
                    val forwardWire = if (isUpdateForExistingSos) {
                        canonicalStoreMsg.copy(hops = nextHops)
                    } else {
                        canonicalStoreMsg.copy(type = MessageType.SOS, hops = nextHops)
                    }
                    for (target in connectedTargets) {
                        if (target == localNodeId || target == fromNodeId || target == canonicalStoreMsg.senderId) continue
                        val transferKey = TransferMessageKey.from(forwardWire, target)
                        outboxDao.upsert(
                            OutboxEntity(
                                transferKey = transferKey.keyString,
                                messageKey = incomingKey,
                                sosId = sosId,
                                messageType = forwardWire.type.name,
                                senderId = forwardWire.senderId,
                                sentMs = forwardWire.sentMs,
                                targetNodeId = target,
                                transferState = OutboxDeliveryStates.PENDING,
                                attemptCount = 1,
                                nextRetryAtMs = 0L,
                                lastAttemptAtMs = nowMs,
                                lastFailureReason = null,
                                createdAtMs = nowMs,
                                custodyConfirmedAtMs = null,
                                lastReconciledAtMs = nowMs
                            )
                        )
                        forwardTargets += target
                    }
                }

                if (simulateTransactionFailure) {
                    throw IllegalStateException("Simulated Room transaction failure before commit")
                }

                if (isUpdateForExistingSos) {
                    TxAdmissionOutcome.AdmittedUpdate(ackMsg, forwardTargets)
                } else {
                    val alert = HeldAlert(
                        sosId = sosId,
                        originNodeId = canonicalStoreMsg.senderId,
                        victimName = canonicalStoreMsg.name.ifBlank { "Nearby Person" },
                        lat = canonicalStoreMsg.lat,
                        lon = canonicalStoreMsg.lon,
                        accM = canonicalStoreMsg.accM,
                        fixTimeMs = canonicalStoreMsg.fixTimeMs,
                        live = canonicalStoreMsg.live,
                        sentMs = canonicalStoreMsg.sentMs,
                        receivedAtMs = nowMs,
                        hops = canonicalStoreMsg.hops,
                        messageKey = incomingKey,
                        persistedLocally = true,
                        custodyAckSent = true,
                        queuedForwardTargets = forwardTargets.size
                    )
                    TxAdmissionOutcome.AdmittedNew(alert, ackMsg, forwardTargets)
                }
            }

            // ONLY reached AFTER Room transaction committed!
            when (txOutcome) {
                TxAdmissionOutcome.Cancelled -> IncomingAdmissionResult.RejectedCancelled
                TxAdmissionOutcome.IntegrityConflict -> IncomingAdmissionResult.IntegrityConflict(incomingKey)
                is TxAdmissionOutcome.DuplicateReAck -> IncomingAdmissionResult.DuplicateReAck(
                    messageKey = incomingKey,
                    custodyAckMessage = txOutcome.ackMessage
                )
                is TxAdmissionOutcome.AdmittedUpdate -> IncomingAdmissionResult.AdmittedUpdate(
                    messageKey = incomingKey,
                    custodyAckMessage = txOutcome.ackMessage,
                    forwardTargets = txOutcome.forwardTargets
                )
                is TxAdmissionOutcome.AdmittedNew -> IncomingAdmissionResult.AdmittedNew(
                    messageKey = incomingKey,
                    heldAlert = txOutcome.heldAlert,
                    custodyAckMessage = txOutcome.ackMessage,
                    forwardTargets = txOutcome.forwardTargets
                )
            }
        } catch (e: LocalEncryptionException) {
            IncomingAdmissionResult.PersistenceFailed(e.message ?: "Local encryption failure", e.keyInvalidated)
        } catch (t: Throwable) {
            IncomingAdmissionResult.PersistenceFailed(t.message ?: "Local persistence failed", false)
        }
    }

    suspend fun persistCancelTransactionally(
        sosId: String,
        originNodeId: String,
        cancelMessage: DhootaMessage?,
        relayTargets: Set<String>,
        nowMs: Long = System.currentTimeMillis()
    ) {
        runCatching {
            database.withTransaction {
                routingStateDao.upsert(
                    RoutingStateEntity(
                        recordKey = "cancel|$sosId",
                        kind = RoutingStateKinds.CANCEL_TOMBSTONE,
                        sosId = sosId,
                        nodeId = originNodeId,
                        detail = "cancelled",
                        createdAtMs = nowMs,
                        expiresAtMs = nowMs + retentionPolicy.tombstoneRetentionMs
                    )
                )
                messageDao.updateLifecycleBySosId(sosId, MessageLifecycleStates.CANCELLED)

                if (cancelMessage != null) {
                    val cancelKey = CanonicalMessageKey.forMessage(cancelMessage)
                    for (target in relayTargets) {
                        if (target == originNodeId) continue
                        val transferKey = TransferMessageKey.from(cancelMessage, target)
                        outboxDao.upsert(
                            OutboxEntity(
                                transferKey = transferKey.keyString,
                                messageKey = cancelKey,
                                sosId = sosId,
                                messageType = MessageType.CANCEL.name,
                                senderId = cancelMessage.senderId,
                                sentMs = cancelMessage.sentMs,
                                targetNodeId = target,
                                transferState = OutboxDeliveryStates.PENDING,
                                attemptCount = 1,
                                nextRetryAtMs = 0L,
                                lastAttemptAtMs = nowMs,
                                lastFailureReason = null,
                                createdAtMs = nowMs,
                                custodyConfirmedAtMs = null,
                                lastReconciledAtMs = nowMs
                            )
                        )
                    }
                }
            }
        }
    }

    suspend fun markAlertLifecycle(sosId: String, lifecycleState: String) {
        runCatching {
            messageDao.updateLifecycleBySosId(sosId, lifecycleState)
        }
    }

    suspend fun recordSeenFeedback(feedbackKey: FeedbackKey, nowMs: Long = System.currentTimeMillis()) {
        runCatching {
            routingStateDao.upsert(
                RoutingStateEntity(
                    recordKey = "fb|${feedbackKey.type.name}|${feedbackKey.sosId}|${feedbackKey.senderId}",
                    kind = RoutingStateKinds.SEEN_FEEDBACK,
                    sosId = feedbackKey.sosId,
                    nodeId = feedbackKey.senderId,
                    detail = feedbackKey.type.name,
                    createdAtMs = nowMs,
                    expiresAtMs = nowMs + retentionPolicy.messageRetentionMs
                )
            )
        }
    }

    suspend fun processIncomingCustodyAckTransactionally(
        fromNodeId: String,
        ackMessage: DhootaMessage,
        nowMs: Long = System.currentTimeMillis()
    ): CustodyAckProcessResult {
        if (ackMessage.type != MessageType.CUSTODY_ACK) {
            return CustodyAckProcessResult.Rejected("NOT_CUSTODY_ACK")
        }
        val ackMsgKey = ackMessage.ackMessageKey
            ?: return CustodyAckProcessResult.Rejected("MISSING_ACK_MESSAGE_KEY")
        val ackId = ackMessage.ackId
            ?: return CustodyAckProcessResult.Rejected("MISSING_ACK_ID")
        if (ackMessage.senderId != fromNodeId) {
            return CustodyAckProcessResult.Rejected("SENDER_NODE_MISMATCH")
        }

        return try {
            database.withTransaction {
                val matchingOutbox = outboxDao.getByMessageAndTarget(ackMsgKey, fromNodeId)
                    ?: return@withTransaction CustodyAckProcessResult.Rejected("NO_MATCHING_OUTBOX_FOR_TARGET")

                custodyAckDao.upsert(
                    CustodyAckEntity(
                        ackId = "in|$ackId|$fromNodeId",
                        acknowledgedMessageKey = ackMsgKey,
                        sosId = matchingOutbox.sosId,
                        originalSenderNodeId = ackMessage.originalSenderId ?: matchingOutbox.senderId,
                        acknowledgingNodeId = fromNodeId,
                        direction = CustodyAckDirections.INBOUND_FROM_PEER,
                        targetNodeId = fromNodeId,
                        createdAtMs = nowMs,
                        deliveryState = CustodyAckDeliveryStates.RECEIVED_AND_APPLIED,
                        retryAtMs = 0L,
                        attemptCount = 1
                    )
                )

                outboxDao.markCustodyConfirmed(
                    transferKey = matchingOutbox.transferKey,
                    state = OutboxDeliveryStates.CUSTODY_CONFIRMED,
                    confirmedAtMs = nowMs
                )

                if (matchingOutbox.messageType == MessageType.SOS.name) {
                    routingStateDao.upsert(
                        RoutingStateEntity(
                            recordKey = "forwarded|${matchingOutbox.sosId}|$fromNodeId",
                            kind = RoutingStateKinds.FORWARDED_NODE,
                            sosId = matchingOutbox.sosId,
                            nodeId = fromNodeId,
                            detail = "custody_confirmed",
                            createdAtMs = nowMs,
                            expiresAtMs = nowMs + retentionPolicy.messageRetentionMs
                        )
                    )
                }

                CustodyAckProcessResult.Confirmed(
                    sosId = matchingOutbox.sosId,
                    transferKey = matchingOutbox.transferKey,
                    fromNodeId = fromNodeId
                )
            }
        } catch (t: Throwable) {
            CustodyAckProcessResult.Rejected("DB_ERROR_${t.javaClass.simpleName}")
        }
    }

    /**
     * Persists M1 TransferAttemptRecord transitions into outbox_entries, transfer_attempts,
     * and (for outbound CUSTODY_ACK messages) custody_acks + inbox_entries.
     *
     * CRITICAL M2 INVARIANT:
     * Nearby PayloadTransferUpdate.Status.SUCCESS (`TransferState.TRANSPORT_COMPLETED`)
     * transitions OutboxEntity ONLY to `TRANSPORT_COMPLETED_AWAITING_CUSTODY`, NEVER to
     * `CUSTODY_CONFIRMED`.
     */
    suspend fun syncTransferAttempt(
        record: TransferAttemptRecord,
        nowMs: Long = System.currentTimeMillis()
    ) {
        runCatching {
            database.withTransaction {
                if (record.key.messageType == MessageType.CUSTODY_ACK) {
                    val ackId = record.message.ackId
                    val ackMsgKey = record.message.ackMessageKey
                    if (ackId != null) {
                        val ackDeliveryState = when (record.state) {
                            TransferState.NOT_ATTEMPTED,
                            TransferState.PENDING -> CustodyAckDeliveryStates.PENDING
                            TransferState.TRANSPORT_IN_PROGRESS -> CustodyAckDeliveryStates.TRANSPORT_IN_PROGRESS
                            TransferState.TRANSPORT_COMPLETED -> CustodyAckDeliveryStates.TRANSPORT_COMPLETED
                            TransferState.TRANSPORT_FAILED,
                            TransferState.RETRY_ELIGIBLE -> CustodyAckDeliveryStates.RETRY_ELIGIBLE
                        }
                        val existingAck = custodyAckDao.getById(ackId)
                        if (existingAck != null) {
                            custodyAckDao.updateDeliveryState(
                                ackId = ackId,
                                state = ackDeliveryState,
                                retryAtMs = record.nextRetryEarliestMs,
                                attemptCount = record.attemptNumber
                            )
                        }
                        if (ackMsgKey != null) {
                            val inboxAckState = when (record.state) {
                                TransferState.TRANSPORT_COMPLETED -> InboxAckStates.ACK_TRANSPORT_COMPLETED
                                TransferState.TRANSPORT_FAILED,
                                TransferState.RETRY_ELIGIBLE -> InboxAckStates.ACK_FAILED_RETRY
                                else -> InboxAckStates.ACK_QUEUED
                            }
                            inboxDao.updateAckState(ackMsgKey, inboxAckState)
                        }
                    }
                } else {
                    val messageKey = CanonicalMessageKey.forParts(
                        type = record.key.messageType,
                        sosId = record.key.sosId,
                        originSenderId = record.key.senderId,
                        sentMs = record.key.sentMs
                    )
                    val existing = outboxDao.getByKey(record.key.keyString)
                    val isStaleAttemptWrite = existing != null && (
                        existing.attemptCount > record.attemptNumber ||
                            (existing.attemptCount == record.attemptNumber && existing.lastAttemptAtMs > record.updatedAtMs)
                        )
                    val isRegressingCompletedSameAttempt = existing != null &&
                        existing.attemptCount == record.attemptNumber &&
                        existing.transferState == OutboxDeliveryStates.TRANSPORT_COMPLETED_AWAITING_CUSTODY &&
                        (record.state == TransferState.PENDING || record.state == TransferState.TRANSPORT_IN_PROGRESS)

                    if (!isStaleAttemptWrite && !isRegressingCompletedSameAttempt) {
                        val nextOutboxState = when {
                            existing?.transferState == OutboxDeliveryStates.CUSTODY_CONFIRMED ->
                                OutboxDeliveryStates.CUSTODY_CONFIRMED
                            record.state == TransferState.TRANSPORT_COMPLETED ->
                                OutboxDeliveryStates.TRANSPORT_COMPLETED_AWAITING_CUSTODY
                            record.state == TransferState.TRANSPORT_IN_PROGRESS ->
                                OutboxDeliveryStates.TRANSPORT_IN_PROGRESS
                            record.state == TransferState.PENDING ->
                                OutboxDeliveryStates.PENDING
                            record.state == TransferState.TRANSPORT_FAILED ->
                                OutboxDeliveryStates.TRANSPORT_FAILED
                            record.state == TransferState.RETRY_ELIGIBLE ->
                                OutboxDeliveryStates.RETRY_ELIGIBLE
                            else -> OutboxDeliveryStates.NOT_ATTEMPTED
                        }
                        val nextRetryMs = when (nextOutboxState) {
                            OutboxDeliveryStates.TRANSPORT_COMPLETED_AWAITING_CUSTODY ->
                                nowMs + retentionPolicy.custodyAckTimeoutMs
                            OutboxDeliveryStates.CUSTODY_CONFIRMED -> 0L
                            else -> record.nextRetryEarliestMs
                        }
                        outboxDao.upsert(
                            OutboxEntity(
                                transferKey = record.key.keyString,
                                messageKey = messageKey,
                                sosId = record.key.sosId,
                                messageType = record.key.messageType.name,
                                senderId = record.key.senderId,
                                sentMs = record.key.sentMs,
                                targetNodeId = record.key.targetNodeId,
                                transferState = nextOutboxState,
                                attemptCount = record.attemptNumber,
                                nextRetryAtMs = nextRetryMs,
                                lastAttemptAtMs = record.updatedAtMs,
                                lastFailureReason = record.lastFailureReason,
                                createdAtMs = existing?.createdAtMs ?: record.createdAtMs,
                                custodyConfirmedAtMs = existing?.custodyConfirmedAtMs,
                                lastReconciledAtMs = nowMs
                            )
                        )
                    }
                }

                transferAttemptDao.insert(
                    TransferAttemptEntity(
                        transferKey = record.key.keyString,
                        messageKey = CanonicalMessageKey.forParts(
                            type = record.key.messageType,
                            sosId = record.key.sosId,
                            originSenderId = record.key.senderId,
                            sentMs = record.key.sentMs
                        ),
                        sosId = record.key.sosId,
                        messageType = record.key.messageType.name,
                        targetNodeId = record.key.targetNodeId,
                        attemptNumber = record.attemptNumber,
                        payloadId = record.payloadId,
                        endpointId = record.endpointId,
                        transferState = record.state.name,
                        failureReason = record.lastFailureReason,
                        createdAtMs = record.createdAtMs,
                        updatedAtMs = record.updatedAtMs,
                        retryEligible = record.isRetryEligible
                    )
                )
            }
        }
    }

    /**
     * Finds messages whose Nearby transport finished (`TRANSPORT_COMPLETED_AWAITING_CUSTODY`)
     * but never received a matching `CUSTODY_ACK` within [LocalRetentionPolicy.custodyAckTimeoutMs],
     * bounded by [TransportRetryPolicy.MAX_AUTO_RETRIES_PER_CONNECTION].
     */
    suspend fun collectAwaitingCustodyRetryTargets(
        connectedNodeIds: Set<String>,
        nowMs: Long = System.currentTimeMillis()
    ): List<OutboxEntity> {
        val unconfirmed = outboxDao.getUnconfirmed()
        return unconfirmed.filter { entry ->
            entry.transferState == OutboxDeliveryStates.TRANSPORT_COMPLETED_AWAITING_CUSTODY &&
                entry.targetNodeId in connectedNodeIds &&
                entry.nextRetryAtMs > 0L &&
                nowMs >= entry.nextRetryAtMs &&
                entry.attemptCount <= TransportRetryPolicy.MAX_AUTO_RETRIES_PER_CONNECTION &&
                (entry.messageType == MessageType.SOS.name || entry.messageType == MessageType.UPDATE.name)
        }
    }

    /**
     * Reconstructs durable runtime state from Room after process death / service restart.
     * - Marks abandoned PENDING / TRANSPORT_IN_PROGRESS outbox & outbound ACK entries RETRY_ELIGIBLE.
     * - Decrypts stored encrypted payloads without wiping records if key invalidation occurs.
     * - Rebuilds own active SOS, held alerts, cancellation tombstones, upstream routes,
     *   custody confirmations, and pending outbound custody ACKs.
     */
    suspend fun recoverFromDatabase(
        localNodeId: String,
        nowMs: Long = System.currentTimeMillis(),
        localIdentityManager: DeviceIdentityManager? = null
    ): RecoveredPersistenceSnapshot {
        var storageError: String? = null
        val cancelledSosIds = mutableSetOf<String>()
        val upstreamRoutes = mutableMapOf<String, MutableSet<String>>()
        val completedForwarded = mutableMapOf<String, MutableSet<String>>()
        val custodyConfirmed = mutableMapOf<String, MutableSet<String>>()
        val seenFeedback = mutableSetOf<FeedbackKey>()

        // Step 1: reconcile abandoned in-progress outbox and outbound ACK rows inside a transaction
        val (nonExpiredMessages, allOutbox, pendingOutboundAcks, allInboundAcks) = database.withTransaction {
            val unconfirmedOutbox = outboxDao.getUnconfirmed()
            for (entry in unconfirmedOutbox) {
                val isAbandoned = entry.transferState == OutboxDeliveryStates.PENDING ||
                    entry.transferState == OutboxDeliveryStates.TRANSPORT_IN_PROGRESS
                if (isAbandoned) {
                    outboxDao.upsert(
                        entry.copy(
                            transferState = OutboxDeliveryStates.RETRY_ELIGIBLE,
                            lastFailureReason = "PROCESS_RESTART_RECOVERY",
                            nextRetryAtMs = nowMs,
                            lastReconciledAtMs = nowMs
                        )
                    )
                    transferAttemptDao.insert(
                        TransferAttemptEntity(
                            transferKey = entry.transferKey,
                            messageKey = entry.messageKey,
                            sosId = entry.sosId,
                            messageType = entry.messageType,
                            targetNodeId = entry.targetNodeId,
                            attemptNumber = entry.attemptCount,
                            payloadId = null,
                            endpointId = null,
                            transferState = TransferState.RETRY_ELIGIBLE.name,
                            failureReason = "PROCESS_RESTART_RECOVERY",
                            createdAtMs = entry.createdAtMs,
                            updatedAtMs = nowMs,
                            retryEligible = true
                        )
                    )
                }
            }

            val outboundAcks = custodyAckDao.getPendingOutbound()
            for (ack in outboundAcks) {
                if (ack.deliveryState == CustodyAckDeliveryStates.PENDING ||
                    ack.deliveryState == CustodyAckDeliveryStates.TRANSPORT_IN_PROGRESS
                ) {
                    custodyAckDao.updateDeliveryState(
                        ackId = ack.ackId,
                        state = CustodyAckDeliveryStates.RETRY_ELIGIBLE,
                        retryAtMs = nowMs,
                        attemptCount = ack.attemptCount
                    )
                }
            }

            RecoveredRawTables(
                messages = messageDao.getNonExpired(nowMs),
                outbox = outboxDao.getAll(),
                pendingOutboundAcks = custodyAckDao.getPendingOutbound(),
                allAcks = custodyAckDao.getAll()
            )
        }

        // Load routing state records
        for (row in routingStateDao.getByKind(RoutingStateKinds.CANCEL_TOMBSTONE)) {
            if (row.expiresAtMs > nowMs) {
                cancelledSosIds += row.sosId
            }
        }
        for (row in routingStateDao.getByKind(RoutingStateKinds.UPSTREAM_NODE)) {
            upstreamRoutes.getOrPut(row.sosId) { mutableSetOf() }.add(row.nodeId)
        }
        for (row in routingStateDao.getByKind(RoutingStateKinds.FORWARDED_NODE)) {
            completedForwarded.getOrPut(row.sosId) { mutableSetOf() }.add(row.nodeId)
        }
        for (row in routingStateDao.getByKind(RoutingStateKinds.SEEN_FEEDBACK)) {
            val type = runCatching { MessageType.valueOf(row.detail) }.getOrNull()
            if (type != null) {
                seenFeedback += FeedbackKey(type, row.sosId, row.nodeId)
            }
        }

        for (ack in allInboundAcks) {
            if (ack.direction == CustodyAckDirections.INBOUND_FROM_PEER &&
                ack.deliveryState == CustodyAckDeliveryStates.RECEIVED_AND_APPLIED
            ) {
                custodyConfirmed.getOrPut(ack.sosId) { mutableSetOf() }.add(ack.acknowledgingNodeId)
            }
        }

        // Decrypt non-expired messages into ActiveSosState and HeldAlerts
        var recoveredOwnSos: ActiveSosState? = null
        val heldAlerts = LinkedHashMap<String, HeldAlert>()
        val decryptedMessagesByKey = HashMap<String, DhootaMessage>()

        for (entity in nonExpiredMessages) {
            val decryptedBytes = try {
                cipher.decrypt(entity.encryptedPayloadBlob, entity.payloadIv)
            } catch (e: LocalEncryptionException) {
                storageError = e.message ?: "Local encrypted records could not be decrypted; preserved on disk"
                continue
            } catch (t: Throwable) {
                storageError = t.message ?: "Local record decryption error; preserved on disk"
                continue
            }
            val decodedMsg = SensitivePayloadCodec.decodeMessage(decryptedBytes)
            if (decodedMsg == null) {
                storageError = "Corrupted decrypted payload structure; record preserved"
                continue
            }

            val msgType = runCatching { MessageType.valueOf(entity.messageType) }.getOrNull() ?: MessageType.SOS
            val wireMsg = if (decodedMsg.v >= SECURITY_PROTOCOL_VERSION) {
                decodedMsg.copy(
                    type = msgType,
                    sosId = entity.sosId,
                    senderId = entity.originNodeId,
                    sentMs = entity.createdAtMs,
                    hops = entity.hopCount
                )
            } else {
                DhootaMessage(
                    type = msgType,
                    sosId = entity.sosId,
                    senderId = entity.originNodeId,
                    name = decodedMsg.name,
                    lat = decodedMsg.lat,
                    lon = decodedMsg.lon,
                    accM = decodedMsg.accM,
                    fixTimeMs = decodedMsg.fixTimeMs,
                    live = decodedMsg.live,
                    sentMs = entity.createdAtMs,
                    hops = entity.hopCount
                )
            }
            decryptedMessagesByKey[entity.messageKey] = wireMsg

            if (entity.sosId in cancelledSosIds || entity.lifecycleState == MessageLifecycleStates.CANCELLED) {
                continue
            }

            if (entity.isOwnMessage && entity.lifecycleState == MessageLifecycleStates.ACTIVE_OWN) {
                val existingOwn = recoveredOwnSos?.takeIf { it.sosId == entity.sosId }
                val shouldUpdateOwn = recoveredOwnSos == null ||
                    wireMsg.eventSeq > (existingOwn?.eventSeq ?: 0L) ||
                    (wireMsg.eventSeq == (existingOwn?.eventSeq ?: 0L) && entity.createdAtMs >= (recoveredOwnSos.sentMs ?: 0L))
                if (shouldUpdateOwn) {
                    val fix = if (wireMsg.lat != null && wireMsg.lon != null) {
                        LocationFix(
                            lat = wireMsg.lat,
                            lon = wireMsg.lon,
                            accM = wireMsg.accM ?: 0f,
                            fixTimeMs = wireMsg.fixTimeMs ?: entity.createdAtMs,
                            live = wireMsg.live
                        )
                    } else null
                    val confirmedForSos = custodyConfirmed[entity.sosId].orEmpty()
                    val isBystander = wireMsg.name.startsWith("Bystander:")
                    val earliestSent = listOfNotNull(existingOwn?.sentMs, entity.createdAtMs).minOrNull()
                    recoveredOwnSos = ActiveSosState(
                        sosId = entity.sosId,
                        phase = SosPhase.ACTIVE,
                        countdownSeconds = 0,
                        locationChecked = true,
                        locationFix = fix ?: existingOwn?.locationFix,
                        sentMs = earliestSent,
                        custodyConfirmedNodeIds = confirmedForSos,
                        savedLocally = true,
                        eventSeq = maxOf(wireMsg.eventSeq, existingOwn?.eventSeq ?: 1L),
                        signedWireEnvelope = wireMsg.takeIf { it.v >= SECURITY_PROTOCOL_VERSION && it.originSignature != null }
                            ?: existingOwn?.signedWireEnvelope,
                        originType = if (isBystander) EmergencyOriginType.BYSTANDER_REPORT else (existingOwn?.originType ?: EmergencyOriginType.SELF_SOS),
                        expiresAtMs = wireMsg.expiresAtMs ?: entity.expiresAtMs.takeIf { it > 0L } ?: existingOwn?.expiresAtMs
                    )
                }
            } else if (!entity.isOwnMessage) {
                val existingAlert = heldAlerts[entity.sosId]
                val queuedForSos = allOutbox.count {
                    it.sosId == entity.sosId && it.transferState != OutboxDeliveryStates.CUSTODY_CONFIRMED
                }
                val isOriginVerified = wireMsg.v >= SECURITY_PROTOCOL_VERSION &&
                    !wireMsg.originSignature.isNullOrBlank() &&
                    DhootaMessageSigner.verifyOriginSignature(wireMsg) is SignatureVerificationResult.Valid
                val hasEncryptedEnvelope = !wireMsg.encryptedPayload.isNullOrBlank()
                val decryptedForLocal = if (hasEncryptedEnvelope && localIdentityManager != null) {
                    (DhootaPayloadEncryptor.decryptForLocalDevice(wireMsg, localIdentityManager) as? PayloadDecryptionResult.Decrypted)?.payload
                } else {
                    null
                }
                val isEncryptedForOthers = hasEncryptedEnvelope && decryptedForLocal == null
                val effExpiresAtMs = wireMsg.expiresAtMs ?: entity.expiresAtMs.takeIf { it > 0L }
                val freshness = effExpiresAtMs?.let { exp ->
                    ClockConfidenceEvaluator.evaluate(
                        originSentMs = wireMsg.sentMs,
                        originExpiresAtMs = exp,
                        nowWallMs = nowMs,
                        localReceiveWallMs = entity.receivedAtMs
                    ).freshnessState
                } ?: LifecycleFreshnessState.FRESH_CONFIRMED
                val isBystanderWire = wireMsg.name.startsWith("Bystander:")
                val candidate = HeldAlert(
                    sosId = entity.sosId,
                    originNodeId = entity.originNodeId,
                    victimName = when {
                        decryptedForLocal != null -> decryptedForLocal.victimName.ifBlank { "Nearby Person" }
                        isEncryptedForOthers -> "Protected SOS (Encrypted)"
                        else -> wireMsg.name.ifBlank { "Nearby Person" }
                    },
                    lat = when {
                        decryptedForLocal != null -> decryptedForLocal.lat
                        isEncryptedForOthers -> null
                        else -> wireMsg.lat
                    },
                    lon = when {
                        decryptedForLocal != null -> decryptedForLocal.lon
                        isEncryptedForOthers -> null
                        else -> wireMsg.lon
                    },
                    accM = when {
                        decryptedForLocal != null -> decryptedForLocal.accM
                        isEncryptedForOthers -> null
                        else -> wireMsg.accM
                    },
                    fixTimeMs = when {
                        decryptedForLocal != null -> decryptedForLocal.fixTimeMs
                        isEncryptedForOthers -> null
                        else -> wireMsg.fixTimeMs
                    },
                    live = when {
                        decryptedForLocal != null -> decryptedForLocal.live
                        isEncryptedForOthers -> false
                        else -> wireMsg.live
                    },
                    sentMs = entity.createdAtMs,
                    receivedAtMs = entity.receivedAtMs,
                    hops = entity.hopCount,
                    dismissedByCarrier = entity.lifecycleState == MessageLifecycleStates.DISMISSED_SILENT_RELAY,
                    carrierResponded = entity.lifecycleState == MessageLifecycleStates.RESPONDING,
                    messageKey = entity.messageKey,
                    persistedLocally = true,
                    custodyAckSent = true,
                    queuedForwardTargets = queuedForSos,
                    originVerified = isOriginVerified,
                    payloadEncryptedForOthers = isEncryptedForOthers,
                    eventSeq = wireMsg.eventSeq,
                    messageId = wireMsg.messageId.orEmpty(),
                    wireEnvelope = wireMsg.takeIf { it.v >= SECURITY_PROTOCOL_VERSION },
                    freshnessState = freshness.name,
                    expiresAtMs = effExpiresAtMs,
                    destinationPolicy = wireMsg.destinationPolicy.orEmpty(),
                    isBystanderReport = isBystanderWire,
                    unverifiedReporterSupply = isBystanderWire
                )
                if (existingAlert == null ||
                    candidate.eventSeq > existingAlert.eventSeq ||
                    (candidate.eventSeq == existingAlert.eventSeq && candidate.sentMs > existingAlert.sentMs)
                ) {
                    heldAlerts[entity.sosId] = candidate
                }
            }
        }

        // Reconstruct M1 TransferAttemptRecords from persisted outbox rows
        val recoveredAttempts = LinkedHashMap<TransferMessageKey, TransferAttemptRecord>()
        var pendingOutboxCount = 0
        for (entry in allOutbox) {
            if (entry.transferState != OutboxDeliveryStates.CUSTODY_CONFIRMED) {
                pendingOutboxCount++
            }
            val msgType = runCatching { MessageType.valueOf(entry.messageType) }.getOrNull() ?: continue
            val wireMsg = decryptedMessagesByKey[entry.messageKey] ?: when (msgType) {
                MessageType.CANCEL -> DhootaMessage(
                    type = MessageType.CANCEL,
                    sosId = entry.sosId,
                    senderId = entry.senderId,
                    name = "",
                    sentMs = entry.sentMs,
                    hops = 0
                )
                else -> continue
            }
            val transferKey = TransferMessageKey(
                sosId = entry.sosId,
                messageType = msgType,
                senderId = entry.senderId,
                sentMs = entry.sentMs,
                targetNodeId = entry.targetNodeId
            )
            val m1State = when (entry.transferState) {
                OutboxDeliveryStates.CUSTODY_CONFIRMED -> TransferState.TRANSPORT_COMPLETED
                OutboxDeliveryStates.TRANSPORT_COMPLETED_AWAITING_CUSTODY -> TransferState.TRANSPORT_COMPLETED
                else -> TransferState.RETRY_ELIGIBLE
            }
            recoveredAttempts[transferKey] = TransferAttemptRecord(
                key = transferKey,
                message = wireMsg,
                attemptNumber = entry.attemptCount,
                state = m1State,
                payloadId = null,
                endpointId = null,
                createdAtMs = entry.createdAtMs,
                updatedAtMs = entry.lastReconciledAtMs.takeIf { it > 0L } ?: entry.lastAttemptAtMs,
                lastFailureReason = entry.lastFailureReason,
                consecutiveFailures = if (m1State == TransferState.RETRY_ELIGIBLE) 1 else 0,
                nextRetryEarliestMs = entry.nextRetryAtMs
            )
            if (entry.transferState == OutboxDeliveryStates.CUSTODY_CONFIRMED) {
                custodyConfirmed.getOrPut(entry.sosId) { mutableSetOf() }.add(entry.targetNodeId)
            }
        }

        // Reconstruct pending outbound custody ACKs so they flush once the peer reconnects
        val pendingAcks = pendingOutboundAcks.map { ack ->
            PendingOutboundCustodyAck(
                targetNodeId = ack.targetNodeId,
                message = DhootaMessage(
                    type = MessageType.CUSTODY_ACK,
                    sosId = ack.sosId,
                    senderId = ack.acknowledgingNodeId.ifBlank { localNodeId },
                    name = "",
                    sentMs = ack.createdAtMs,
                    hops = 0,
                    ackId = ack.ackId,
                    ackMessageKey = ack.acknowledgedMessageKey,
                    originalSenderId = ack.originalSenderNodeId
                )
            )
        }

        // Update ownSos transfer sets from recovered attempts
        val finalOwnSos = recoveredOwnSos?.let { own ->
            val relevant = recoveredAttempts.values.filter {
                it.key.sosId == own.sosId &&
                    (it.key.messageType == MessageType.SOS || it.key.messageType == MessageType.UPDATE)
            }
            val completed = relevant.filter { it.isCompleted }.map { it.key.targetNodeId }.toSet()
            val retryEligible = relevant.filter { it.isRetryEligible }.map { it.key.targetNodeId }.toSet() - completed
            own.copy(
                transportCompletedNodeIds = completed,
                retryEligibleNodeIds = retryEligible,
                custodyConfirmedNodeIds = custodyConfirmed[own.sosId].orEmpty()
            )
        }

        return RecoveredPersistenceSnapshot(
            ownSos = finalOwnSos,
            heldAlerts = heldAlerts,
            cancelledSosIds = cancelledSosIds,
            upstreamRoutesBySos = upstreamRoutes,
            completedForwardedNodesBySos = completedForwarded,
            custodyConfirmedNodesBySos = custodyConfirmed,
            seenFeedback = seenFeedback,
            recoveredAttempts = recoveredAttempts,
            pendingOutboundCustodyAcks = pendingAcks,
            pendingOutboxCount = pendingOutboxCount,
            pendingCustodyAckCount = pendingAcks.size,
            storageError = storageError
        )
    }

    /**
     * Bounded local retention cleanup.
     * - Deletes expired messages ONLY when no unconfirmed outbox delivery remains and not active own SOS.
     * - Never silently deletes pending/unacknowledged active emergencies or active cancellation tombstones.
     * - Enforces maxStoredMessages on oldest completed/cancelled records with an audit trail entry.
     */
    suspend fun runBoundedRetentionCleanup(nowMs: Long = System.currentTimeMillis()): RetentionCleanupReport {
        var deletedExpired = 0
        var prunedOverflow = 0
        var protectedPending = 0
        var prunedTombstones = 0
        var prunedAttempts = 0

        database.withTransaction {
            val expired = messageDao.getExpired(nowMs)
            for (msg in expired) {
                val pendingCount = outboxDao.countPendingForMessage(msg.messageKey)
                val isProtectedActive = pendingCount > 0 || msg.lifecycleState == MessageLifecycleStates.ACTIVE_OWN
                if (isProtectedActive) {
                    protectedPending++
                } else {
                    deleteMessageCascadeLocked(msg.messageKey)
                    deletedExpired++
                }
            }

            prunedTombstones = routingStateDao.pruneExpiredTombstones(nowMs)
            prunedAttempts = transferAttemptDao.pruneCompletedBefore(
                nowMs - retentionPolicy.completedAttemptRetentionMs
            )

            val currentCount = messageDao.countAll()
            if (currentCount > retentionPolicy.maxStoredMessages) {
                var toRemove = currentCount - retentionPolicy.maxStoredMessages
                val oldest = messageDao.getOldestFirst()
                for (msg in oldest) {
                    if (toRemove <= 0) break
                    val pendingCount = outboxDao.countPendingForMessage(msg.messageKey)
                    val isProtected = pendingCount > 0 ||
                        msg.lifecycleState == MessageLifecycleStates.ACTIVE_OWN ||
                        msg.lifecycleState == MessageLifecycleStates.ACTIVE_INCOMING
                    if (isProtected) {
                        protectedPending++
                        continue
                    }
                    deleteMessageCascadeLocked(msg.messageKey)
                    prunedOverflow++
                    toRemove--
                }
                if (prunedOverflow > 0) {
                    routingStateDao.upsert(
                        RoutingStateEntity(
                            recordKey = "prune|$nowMs",
                            kind = RoutingStateKinds.RETENTION_PRUNE_DECISION,
                            sosId = "system",
                            nodeId = "local",
                            detail = "pruned=$prunedOverflow protected=$protectedPending limit=${retentionPolicy.maxStoredMessages}",
                            createdAtMs = nowMs,
                            expiresAtMs = nowMs + retentionPolicy.completedAttemptRetentionMs
                        )
                    )
                }
            }
        }

        return RetentionCleanupReport(
            deletedExpiredMessages = deletedExpired,
            prunedOverflowMessages = prunedOverflow,
            prunedTombstones = prunedTombstones,
            prunedCompletedAttempts = prunedAttempts,
            protectedPendingCount = protectedPending
        )
    }

    suspend fun getStorageCounts(): Pair<Int, Int> {
        val pendingOutbox = outboxDao.getUnconfirmed().size
        val pendingAcks = custodyAckDao.getPendingOutbound().size
        return pendingOutbox to pendingAcks
    }

    private suspend fun deleteMessageCascadeLocked(messageKey: String) {
        outboxDao.deleteByMessageKey(messageKey)
        inboxDao.deleteByMessageKey(messageKey)
        custodyAckDao.deleteByMessageKey(messageKey)
        messageDao.deleteByKey(messageKey)
    }

    private fun encryptAndValidatePayload(message: DhootaMessage): EncryptedPayload {
        val encoded = SensitivePayloadCodec.encodeMessage(message)
        val encrypted = cipher.encrypt(encoded)
        if (encrypted.ciphertext.size > retentionPolicy.maxEncryptedPayloadBytes) {
            throw IllegalArgumentException(
                "Encrypted payload (${encrypted.ciphertext.size} bytes) exceeds local storage limit (${retentionPolicy.maxEncryptedPayloadBytes} bytes)"
            )
        }
        return encrypted
    }

    private sealed interface TxAdmissionOutcome {
        data object Cancelled : TxAdmissionOutcome
        data object IntegrityConflict : TxAdmissionOutcome
        data class DuplicateReAck(val ackMessage: DhootaMessage) : TxAdmissionOutcome
        data class AdmittedUpdate(val ackMessage: DhootaMessage, val forwardTargets: List<String>) : TxAdmissionOutcome
        data class AdmittedNew(
            val heldAlert: HeldAlert,
            val ackMessage: DhootaMessage,
            val forwardTargets: List<String>
        ) : TxAdmissionOutcome
    }

    private data class RecoveredRawTables(
        val messages: List<MessageEntity>,
        val outbox: List<OutboxEntity>,
        val pendingOutboundAcks: List<CustodyAckEntity>,
        val allAcks: List<CustodyAckEntity>
    )
}
