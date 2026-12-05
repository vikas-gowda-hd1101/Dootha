package com.example.routing

import androidx.room.withTransaction
import com.example.core.MAX_RELAY_HOPS
import com.example.persistence.BudgetReservationEntity
import com.example.persistence.BudgetReservationStates
import com.example.persistence.DhootaDatabase
import com.example.persistence.ForwardingBudgetEntity
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

enum class ReplicationStrategy {
    /** Baseline M1–M3 3-hop opportunistic flood (for comparative experiment harness). */
    LEGACY_HOP_FLOOD,
    /** Binary Spray-and-Wait: each carrier handoff transfers floor(L/2) copies until L == 1 (wait phase). */
    SPRAY_AND_WAIT_BINARY,
    /** Source Spray-and-Wait: hands off 1 copy per carrier encounter until L == 1 (wait phase). */
    SPRAY_AND_WAIT_SOURCE
}

/**
 * Configurable bounded replication parameters (M4 Section E).
 * No universal optimal copy count is assumed; experiments compare Small (2), Medium (4), and Large (8).
 */
data class ReplicationConfig(
    val strategy: ReplicationStrategy = ReplicationStrategy.SPRAY_AND_WAIT_BINARY,
    val initialCopyBudget: Int = DEFAULT_MEDIUM_BUDGET,
    val maxRelayHops: Int = MAX_RELAY_HOPS,
    val reservationTimeoutMs: Long = 30_000L
) {
    init {
        require(initialCopyBudget >= 1) { "initialCopyBudget must be >= 1" }
        require(maxRelayHops in 1..MAX_RELAY_HOPS) { "maxRelayHops must remain within 1..$MAX_RELAY_HOPS" }
    }

    companion object {
        const val SMALL_BUDGET = 2
        const val DEFAULT_MEDIUM_BUDGET = 4
        const val LARGE_BUDGET = 8
    }
}

sealed class BudgetReservationOutcome {
    data class Reserved(
        val transferKey: String,
        val allocatedCopies: Int,
        val remainingBudgetAfterReserve: Int
    ) : BudgetReservationOutcome()

    data class Denied(val reason: RoutingDecisionReason, val detail: String) : BudgetReservationOutcome()
}

/**
 * Room-transactional bounded replication & copy-budget manager (M4 Section E).
 *
 * Guarantees on honest devices:
 * 1. Forwarding budgets persist in Room (`forwarding_budgets`) across restarts.
 * 2. Concurrent handoffs are serialized with a Mutex + SQLite transaction so two peers
 *    can NEVER reserve the same copy allocation.
 * 3. Successful handoff is committed ONLY after durable `CUSTODY_ACK` (`commitHandoffAfterCustodyAck`).
 * 4. Failed, canceled, or expired reservations return copies cleanly (`releaseReservationOnFailureOrExpiry`).
 * 5. Duplicate delivery of an already-held message NEVER increases its copy budget (`insertBudgetIfAbsent`).
 *
 * Honest security boundary:
 * - Enforces local copy-budget conservation on honest DHOOTA nodes only.
 * - Cannot prevent a compromised or malicious carrier device from cloning raw stored ciphertext bytes
 *   outside the app's enforcement logic.
 */
class ControlledReplicationManager(
    private val database: DhootaDatabase,
    val config: ReplicationConfig = ReplicationConfig()
) {
    private val dao = database.forwardingBudgetDao()
    private val allocationMutex = Mutex()

    /**
     * Initializes the persistent forwarding budget ONCE per canonical message key.
     * Calling this again on duplicate incoming delivery is a strict no-op and NEVER adds copies.
     */
    suspend fun initializeBudgetIfAbsent(
        messageKey: String,
        sosId: String,
        initialCopies: Int = config.initialCopyBudget,
        nowMs: Long = System.currentTimeMillis()
    ): ForwardingBudgetEntity = allocationMutex.withLock {
        val boundedCopies = initialCopies.coerceIn(1, config.initialCopyBudget.coerceAtLeast(initialCopies))
        database.withTransaction {
            val existing = dao.getBudget(messageKey)
            if (existing != null) {
                return@withTransaction existing
            }
            val created = ForwardingBudgetEntity(
                messageKey = messageKey,
                sosId = sosId,
                strategy = config.strategy.name,
                totalBudget = boundedCopies,
                remainingBudget = boundedCopies,
                reservedBudget = 0,
                committedCopies = 0,
                updatedAtMs = nowMs
            )
            dao.insertBudgetIfAbsent(created)
            dao.getBudget(messageKey) ?: created
        }
    }

    suspend fun getBudget(messageKey: String): ForwardingBudgetEntity? =
        dao.getBudget(messageKey)

    /**
     * Atomically reserves copy tokens for a specific `(messageKey, targetNodeId)` transfer attempt.
     * Prevents concurrent peers from double-allocating copies.
     */
    suspend fun reserveCopiesForHandoff(
        messageKey: String,
        sosId: String,
        targetNodeId: String,
        transferKey: String,
        isAuthorizedDestination: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ): BudgetReservationOutcome = allocationMutex.withLock {
        database.withTransaction {
            val budget = dao.getBudget(messageKey)
                ?: return@withTransaction BudgetReservationOutcome.Denied(
                    RoutingDecisionReason.BUDGET_EXHAUSTED,
                    "No forwarding budget initialized for $messageKey"
                )

            val existingRes = dao.getReservation(transferKey)
            if (existingRes != null) {
                return@withTransaction when (existingRes.state) {
                    BudgetReservationStates.COMMITTED -> BudgetReservationOutcome.Denied(
                        RoutingDecisionReason.ALREADY_ACKNOWLEDGED,
                        "Handoff already committed for $transferKey"
                    )
                    BudgetReservationStates.RESERVED -> BudgetReservationOutcome.Denied(
                        RoutingDecisionReason.ALREADY_IN_FLIGHT,
                        "Reservation already active for $transferKey"
                    )
                    else -> {
                        // Previously RELEASED: proceed with fresh reservation check below
                        allocateInsideTx(budget, targetNodeId, transferKey, isAuthorizedDestination, nowMs)
                    }
                }
            }

            allocateInsideTx(budget, targetNodeId, transferKey, isAuthorizedDestination, nowMs)
        }
    }

    private suspend fun allocateInsideTx(
        budget: ForwardingBudgetEntity,
        targetNodeId: String,
        transferKey: String,
        isAuthorizedDestination: Boolean,
        nowMs: Long
    ): BudgetReservationOutcome {
        val strategy = runCatching { ReplicationStrategy.valueOf(budget.strategy) }
            .getOrDefault(config.strategy)

        val copiesToReserve = when {
            isAuthorizedDestination -> if (budget.remainingBudget >= 1) 1 else 0
            strategy == ReplicationStrategy.LEGACY_HOP_FLOOD -> if (budget.remainingBudget >= 1) 1 else 0
            strategy == ReplicationStrategy.SPRAY_AND_WAIT_BINARY ->
                if (budget.remainingBudget <= 1) 0 else budget.remainingBudget / 2
            strategy == ReplicationStrategy.SPRAY_AND_WAIT_SOURCE ->
                if (budget.remainingBudget <= 1) 0 else 1
            else -> 0
        }

        if (copiesToReserve <= 0 || copiesToReserve > budget.remainingBudget) {
            return BudgetReservationOutcome.Denied(
                RoutingDecisionReason.BUDGET_EXHAUSTED,
                "Insufficient remaining copy budget (${budget.remainingBudget})"
            )
        }

        // For LEGACY_HOP_FLOOD, remainingBudget stays >= 1 so all peers within hop limit can receive 1 copy
        val nextRemaining = if (strategy == ReplicationStrategy.LEGACY_HOP_FLOOD) {
            budget.remainingBudget
        } else {
            budget.remainingBudget - copiesToReserve
        }

        dao.upsertBudget(
            budget.copy(
                remainingBudget = nextRemaining,
                reservedBudget = budget.reservedBudget + copiesToReserve,
                updatedAtMs = nowMs
            )
        )
        dao.upsertReservation(
            BudgetReservationEntity(
                transferKey = transferKey,
                messageKey = budget.messageKey,
                sosId = budget.sosId,
                targetNodeId = targetNodeId,
                reservedCopies = copiesToReserve,
                state = BudgetReservationStates.RESERVED,
                reservedAtMs = nowMs,
                expiresAtMs = nowMs + config.reservationTimeoutMs,
                updatedAtMs = nowMs
            )
        )
        return BudgetReservationOutcome.Reserved(
            transferKey = transferKey,
            allocatedCopies = copiesToReserve,
            remainingBudgetAfterReserve = nextRemaining
        )
    }

    /**
     * Commits a previously RESERVED handoff ONLY AFTER durable `CUSTODY_ACK` verification.
     * Idempotent if called more than once for the same transferKey.
     */
    suspend fun commitHandoffAfterCustodyAck(
        transferKey: String,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean = allocationMutex.withLock {
        database.withTransaction {
            val reservation = dao.getReservation(transferKey) ?: return@withTransaction false
            if (reservation.state == BudgetReservationStates.COMMITTED) return@withTransaction true
            if (reservation.state != BudgetReservationStates.RESERVED) return@withTransaction false

            val budget = dao.getBudget(reservation.messageKey) ?: return@withTransaction false
            val nextReserved = (budget.reservedBudget - reservation.reservedCopies).coerceAtLeast(0)
            dao.upsertBudget(
                budget.copy(
                    reservedBudget = nextReserved,
                    committedCopies = budget.committedCopies + reservation.reservedCopies,
                    updatedAtMs = nowMs
                )
            )
            dao.upsertReservation(
                reservation.copy(
                    state = BudgetReservationStates.COMMITTED,
                    updatedAtMs = nowMs
                )
            )
            true
        }
    }

    /**
     * Releases a RESERVED handoff after transport failure, disconnect, or timeout, returning the
     * reserved copies back to `remainingBudget` so a later retry or peer can use them.
     */
    suspend fun releaseReservationOnFailureOrExpiry(
        transferKey: String,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean = allocationMutex.withLock {
        database.withTransaction {
            val reservation = dao.getReservation(transferKey) ?: return@withTransaction false
            if (reservation.state != BudgetReservationStates.RESERVED) return@withTransaction false

            val budget = dao.getBudget(reservation.messageKey) ?: return@withTransaction false
            val strategy = runCatching { ReplicationStrategy.valueOf(budget.strategy) }
                .getOrDefault(config.strategy)
            val nextReserved = (budget.reservedBudget - reservation.reservedCopies).coerceAtLeast(0)
            val restoredRemaining = if (strategy == ReplicationStrategy.LEGACY_HOP_FLOOD) {
                budget.remainingBudget
            } else {
                (budget.remainingBudget + reservation.reservedCopies).coerceAtMost(budget.totalBudget)
            }
            dao.upsertBudget(
                budget.copy(
                    remainingBudget = restoredRemaining,
                    reservedBudget = nextReserved,
                    updatedAtMs = nowMs
                )
            )
            dao.upsertReservation(
                reservation.copy(
                    state = BudgetReservationStates.RELEASED,
                    updatedAtMs = nowMs
                )
            )
            true
        }
    }

    /**
     * Reconciles all expired or restart-abandoned RESERVED allocations back into remainingBudget.
     */
    suspend fun reconcileExpiredReservations(
        nowMs: Long = System.currentTimeMillis(),
        releaseAllActiveOnRestart: Boolean = false
    ): Int = allocationMutex.withLock {
        val targets = if (releaseAllActiveOnRestart) {
            dao.getActiveReservations()
        } else {
            dao.getExpiredReservations(nowMs)
        }
        var released = 0
        for (res in targets) {
            database.withTransaction {
                val current = dao.getReservation(res.transferKey) ?: return@withTransaction
                if (current.state != BudgetReservationStates.RESERVED) return@withTransaction
                val budget = dao.getBudget(current.messageKey) ?: return@withTransaction
                val strategy = runCatching { ReplicationStrategy.valueOf(budget.strategy) }
                    .getOrDefault(config.strategy)
                val nextReserved = (budget.reservedBudget - current.reservedCopies).coerceAtLeast(0)
                val restoredRemaining = if (strategy == ReplicationStrategy.LEGACY_HOP_FLOOD) {
                    budget.remainingBudget
                } else {
                    (budget.remainingBudget + current.reservedCopies).coerceAtMost(budget.totalBudget)
                }
                dao.upsertBudget(
                    budget.copy(
                        remainingBudget = restoredRemaining,
                        reservedBudget = nextReserved,
                        updatedAtMs = nowMs
                    )
                )
                dao.upsertReservation(
                    current.copy(
                        state = BudgetReservationStates.RELEASED,
                        updatedAtMs = nowMs
                    )
                )
                released++
            }
        }
        released
    }
}
