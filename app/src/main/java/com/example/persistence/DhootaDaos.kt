package com.example.persistence

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface MessageDao {

    @Query("SELECT * FROM messages WHERE message_key = :messageKey LIMIT 1")
    suspend fun getByKey(messageKey: String): MessageEntity?

    @Query("SELECT * FROM messages WHERE sos_id = :sosId ORDER BY created_at_ms DESC")
    suspend fun getBySosId(sosId: String): List<MessageEntity>

    @Query("SELECT * FROM messages WHERE expires_at_ms > :nowMs ORDER BY received_at_ms DESC")
    suspend fun getNonExpired(nowMs: Long): List<MessageEntity>

    @Query("SELECT * FROM messages ORDER BY received_at_ms DESC")
    fun observeAll(): Flow<List<MessageEntity>>

    @Query("SELECT COUNT(*) FROM messages")
    suspend fun countAll(): Int

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertStrict(entity: MessageEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: MessageEntity)

    @Query("UPDATE messages SET lifecycle_state = :state WHERE sos_id = :sosId")
    suspend fun updateLifecycleBySosId(sosId: String, state: String)

    @Query("UPDATE messages SET lifecycle_state = :state WHERE message_key = :messageKey")
    suspend fun updateLifecycleByKey(messageKey: String, state: String)

    @Query("SELECT * FROM messages WHERE expires_at_ms <= :nowMs")
    suspend fun getExpired(nowMs: Long): List<MessageEntity>

    @Query("SELECT * FROM messages ORDER BY received_at_ms ASC")
    suspend fun getOldestFirst(): List<MessageEntity>

    @Query("DELETE FROM messages WHERE message_key = :messageKey")
    suspend fun deleteByKey(messageKey: String)
}

@Dao
interface OutboxDao {

    @Query("SELECT * FROM outbox_entries WHERE transfer_key = :transferKey LIMIT 1")
    suspend fun getByKey(transferKey: String): OutboxEntity?

    @Query("SELECT * FROM outbox_entries WHERE message_key = :messageKey AND target_node_id = :targetNodeId LIMIT 1")
    suspend fun getByMessageAndTarget(messageKey: String, targetNodeId: String): OutboxEntity?

    @Query("SELECT * FROM outbox_entries WHERE sos_id = :sosId")
    suspend fun getBySosId(sosId: String): List<OutboxEntity>

    @Query("SELECT * FROM outbox_entries ORDER BY created_at_ms ASC")
    suspend fun getAll(): List<OutboxEntity>

    @Query("SELECT * FROM outbox_entries ORDER BY created_at_ms ASC")
    fun observeAll(): Flow<List<OutboxEntity>>

    @Query(
        "SELECT * FROM outbox_entries WHERE transfer_state != 'CUSTODY_CONFIRMED' ORDER BY created_at_ms ASC"
    )
    suspend fun getUnconfirmed(): List<OutboxEntity>

    @Query(
        "SELECT COUNT(*) FROM outbox_entries WHERE message_key = :messageKey AND transfer_state != 'CUSTODY_CONFIRMED'"
    )
    suspend fun countPendingForMessage(messageKey: String): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: OutboxEntity)

    @Query(
        "UPDATE outbox_entries SET transfer_state = :state, custody_confirmed_at_ms = :confirmedAtMs, last_reconciled_at_ms = :confirmedAtMs WHERE transfer_key = :transferKey"
    )
    suspend fun markCustodyConfirmed(transferKey: String, state: String, confirmedAtMs: Long)

    @Query("DELETE FROM outbox_entries WHERE message_key = :messageKey")
    suspend fun deleteByMessageKey(messageKey: String)
}

@Dao
interface InboxDao {

    @Query("SELECT * FROM inbox_entries WHERE message_key = :messageKey LIMIT 1")
    suspend fun getByKey(messageKey: String): InboxEntity?

    @Query("SELECT * FROM inbox_entries ORDER BY persisted_at_ms DESC")
    suspend fun getAll(): List<InboxEntity>

    @Query("SELECT * FROM inbox_entries ORDER BY persisted_at_ms DESC")
    fun observeAll(): Flow<List<InboxEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: InboxEntity)

    @Query("UPDATE inbox_entries SET ack_state = :ackState WHERE message_key = :messageKey")
    suspend fun updateAckState(messageKey: String, ackState: String)

    @Query("DELETE FROM inbox_entries WHERE message_key = :messageKey")
    suspend fun deleteByMessageKey(messageKey: String)
}

@Dao
interface CustodyAckDao {

    @Query("SELECT * FROM custody_acks WHERE ack_id = :ackId LIMIT 1")
    suspend fun getById(ackId: String): CustodyAckEntity?

    @Query(
        "SELECT * FROM custody_acks WHERE direction = 'OUTBOUND_TO_PEER' AND delivery_state != 'TRANSPORT_COMPLETED' ORDER BY created_at_ms ASC"
    )
    suspend fun getPendingOutbound(): List<CustodyAckEntity>

    @Query("SELECT * FROM custody_acks WHERE direction = 'INBOUND_FROM_PEER' AND sos_id = :sosId")
    suspend fun getInboundForSos(sosId: String): List<CustodyAckEntity>

    @Query("SELECT * FROM custody_acks ORDER BY created_at_ms DESC")
    fun observeAll(): Flow<List<CustodyAckEntity>>

    @Query("SELECT * FROM custody_acks ORDER BY created_at_ms DESC")
    suspend fun getAll(): List<CustodyAckEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: CustodyAckEntity)

    @Query("UPDATE custody_acks SET delivery_state = :state, retry_at_ms = :retryAtMs, attempt_count = :attemptCount WHERE ack_id = :ackId")
    suspend fun updateDeliveryState(ackId: String, state: String, retryAtMs: Long, attemptCount: Int)

    @Query("DELETE FROM custody_acks WHERE acknowledged_message_key = :messageKey")
    suspend fun deleteByMessageKey(messageKey: String)
}

@Dao
interface TransferAttemptDao {

    @Query("SELECT * FROM transfer_attempts WHERE transfer_key = :transferKey ORDER BY attempt_number DESC")
    suspend fun getByTransferKey(transferKey: String): List<TransferAttemptEntity>

    @Query("SELECT * FROM transfer_attempts ORDER BY updated_at_ms DESC")
    suspend fun getAll(): List<TransferAttemptEntity>

    @Query("SELECT * FROM transfer_attempts ORDER BY updated_at_ms DESC")
    fun observeAll(): Flow<List<TransferAttemptEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entity: TransferAttemptEntity): Long

    @Query(
        "UPDATE transfer_attempts SET transfer_state = :state, failure_reason = :reason, updated_at_ms = :updatedAtMs, retry_eligible = :retryEligible WHERE transfer_key = :transferKey AND attempt_number = :attemptNumber"
    )
    suspend fun updateAttempt(
        transferKey: String,
        attemptNumber: Int,
        state: String,
        reason: String?,
        updatedAtMs: Long,
        retryEligible: Boolean
    )

    @Query(
        "DELETE FROM transfer_attempts WHERE transfer_state = 'TRANSPORT_COMPLETED' AND updated_at_ms <= :cutoffMs"
    )
    suspend fun pruneCompletedBefore(cutoffMs: Long): Int
}

@Dao
interface RoutingStateDao {

    @Query("SELECT * FROM routing_state WHERE kind = :kind")
    suspend fun getByKind(kind: String): List<RoutingStateEntity>

    @Query("SELECT * FROM routing_state WHERE kind = :kind AND sos_id = :sosId")
    suspend fun getByKindAndSos(kind: String, sosId: String): List<RoutingStateEntity>

    @Query("SELECT EXISTS(SELECT 1 FROM routing_state WHERE kind = 'CANCEL_TOMBSTONE' AND sos_id = :sosId)")
    suspend fun hasCancelTombstone(sosId: String): Boolean

    @Query("SELECT * FROM routing_state ORDER BY created_at_ms DESC")
    fun observeAll(): Flow<List<RoutingStateEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: RoutingStateEntity)

    @Query("DELETE FROM routing_state WHERE kind = 'CANCEL_TOMBSTONE' AND expires_at_ms <= :nowMs")
    suspend fun pruneExpiredTombstones(nowMs: Long): Int
}
