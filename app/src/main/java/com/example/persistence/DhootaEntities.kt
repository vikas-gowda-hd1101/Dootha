package com.example.persistence

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.example.core.DhootaMessage
import com.example.core.MessageType

/**
 * Stable canonical message identity derived from wire protocol fields without changing
 * the on-wire format: "<type>|<sosId>|<originSenderId>|<sentMs>".
 * Prefix-aligned with M1's TransferMessageKey ("<messageKey>-><targetNodeId>").
 */
object CanonicalMessageKey {
    fun forMessage(message: DhootaMessage): String =
        forParts(
            type = message.type,
            sosId = message.sosId,
            originSenderId = message.senderId,
            sentMs = message.sentMs
        )

    fun forParts(
        type: MessageType,
        sosId: String,
        originSenderId: String,
        sentMs: Long
    ): String = "${type.name}|$sosId|$originSenderId|$sentMs"
}

/**
 * Configurable local storage retention policy.
 * Clearly labeled as LOCAL retention — NOT an end-to-end protocol TTL (protocol v1 has no TTL).
 */
data class LocalRetentionPolicy(
    val messageRetentionMs: Long = 24L * 60L * 60L * 1000L, // 24 hours local prototype default
    val tombstoneRetentionMs: Long = 72L * 60L * 60L * 1000L, // 72 hours so old SOS cannot resurrect cancelled SOS
    val completedAttemptRetentionMs: Long = 12L * 60L * 60L * 1000L, // 12 hours
    val maxStoredMessages: Int = 200,
    val maxEncryptedPayloadBytes: Int = 16_384, // 16 KiB safety bound
    val custodyAckTimeoutMs: Long = 10_000L, // Retry awaiting-custody messages if ACK doesn't arrive
    val abandonedInProgressTimeoutMs: Long = 0L // On fresh process restart, treat abandoned in-progress attempts as retry-eligible immediately
)

object MessageLifecycleStates {
    const val ACTIVE_OWN = "ACTIVE_OWN"
    const val ACTIVE_INCOMING = "ACTIVE_INCOMING"
    const val DISMISSED_SILENT_RELAY = "DISMISSED_SILENT_RELAY"
    const val RESPONDING = "RESPONDING"
    const val CANCELLED = "CANCELLED"
    const val EXPIRED = "EXPIRED"
}

object OutboxDeliveryStates {
    const val NOT_ATTEMPTED = "NOT_ATTEMPTED"
    const val PENDING = "PENDING"
    const val TRANSPORT_IN_PROGRESS = "TRANSPORT_IN_PROGRESS"
    const val TRANSPORT_COMPLETED_AWAITING_CUSTODY = "TRANSPORT_COMPLETED_AWAITING_CUSTODY"
    const val CUSTODY_CONFIRMED = "CUSTODY_CONFIRMED"
    const val TRANSPORT_FAILED = "TRANSPORT_FAILED"
    const val RETRY_ELIGIBLE = "RETRY_ELIGIBLE"
}

object InboxAdmissionStates {
    const val ADMITTED = "ADMITTED"
    const val DUPLICATE_REACKED = "DUPLICATE_REACKED"
    const val INTEGRITY_CONFLICT = "INTEGRITY_CONFLICT"
}

object InboxAckStates {
    const val PENDING_ACK = "PENDING_ACK"
    const val ACK_QUEUED = "ACK_QUEUED"
    const val ACK_TRANSPORT_COMPLETED = "ACK_TRANSPORT_COMPLETED"
    const val ACK_FAILED_RETRY = "ACK_FAILED_RETRY"
}

object CustodyAckDirections {
    const val OUTBOUND_TO_PEER = "OUTBOUND_TO_PEER"
    const val INBOUND_FROM_PEER = "INBOUND_FROM_PEER"
}

object CustodyAckDeliveryStates {
    const val PENDING = "PENDING"
    const val TRANSPORT_IN_PROGRESS = "TRANSPORT_IN_PROGRESS"
    const val TRANSPORT_COMPLETED = "TRANSPORT_COMPLETED"
    const val RETRY_ELIGIBLE = "RETRY_ELIGIBLE"
    const val RECEIVED_AND_APPLIED = "RECEIVED_AND_APPLIED"
}

object RoutingStateKinds {
    const val UPSTREAM_NODE = "UPSTREAM_NODE"
    const val FORWARDED_NODE = "FORWARDED_NODE"
    const val CANCEL_TOMBSTONE = "CANCEL_TOMBSTONE"
    const val SEEN_FEEDBACK = "SEEN_FEEDBACK"
    const val INTEGRITY_CONFLICT = "INTEGRITY_CONFLICT"
    const val RETENTION_PRUNE_DECISION = "RETENTION_PRUNE_DECISION"
}

/**
 * 1. Encrypted persistent emergency message table.
 * Contains ZERO plaintext columns for victim name, phone number, medical notes, or coordinates.
 */
@Entity(
    tableName = "messages",
    indices = [
        Index(value = ["sos_id"]),
        Index(value = ["expires_at_ms"], name = "index_messages_expires_at")
    ]
)
data class MessageEntity(
    @PrimaryKey
    @ColumnInfo(name = "message_key")
    val messageKey: String,
    @ColumnInfo(name = "sos_id")
    val sosId: String,
    @ColumnInfo(name = "message_type")
    val messageType: String,
    @ColumnInfo(name = "origin_node_id")
    val originNodeId: String,
    @ColumnInfo(name = "immediate_sender_node_id")
    val immediateSenderNodeId: String?,
    @ColumnInfo(name = "created_at_ms")
    val createdAtMs: Long,
    @ColumnInfo(name = "expires_at_ms")
    val expiresAtMs: Long,
    @ColumnInfo(name = "hop_count")
    val hopCount: Int,
    @ColumnInfo(name = "max_hop_count")
    val maxHopCount: Int,
    @ColumnInfo(name = "encrypted_payload_blob", typeAffinity = ColumnInfo.BLOB)
    val encryptedPayloadBlob: ByteArray,
    @ColumnInfo(name = "payload_iv", typeAffinity = ColumnInfo.BLOB)
    val payloadIv: ByteArray,
    @ColumnInfo(name = "payload_integrity_hash")
    val payloadIntegrityHash: String,
    @ColumnInfo(name = "received_at_ms")
    val receivedAtMs: Long,
    @ColumnInfo(name = "lifecycle_state")
    val lifecycleState: String,
    @ColumnInfo(name = "is_own_message")
    val isOwnMessage: Boolean
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is MessageEntity) return false
        return messageKey == other.messageKey &&
            sosId == other.sosId &&
            messageType == other.messageType &&
            originNodeId == other.originNodeId &&
            immediateSenderNodeId == other.immediateSenderNodeId &&
            createdAtMs == other.createdAtMs &&
            expiresAtMs == other.expiresAtMs &&
            hopCount == other.hopCount &&
            maxHopCount == other.maxHopCount &&
            encryptedPayloadBlob.contentEquals(other.encryptedPayloadBlob) &&
            payloadIv.contentEquals(other.payloadIv) &&
            payloadIntegrityHash == other.payloadIntegrityHash &&
            receivedAtMs == other.receivedAtMs &&
            lifecycleState == other.lifecycleState &&
            isOwnMessage == other.isOwnMessage
    }

    override fun hashCode(): Int {
        var result = messageKey.hashCode()
        result = 31 * result + payloadIntegrityHash.hashCode()
        result = 31 * result + lifecycleState.hashCode()
        return result
    }
}

/**
 * 2. Persistent per-target outgoing delivery queue preserving M1's exact transfer identity:
 * (sosId, messageType, senderId, sentMs, targetNodeId).
 */
@Entity(
    tableName = "outbox_entries",
    indices = [
        Index(value = ["message_key"]),
        Index(value = ["target_node_id", "transfer_state"], name = "index_outbox_entries_target_state")
    ]
)
data class OutboxEntity(
    @PrimaryKey
    @ColumnInfo(name = "transfer_key")
    val transferKey: String,
    @ColumnInfo(name = "message_key")
    val messageKey: String,
    @ColumnInfo(name = "sos_id")
    val sosId: String,
    @ColumnInfo(name = "message_type")
    val messageType: String,
    @ColumnInfo(name = "sender_id")
    val senderId: String,
    @ColumnInfo(name = "sent_ms")
    val sentMs: Long,
    @ColumnInfo(name = "target_node_id")
    val targetNodeId: String,
    @ColumnInfo(name = "transfer_state")
    val transferState: String,
    @ColumnInfo(name = "attempt_count")
    val attemptCount: Int,
    @ColumnInfo(name = "next_retry_at_ms")
    val nextRetryAtMs: Long,
    @ColumnInfo(name = "last_attempt_at_ms")
    val lastAttemptAtMs: Long,
    @ColumnInfo(name = "last_failure_reason")
    val lastFailureReason: String?,
    @ColumnInfo(name = "created_at_ms")
    val createdAtMs: Long,
    @ColumnInfo(name = "custody_confirmed_at_ms")
    val custodyConfirmedAtMs: Long?,
    /** Added non-destructively in Room schema v2 via MIGRATION_1_2. */
    @ColumnInfo(name = "last_reconciled_at_ms", defaultValue = "0")
    val lastReconciledAtMs: Long = 0L
)

/**
 * 3. Persistent incoming message admission and acknowledgement state.
 */
@Entity(
    tableName = "inbox_entries",
    indices = [Index(value = ["sos_id"])]
)
data class InboxEntity(
    @PrimaryKey
    @ColumnInfo(name = "message_key")
    val messageKey: String,
    @ColumnInfo(name = "sos_id")
    val sosId: String,
    @ColumnInfo(name = "immediate_sender_node_id")
    val immediateSenderNodeId: String,
    @ColumnInfo(name = "persisted_at_ms")
    val persistedAtMs: Long,
    @ColumnInfo(name = "admission_state")
    val admissionState: String,
    @ColumnInfo(name = "alert_presented")
    val alertPresented: Boolean,
    @ColumnInfo(name = "ack_state")
    val ackState: String
)

/**
 * 4. Persistent durable custody acknowledgement queue (both outbound ACKs to send and inbound ACKs received).
 */
@Entity(
    tableName = "custody_acks",
    indices = [
        Index(value = ["acknowledged_message_key"]),
        Index(value = ["sos_id"])
    ]
)
data class CustodyAckEntity(
    @PrimaryKey
    @ColumnInfo(name = "ack_id")
    val ackId: String,
    @ColumnInfo(name = "acknowledged_message_key")
    val acknowledgedMessageKey: String,
    @ColumnInfo(name = "sos_id")
    val sosId: String,
    @ColumnInfo(name = "original_sender_node_id")
    val originalSenderNodeId: String,
    @ColumnInfo(name = "acknowledging_node_id")
    val acknowledgingNodeId: String,
    @ColumnInfo(name = "direction")
    val direction: String,
    @ColumnInfo(name = "target_node_id")
    val targetNodeId: String,
    @ColumnInfo(name = "created_at_ms")
    val createdAtMs: Long,
    @ColumnInfo(name = "delivery_state")
    val deliveryState: String,
    @ColumnInfo(name = "retry_at_ms")
    val retryAtMs: Long,
    @ColumnInfo(name = "attempt_count")
    val attemptCount: Int
)

/**
 * 5. Persistent audit/recovery table for M1 transfer attempts.
 */
@Entity(
    tableName = "transfer_attempts",
    indices = [
        Index(value = ["transfer_key"]),
        Index(value = ["sos_id"])
    ]
)
data class TransferAttemptEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "id")
    val id: Long = 0L,
    @ColumnInfo(name = "transfer_key")
    val transferKey: String,
    @ColumnInfo(name = "message_key")
    val messageKey: String,
    @ColumnInfo(name = "sos_id")
    val sosId: String,
    @ColumnInfo(name = "message_type")
    val messageType: String,
    @ColumnInfo(name = "target_node_id")
    val targetNodeId: String,
    @ColumnInfo(name = "attempt_number")
    val attemptNumber: Int,
    @ColumnInfo(name = "payload_id")
    val payloadId: Long?,
    @ColumnInfo(name = "endpoint_id")
    val endpointId: String?,
    @ColumnInfo(name = "transfer_state")
    val transferState: String,
    @ColumnInfo(name = "failure_reason")
    val failureReason: String?,
    @ColumnInfo(name = "created_at_ms")
    val createdAtMs: Long,
    @ColumnInfo(name = "updated_at_ms")
    val updatedAtMs: Long,
    @ColumnInfo(name = "retry_eligible")
    val retryEligible: Boolean
)

/**
 * 6. Persistent routing state records (upstream routes, completed forwards, cancellation tombstones,
 * seen feedback, integrity conflicts, and retention prune audit decisions).
 */
@Entity(
    tableName = "routing_state",
    indices = [
        Index(value = ["kind", "sos_id"])
    ]
)
data class RoutingStateEntity(
    @PrimaryKey
    @ColumnInfo(name = "record_key")
    val recordKey: String,
    @ColumnInfo(name = "kind")
    val kind: String,
    @ColumnInfo(name = "sos_id")
    val sosId: String,
    @ColumnInfo(name = "node_id")
    val nodeId: String,
    @ColumnInfo(name = "detail")
    val detail: String,
    @ColumnInfo(name = "created_at_ms")
    val createdAtMs: Long,
    @ColumnInfo(name = "expires_at_ms")
    val expiresAtMs: Long
)
