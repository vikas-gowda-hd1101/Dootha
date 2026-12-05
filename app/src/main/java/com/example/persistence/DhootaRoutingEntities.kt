package com.example.persistence

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

object BudgetReservationStates {
    const val RESERVED = "RESERVED"
    const val COMMITTED = "COMMITTED"
    const val RELEASED = "RELEASED"
}

object RelayTransferResults {
    const val TRANSPORT_COMPLETED = "TRANSPORT_COMPLETED"
    const val CUSTODY_CONFIRMED = "CUSTODY_CONFIRMED"
    const val ATTESTATION_VERIFIED = "ATTESTATION_VERIFIED"
}

object ResponderFeedbackDeliveryStates {
    const val QUEUED = "QUEUED"
    const val RELAYED_AWAITING_CUSTODY = "RELAYED_AWAITING_CUSTODY"
    const val DELIVERED_TO_ORIGIN = "DELIVERED_TO_ORIGIN"
    const val EXPIRED = "EXPIRED"
}

/**
 * 11. Persistent bounded copy-budget ledger per canonical message (Room schema v4 — M4).
 * Enforces honest-node copy conservation across process restarts and concurrent peer handoffs.
 */
@Entity(
    tableName = "forwarding_budgets",
    indices = [Index(value = ["sos_id"])]
)
data class ForwardingBudgetEntity(
    @PrimaryKey
    @ColumnInfo(name = "message_key")
    val messageKey: String,
    @ColumnInfo(name = "sos_id")
    val sosId: String,
    @ColumnInfo(name = "strategy")
    val strategy: String,
    @ColumnInfo(name = "total_budget")
    val totalBudget: Int,
    @ColumnInfo(name = "remaining_budget")
    val remainingBudget: Int,
    @ColumnInfo(name = "reserved_budget")
    val reservedBudget: Int,
    @ColumnInfo(name = "committed_copies")
    val committedCopies: Int,
    @ColumnInfo(name = "updated_at_ms")
    val updatedAtMs: Long
)

/**
 * 12. Transactional per-transfer copy reservation table (Room schema v4 — M4).
 * Prevents two concurrent peer handoffs from allocating the same copy budget.
 * Transitions: RESERVED -> COMMITTED (only after durable CUSTODY_ACK) or RELEASED (on failure/expiry).
 */
@Entity(
    tableName = "budget_reservations",
    indices = [
        Index(value = ["message_key"]),
        Index(value = ["state", "expires_at_ms"])
    ]
)
data class BudgetReservationEntity(
    @PrimaryKey
    @ColumnInfo(name = "transfer_key")
    val transferKey: String,
    @ColumnInfo(name = "message_key")
    val messageKey: String,
    @ColumnInfo(name = "sos_id")
    val sosId: String,
    @ColumnInfo(name = "target_node_id")
    val targetNodeId: String,
    @ColumnInfo(name = "reserved_copies")
    val reservedCopies: Int,
    @ColumnInfo(name = "state")
    val state: String,
    @ColumnInfo(name = "reserved_at_ms")
    val reservedAtMs: Long,
    @ColumnInfo(name = "expires_at_ms")
    val expiresAtMs: Long,
    @ColumnInfo(name = "updated_at_ms")
    val updatedAtMs: Long
)

/**
 * 13. Verified relay path trail (Room schema v4 — M4).
 * Strictly PII-free: contains ONLY opaque node IDs, message/SOS IDs, hop number,
 * transfer/custody status, verification flag, and timestamp.
 * Visible trail queries MUST filter to verified/confirmed events only.
 */
@Entity(
    tableName = "relay_path_events",
    indices = [
        Index(value = ["sos_id"]),
        Index(value = ["message_id"])
    ]
)
data class RelayPathEventEntity(
    @PrimaryKey
    @ColumnInfo(name = "event_id")
    val eventId: String,
    @ColumnInfo(name = "sos_id")
    val sosId: String,
    @ColumnInfo(name = "message_id")
    val messageId: String,
    @ColumnInfo(name = "stable_node_id")
    val stableNodeId: String,
    @ColumnInfo(name = "previous_node_id")
    val previousNodeId: String,
    @ColumnInfo(name = "next_node_id")
    val nextNodeId: String,
    @ColumnInfo(name = "hop_number")
    val hopNumber: Int,
    @ColumnInfo(name = "transfer_result")
    val transferResult: String,
    @ColumnInfo(name = "custody_ack_result")
    val custodyAckResult: String,
    @ColumnInfo(name = "verified")
    val verified: Boolean,
    @ColumnInfo(name = "timestamp_ms")
    val timestampMs: Long
)

/**
 * 14. Persistent store-carry-forward responder feedback table (Room schema v4 — M4).
 * Kept strictly separate from per-hop CUSTODY_ACK: tracks RESPONDER_ACK, ASSISTANCE_ACCEPTED,
 * PHYSICAL_ARRIVAL_REPORTED, and RESOLUTION_REPORTED with signed envelope & replay ID.
 */
@Entity(
    tableName = "responder_feedback",
    indices = [
        Index(value = ["sos_id"]),
        Index(value = ["delivery_state"])
    ]
)
data class ResponderFeedbackEntity(
    @PrimaryKey
    @ColumnInfo(name = "feedback_id")
    val feedbackId: String,
    @ColumnInfo(name = "sos_id")
    val sosId: String,
    @ColumnInfo(name = "origin_node_id")
    val originNodeId: String,
    @ColumnInfo(name = "responder_node_id")
    val responderNodeId: String,
    @ColumnInfo(name = "feedback_type")
    val feedbackType: String,
    @ColumnInfo(name = "message_id")
    val messageId: String,
    @ColumnInfo(name = "event_seq")
    val eventSeq: Long,
    @ColumnInfo(name = "signed_envelope_json")
    val signedEnvelopeJson: String,
    @ColumnInfo(name = "delivery_state")
    val deliveryState: String,
    @ColumnInfo(name = "created_at_ms")
    val createdAtMs: Long,
    @ColumnInfo(name = "expires_at_ms")
    val expiresAtMs: Long,
    @ColumnInfo(name = "updated_at_ms")
    val updatedAtMs: Long
)

/**
 * 15. Persistent notification deduplication ledger (Room schema v4 — M4).
 * Prevents duplicate emergency pop-ups across retries and restarts while allowing new eligible alerts.
 */
@Entity(
    tableName = "notification_suppression",
    indices = [
        Index(value = ["origin_node_id", "presented_at_ms"]),
        Index(value = ["expires_at_ms"])
    ]
)
data class NotificationSuppressionEntity(
    @PrimaryKey
    @ColumnInfo(name = "suppression_key")
    val suppressionKey: String,
    @ColumnInfo(name = "sos_id")
    val sosId: String,
    @ColumnInfo(name = "origin_node_id")
    val originNodeId: String,
    @ColumnInfo(name = "message_id")
    val messageId: String,
    @ColumnInfo(name = "presented_at_ms")
    val presentedAtMs: Long,
    @ColumnInfo(name = "expires_at_ms")
    val expiresAtMs: Long
)

/**
 * 16. Persistent anti-spam rate-limit event ledger (Room schema v4 — M4).
 */
@Entity(
    tableName = "rate_limit_events",
    indices = [
        Index(value = ["scope", "actor_id", "timestamp_ms"]),
        Index(value = ["timestamp_ms"])
    ]
)
data class RateLimitEventEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "id")
    val id: Long = 0L,
    @ColumnInfo(name = "scope")
    val scope: String,
    @ColumnInfo(name = "actor_id")
    val actorId: String,
    @ColumnInfo(name = "sos_id")
    val sosId: String,
    @ColumnInfo(name = "timestamp_ms")
    val timestampMs: Long
)

@Dao
interface ForwardingBudgetDao {
    @Query("SELECT * FROM forwarding_budgets WHERE message_key = :messageKey LIMIT 1")
    suspend fun getBudget(messageKey: String): ForwardingBudgetEntity?

    @Query("SELECT * FROM forwarding_budgets WHERE sos_id = :sosId")
    suspend fun getBudgetsForSos(sosId: String): List<ForwardingBudgetEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertBudgetIfAbsent(entity: ForwardingBudgetEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertBudget(entity: ForwardingBudgetEntity)

    @Query("SELECT * FROM budget_reservations WHERE transfer_key = :transferKey LIMIT 1")
    suspend fun getReservation(transferKey: String): BudgetReservationEntity?

    @Query("SELECT * FROM budget_reservations WHERE message_key = :messageKey")
    suspend fun getReservationsForMessage(messageKey: String): List<BudgetReservationEntity>

    @Query("SELECT * FROM budget_reservations WHERE state = 'RESERVED' AND expires_at_ms <= :nowMs")
    suspend fun getExpiredReservations(nowMs: Long): List<BudgetReservationEntity>

    @Query("SELECT * FROM budget_reservations WHERE state = 'RESERVED'")
    suspend fun getActiveReservations(): List<BudgetReservationEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertReservation(entity: BudgetReservationEntity)
}

@Dao
interface RelayPathDao {
    @Query("SELECT * FROM relay_path_events WHERE sos_id = :sosId AND verified = 1 ORDER BY hop_number ASC, timestamp_ms ASC")
    suspend fun getVerifiedTrailForSos(sosId: String): List<RelayPathEventEntity>

    @Query("SELECT * FROM relay_path_events WHERE verified = 1 ORDER BY timestamp_ms DESC")
    fun observeVerifiedTrail(): Flow<List<RelayPathEventEntity>>

    @Query("SELECT * FROM relay_path_events WHERE sos_id = :sosId ORDER BY hop_number ASC, timestamp_ms ASC")
    suspend fun getAllForSos(sosId: String): List<RelayPathEventEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: RelayPathEventEntity)
}

@Dao
interface ResponderFeedbackDao {
    @Query("SELECT * FROM responder_feedback WHERE feedback_id = :feedbackId LIMIT 1")
    suspend fun getById(feedbackId: String): ResponderFeedbackEntity?

    @Query("SELECT * FROM responder_feedback WHERE sos_id = :sosId ORDER BY created_at_ms ASC")
    suspend fun getForSos(sosId: String): List<ResponderFeedbackEntity>

    @Query("SELECT * FROM responder_feedback WHERE delivery_state != 'DELIVERED_TO_ORIGIN' AND delivery_state != 'EXPIRED' AND expires_at_ms > :nowMs ORDER BY created_at_ms ASC")
    suspend fun getPendingForRelay(nowMs: Long): List<ResponderFeedbackEntity>

    @Query("SELECT COUNT(*) FROM responder_feedback WHERE delivery_state != 'DELIVERED_TO_ORIGIN' AND delivery_state != 'EXPIRED'")
    suspend fun countPending(): Int

    @Query("SELECT * FROM responder_feedback ORDER BY created_at_ms DESC")
    fun observeAll(): Flow<List<ResponderFeedbackEntity>>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfAbsent(entity: ResponderFeedbackEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: ResponderFeedbackEntity)

    @Query("UPDATE responder_feedback SET delivery_state = :state, updated_at_ms = :updatedAtMs WHERE feedback_id = :feedbackId")
    suspend fun updateDeliveryState(feedbackId: String, state: String, updatedAtMs: Long)

    @Query("DELETE FROM responder_feedback WHERE expires_at_ms <= :nowMs")
    suspend fun pruneExpired(nowMs: Long): Int
}

@Dao
interface NotificationSuppressionDao {
    @Query("SELECT * FROM notification_suppression WHERE suppression_key = :key LIMIT 1")
    suspend fun getByKey(key: String): NotificationSuppressionEntity?

    @Query("SELECT COUNT(*) FROM notification_suppression WHERE origin_node_id = :originNodeId AND presented_at_ms > :sinceMs")
    suspend fun countForOriginSince(originNodeId: String, sinceMs: Long): Int

    @Query("SELECT COUNT(*) FROM notification_suppression WHERE presented_at_ms > :sinceMs")
    suspend fun countGlobalSince(sinceMs: Long): Int

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfAbsent(entity: NotificationSuppressionEntity): Long

    @Query("DELETE FROM notification_suppression WHERE expires_at_ms <= :nowMs")
    suspend fun pruneExpired(nowMs: Long): Int
}

@Dao
interface RateLimitDao {
    @Query("SELECT COUNT(*) FROM rate_limit_events WHERE scope = :scope AND actor_id = :actorId AND timestamp_ms > :sinceMs")
    suspend fun countEventsSince(scope: String, actorId: String, sinceMs: Long): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entity: RateLimitEventEntity): Long

    @Query("DELETE FROM rate_limit_events WHERE timestamp_ms <= :cutoffMs")
    suspend fun pruneOlderThan(cutoffMs: Long): Int
}
