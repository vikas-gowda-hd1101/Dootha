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

object DeviceIdentityKeyStatuses {
    const val ACTIVE = "ACTIVE"
    const val KEY_INVALIDATED = "KEY_INVALIDATED"
    const val KEY_REPLACED_MISMATCH = "KEY_REPLACED_MISMATCH"
}

/**
 * 7. Persistent public-key device identity record (Room schema v3).
 * Stores ONLY public keys, SHA-256 fingerprints, and the derived opaque nodeId.
 * Private keys NEVER enter Room or DataStore (stored in Android Keystore).
 */
@Entity(tableName = "device_identity")
data class DeviceIdentityEntity(
    @PrimaryKey
    @ColumnInfo(name = "installation_slot")
    val installationSlot: String = "local",
    @ColumnInfo(name = "node_id")
    val nodeId: String,
    @ColumnInfo(name = "signing_public_key_b64")
    val signingPublicKeyBase64: String,
    @ColumnInfo(name = "signing_key_fingerprint")
    val signingKeyFingerprint: String,
    @ColumnInfo(name = "encryption_public_key_b64")
    val encryptionPublicKeyBase64: String,
    @ColumnInfo(name = "encryption_key_fingerprint")
    val encryptionKeyFingerprint: String,
    @ColumnInfo(name = "created_at_ms")
    val createdAtMs: Long,
    @ColumnInfo(name = "key_status")
    val keyStatus: String = DeviceIdentityKeyStatuses.ACTIVE
)

/**
 * 8. Persistent peer trust & verified public-key registry (Room schema v3).
 * Separates device trust (TRUSTED_PEER) from recipient encryption authorization
 * (isAuthorizedRecipient) and NEVER implies healthcare responder qualification.
 */
@Entity(
    tableName = "trusted_peers",
    indices = [
        Index(value = ["signing_key_fingerprint"]),
        Index(value = ["trust_state"])
    ]
)
data class TrustedPeerEntity(
    @PrimaryKey
    @ColumnInfo(name = "node_id")
    val nodeId: String,
    @ColumnInfo(name = "signing_public_key_b64")
    val signingPublicKeyBase64: String,
    @ColumnInfo(name = "signing_key_fingerprint")
    val signingKeyFingerprint: String,
    @ColumnInfo(name = "encryption_public_key_b64")
    val encryptionPublicKeyBase64: String,
    @ColumnInfo(name = "encryption_key_fingerprint")
    val encryptionKeyFingerprint: String,
    @ColumnInfo(name = "trust_state")
    val trustState: String,
    @ColumnInfo(name = "is_authorized_recipient")
    val isAuthorizedRecipient: Boolean = false,
    @ColumnInfo(name = "verified_at_ms")
    val verifiedAtMs: Long?,
    @ColumnInfo(name = "revoked_at_ms")
    val revokedAtMs: Long?,
    @ColumnInfo(name = "last_seen_at_ms")
    val lastSeenAtMs: Long
)

/**
 * 9. Persistent replay protection table (Room schema v3).
 * Survives process death so replayed message IDs cannot be re-admitted after restart.
 */
@Entity(
    tableName = "replay_records",
    indices = [
        Index(value = ["sos_id"]),
        Index(value = ["expires_at_ms"])
    ]
)
data class ReplayRecordEntity(
    @PrimaryKey
    @ColumnInfo(name = "message_id")
    val messageId: String,
    @ColumnInfo(name = "sos_id")
    val sosId: String,
    @ColumnInfo(name = "origin_node_id")
    val originNodeId: String,
    @ColumnInfo(name = "event_type")
    val eventType: String,
    @ColumnInfo(name = "event_seq")
    val eventSeq: Long,
    @ColumnInfo(name = "created_at_ms")
    val createdAtMs: Long,
    @ColumnInfo(name = "expires_at_ms")
    val expiresAtMs: Long,
    @ColumnInfo(name = "recorded_at_ms")
    val recordedAtMs: Long
)

/**
 * 10. Persistent per-SOS monotonic sequence and cancellation guard (Room schema v3).
 * Ensures older UPDATEs cannot overwrite newer state and cancelled SOSs cannot be resurrected.
 */
@Entity(tableName = "sos_sequence_state")
data class SosSequenceEntity(
    @PrimaryKey
    @ColumnInfo(name = "sos_id")
    val sosId: String,
    @ColumnInfo(name = "origin_node_id")
    val originNodeId: String,
    @ColumnInfo(name = "latest_accepted_seq")
    val latestAcceptedSeq: Long,
    @ColumnInfo(name = "latest_event_timestamp_ms")
    val latestEventTimestampMs: Long,
    @ColumnInfo(name = "cancelled")
    val cancelled: Boolean,
    @ColumnInfo(name = "updated_at_ms")
    val updatedAtMs: Long
)

@Dao
interface DeviceIdentityDao {
    @Query("SELECT * FROM device_identity WHERE installation_slot = 'local' LIMIT 1")
    suspend fun getLocalIdentity(): DeviceIdentityEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: DeviceIdentityEntity)

    @Query("UPDATE device_identity SET key_status = :status WHERE installation_slot = 'local'")
    suspend fun updateKeyStatus(status: String)
}

@Dao
interface TrustedPeerDao {
    @Query("SELECT * FROM trusted_peers WHERE node_id = :nodeId LIMIT 1")
    suspend fun getByNodeId(nodeId: String): TrustedPeerEntity?

    @Query("SELECT * FROM trusted_peers WHERE signing_key_fingerprint = :fingerprint LIMIT 1")
    suspend fun getBySigningFingerprint(fingerprint: String): TrustedPeerEntity?

    @Query("SELECT * FROM trusted_peers ORDER BY last_seen_at_ms DESC")
    suspend fun getAll(): List<TrustedPeerEntity>

    @Query("SELECT * FROM trusted_peers ORDER BY last_seen_at_ms DESC")
    fun observeAll(): Flow<List<TrustedPeerEntity>>

    @Query(
        "SELECT * FROM trusted_peers WHERE trust_state = 'TRUSTED_PEER' AND is_authorized_recipient = 1 AND encryption_public_key_b64 != ''"
    )
    suspend fun getAuthorizedRecipients(): List<TrustedPeerEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: TrustedPeerEntity)

    @Query("UPDATE trusted_peers SET trust_state = :state, revoked_at_ms = :revokedAtMs, is_authorized_recipient = 0 WHERE node_id = :nodeId")
    suspend fun revokePeer(nodeId: String, state: String, revokedAtMs: Long)

    @Query("UPDATE trusted_peers SET is_authorized_recipient = :authorized WHERE node_id = :nodeId")
    suspend fun setAuthorizedRecipient(nodeId: String, authorized: Boolean)
}

@Dao
interface ReplayProtectionDao {
    @Query("SELECT * FROM replay_records WHERE message_id = :messageId LIMIT 1")
    suspend fun getReplayRecord(messageId: String): ReplayRecordEntity?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertReplayRecord(entity: ReplayRecordEntity): Long

    @Query("DELETE FROM replay_records WHERE expires_at_ms <= :nowMs")
    suspend fun pruneExpiredReplayRecords(nowMs: Long): Int

    @Query("SELECT * FROM sos_sequence_state WHERE sos_id = :sosId LIMIT 1")
    suspend fun getSosSequence(sosId: String): SosSequenceEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSosSequence(entity: SosSequenceEntity)
}
