package com.example.persistence

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Local Room database for DHOOTA M2 durable emergency persistence.
 *
 * Schema safety:
 * - exportSchema = true exports JSON schemas under app/schemas/.
 * - Destructive migration is NEVER enabled; upgrades must use explicit non-destructive Migrations.
 * - Sensitive emergency fields are stored only inside AES-GCM encrypted blobs on MessageEntity.
 */
@Database(
    entities = [
        MessageEntity::class,
        OutboxEntity::class,
        InboxEntity::class,
        CustodyAckEntity::class,
        TransferAttemptEntity::class,
        RoutingStateEntity::class,
        DeviceIdentityEntity::class,
        TrustedPeerEntity::class,
        ReplayRecordEntity::class,
        SosSequenceEntity::class,
        ForwardingBudgetEntity::class,
        BudgetReservationEntity::class,
        RelayPathEventEntity::class,
        ResponderFeedbackEntity::class,
        NotificationSuppressionEntity::class,
        RateLimitEventEntity::class
    ],
    version = 4,
    exportSchema = true
)
abstract class DhootaDatabase : RoomDatabase() {

    abstract fun messageDao(): MessageDao
    abstract fun outboxDao(): OutboxDao
    abstract fun inboxDao(): InboxDao
    abstract fun custodyAckDao(): CustodyAckDao
    abstract fun transferAttemptDao(): TransferAttemptDao
    abstract fun routingStateDao(): RoutingStateDao
    abstract fun deviceIdentityDao(): DeviceIdentityDao
    abstract fun trustedPeerDao(): TrustedPeerDao
    abstract fun replayProtectionDao(): ReplayProtectionDao
    abstract fun forwardingBudgetDao(): ForwardingBudgetDao
    abstract fun relayPathDao(): RelayPathDao
    abstract fun responderFeedbackDao(): ResponderFeedbackDao
    abstract fun notificationSuppressionDao(): NotificationSuppressionDao
    abstract fun rateLimitDao(): RateLimitDao

    companion object {
        const val DATABASE_NAME = "dhoota_local_m2.db"

        /**
         * Non-destructive migration from schema v1 -> v2:
         * - Preserves all stored encrypted messages, outbox, inbox, custody ACKs, transfer attempts,
         *   and routing state tombstones without data loss.
         * - Adds last_reconciled_at_ms column on outbox_entries with safe default 0.
         * - Ensures indices for retention pruning and outbox target lookups exist.
         */
        val MIGRATION_1_2: Migration = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE outbox_entries ADD COLUMN last_reconciled_at_ms INTEGER NOT NULL DEFAULT 0"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_messages_expires_at ON messages (expires_at_ms)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_outbox_entries_target_state ON outbox_entries (target_node_id, transfer_state)"
                )
            }
        }

        /**
         * Non-destructive migration from schema v2 -> v3 (M3):
         * - Preserves all M2 encrypted messages, outbox, inbox, custody ACKs, transfer attempts, and routing state.
         * - Adds device_identity (public keys/fingerprints only), trusted_peers, replay_records, and sos_sequence_state.
         */
        val MIGRATION_2_3: Migration = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `device_identity` (
                        `installation_slot` TEXT NOT NULL,
                        `node_id` TEXT NOT NULL,
                        `signing_public_key_b64` TEXT NOT NULL,
                        `signing_key_fingerprint` TEXT NOT NULL,
                        `encryption_public_key_b64` TEXT NOT NULL,
                        `encryption_key_fingerprint` TEXT NOT NULL,
                        `created_at_ms` INTEGER NOT NULL,
                        `key_status` TEXT NOT NULL,
                        PRIMARY KEY(`installation_slot`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `trusted_peers` (
                        `node_id` TEXT NOT NULL,
                        `signing_public_key_b64` TEXT NOT NULL,
                        `signing_key_fingerprint` TEXT NOT NULL,
                        `encryption_public_key_b64` TEXT NOT NULL,
                        `encryption_key_fingerprint` TEXT NOT NULL,
                        `trust_state` TEXT NOT NULL,
                        `is_authorized_recipient` INTEGER NOT NULL,
                        `verified_at_ms` INTEGER,
                        `revoked_at_ms` INTEGER,
                        `last_seen_at_ms` INTEGER NOT NULL,
                        PRIMARY KEY(`node_id`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_trusted_peers_signing_key_fingerprint` ON `trusted_peers` (`signing_key_fingerprint`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_trusted_peers_trust_state` ON `trusted_peers` (`trust_state`)"
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `replay_records` (
                        `message_id` TEXT NOT NULL,
                        `sos_id` TEXT NOT NULL,
                        `origin_node_id` TEXT NOT NULL,
                        `event_type` TEXT NOT NULL,
                        `event_seq` INTEGER NOT NULL,
                        `created_at_ms` INTEGER NOT NULL,
                        `expires_at_ms` INTEGER NOT NULL,
                        `recorded_at_ms` INTEGER NOT NULL,
                        PRIMARY KEY(`message_id`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_replay_records_sos_id` ON `replay_records` (`sos_id`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_replay_records_expires_at_ms` ON `replay_records` (`expires_at_ms`)"
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `sos_sequence_state` (
                        `sos_id` TEXT NOT NULL,
                        `origin_node_id` TEXT NOT NULL,
                        `latest_accepted_seq` INTEGER NOT NULL,
                        `latest_event_timestamp_ms` INTEGER NOT NULL,
                        `cancelled` INTEGER NOT NULL,
                        `updated_at_ms` INTEGER NOT NULL,
                        PRIMARY KEY(`sos_id`)
                    )
                    """.trimIndent()
                )
            }
        }

        /**
         * Non-destructive migration from schema v3 -> v4 (M4):
         * - Preserves all M2 encrypted messages/outbox/inbox/custody ACKs and M3 identity/trust/replay tables.
         * - Adds forwarding_budgets, budget_reservations, relay_path_events, responder_feedback,
         *   notification_suppression, and rate_limit_events.
         */
        val MIGRATION_3_4: Migration = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `forwarding_budgets` (
                        `message_key` TEXT NOT NULL,
                        `sos_id` TEXT NOT NULL,
                        `strategy` TEXT NOT NULL,
                        `total_budget` INTEGER NOT NULL,
                        `remaining_budget` INTEGER NOT NULL,
                        `reserved_budget` INTEGER NOT NULL,
                        `committed_copies` INTEGER NOT NULL,
                        `updated_at_ms` INTEGER NOT NULL,
                        PRIMARY KEY(`message_key`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_forwarding_budgets_sos_id` ON `forwarding_budgets` (`sos_id`)"
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `budget_reservations` (
                        `transfer_key` TEXT NOT NULL,
                        `message_key` TEXT NOT NULL,
                        `sos_id` TEXT NOT NULL,
                        `target_node_id` TEXT NOT NULL,
                        `reserved_copies` INTEGER NOT NULL,
                        `state` TEXT NOT NULL,
                        `reserved_at_ms` INTEGER NOT NULL,
                        `expires_at_ms` INTEGER NOT NULL,
                        `updated_at_ms` INTEGER NOT NULL,
                        PRIMARY KEY(`transfer_key`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_budget_reservations_message_key` ON `budget_reservations` (`message_key`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_budget_reservations_state_expires_at_ms` ON `budget_reservations` (`state`, `expires_at_ms`)"
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `relay_path_events` (
                        `event_id` TEXT NOT NULL,
                        `sos_id` TEXT NOT NULL,
                        `message_id` TEXT NOT NULL,
                        `stable_node_id` TEXT NOT NULL,
                        `previous_node_id` TEXT NOT NULL,
                        `next_node_id` TEXT NOT NULL,
                        `hop_number` INTEGER NOT NULL,
                        `transfer_result` TEXT NOT NULL,
                        `custody_ack_result` TEXT NOT NULL,
                        `verified` INTEGER NOT NULL,
                        `timestamp_ms` INTEGER NOT NULL,
                        PRIMARY KEY(`event_id`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_relay_path_events_sos_id` ON `relay_path_events` (`sos_id`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_relay_path_events_message_id` ON `relay_path_events` (`message_id`)"
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `responder_feedback` (
                        `feedback_id` TEXT NOT NULL,
                        `sos_id` TEXT NOT NULL,
                        `origin_node_id` TEXT NOT NULL,
                        `responder_node_id` TEXT NOT NULL,
                        `feedback_type` TEXT NOT NULL,
                        `message_id` TEXT NOT NULL,
                        `event_seq` INTEGER NOT NULL,
                        `signed_envelope_json` TEXT NOT NULL,
                        `delivery_state` TEXT NOT NULL,
                        `created_at_ms` INTEGER NOT NULL,
                        `expires_at_ms` INTEGER NOT NULL,
                        `updated_at_ms` INTEGER NOT NULL,
                        PRIMARY KEY(`feedback_id`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_responder_feedback_sos_id` ON `responder_feedback` (`sos_id`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_responder_feedback_delivery_state` ON `responder_feedback` (`delivery_state`)"
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `notification_suppression` (
                        `suppression_key` TEXT NOT NULL,
                        `sos_id` TEXT NOT NULL,
                        `origin_node_id` TEXT NOT NULL,
                        `message_id` TEXT NOT NULL,
                        `presented_at_ms` INTEGER NOT NULL,
                        `expires_at_ms` INTEGER NOT NULL,
                        PRIMARY KEY(`suppression_key`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_notification_suppression_origin_node_id_presented_at_ms` ON `notification_suppression` (`origin_node_id`, `presented_at_ms`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_notification_suppression_expires_at_ms` ON `notification_suppression` (`expires_at_ms`)"
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `rate_limit_events` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `scope` TEXT NOT NULL,
                        `actor_id` TEXT NOT NULL,
                        `sos_id` TEXT NOT NULL,
                        `timestamp_ms` INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_rate_limit_events_scope_actor_id_timestamp_ms` ON `rate_limit_events` (`scope`, `actor_id`, `timestamp_ms`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_rate_limit_events_timestamp_ms` ON `rate_limit_events` (`timestamp_ms`)"
                )
            }
        }

        val ALL_MIGRATIONS: Array<Migration> = arrayOf(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)

        fun createPersistent(context: Context, dbName: String = DATABASE_NAME): DhootaDatabase =
            Room.databaseBuilder(
                context.applicationContext,
                DhootaDatabase::class.java,
                dbName
            )
                .addMigrations(*ALL_MIGRATIONS)
                .build()

        fun createInMemory(context: Context): DhootaDatabase =
            Room.inMemoryDatabaseBuilder(
                context.applicationContext,
                DhootaDatabase::class.java
            )
                .allowMainThreadQueries()
                .build()
    }
}
