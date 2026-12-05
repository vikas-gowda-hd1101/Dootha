package com.example

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.example.core.ActiveSosState
import com.example.core.DhootaAppState
import com.example.core.DhootaMessage
import com.example.core.DhootaProtocol
import com.example.core.DhootaStateRepository
import com.example.core.HeldAlert
import com.example.core.LocationFix
import com.example.core.MAX_RELAY_HOPS
import com.example.core.MAX_WIRE_MESSAGE_BYTES
import com.example.core.MessageType
import com.example.core.NoOpTransportDiagnosticLogger
import com.example.core.SECURITY_PROTOCOL_VERSION
import com.example.core.SosPhase
import com.example.persistence.BudgetReservationStates
import com.example.persistence.CanonicalMessageKey
import com.example.persistence.DhootaDatabase
import com.example.persistence.MessageEntity
import com.example.persistence.MessageLifecycleStates
import com.example.persistence.ResponderFeedbackDeliveryStates
import com.example.routing.AntiSpamDecision
import com.example.routing.BoundedDiagnosticLogBuffer
import com.example.routing.BudgetReservationOutcome
import com.example.routing.CancellationAdmissionResult
import com.example.routing.CancellationLifecycleCoordinator
import com.example.routing.ClockConfidence
import com.example.routing.ClockConfidenceEvaluator
import com.example.routing.ControlledReplicationManager
import com.example.routing.DestinationAwareRoutingEngine
import com.example.routing.DestinationPolicyCatalog
import com.example.routing.FeedbackIngestionResult
import com.example.routing.ForwardingEvaluationContext
import com.example.routing.GatewaySubmissionRequest
import com.example.routing.GatewaySubmissionResult
import com.example.routing.LifecycleFreshnessState
import com.example.routing.LocationAvailabilityState
import com.example.routing.LocationCoalescingConfig
import com.example.routing.LocationUpdateCoordinator
import com.example.routing.LocationUpdateDecision
import com.example.routing.LocationUpdateSample
import com.example.routing.NotificationDecisionType
import com.example.routing.NotificationGateConfig
import com.example.routing.NotificationGateInput
import com.example.routing.NotificationGatePolicy
import com.example.routing.PeerRoutingProfile
import com.example.routing.RelayPathTracker
import com.example.routing.RelayTrailVerificationResult
import com.example.routing.ReplicationConfig
import com.example.routing.ReplicationStrategy
import com.example.routing.ResourceAndSpamGuard
import com.example.routing.ResourceLimitsConfig
import com.example.routing.ResponderFeedbackManager
import com.example.routing.ResponderFeedbackType
import com.example.routing.RoutingDecisionReason
import com.example.routing.UnprovisionedExitGatewayStub
import com.example.security.AuthorizedRecipientKey
import com.example.security.DestinationPolicies
import com.example.security.DeviceIdentity
import com.example.security.DeviceIdentityManager
import com.example.security.DhootaMessageSigner
import com.example.security.IdentityLoadResult
import com.example.security.JvmDeviceKeyBackend
import com.example.security.PeerTrustState
import com.example.security.ProtectedEmergencyPayload
import com.example.security.SignedEncryptedMessageResult
import com.example.ui.screens.CarrierHomeScreen
import com.example.ui.screens.SosScreen
import com.example.ui.theme.DhootaTheme
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * DHOOTA Milestone 4 — Controlled Relay, Destination-Aware Routing, Emergency Lifecycle,
 * Responder Feedback, Anti-Spam, Migration v3->v4, and Truthful UI Verification Suite
 * (35 required tests covering M4 Section P).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DhootaM4ControlledRelayAndLifecycleTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var context: Context
    private val openDbs = mutableListOf<DhootaDatabase>()
    private val tempDbFiles = mutableListOf<File>()

    private val baseNowMs = 1_750_000_000_000L

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        DhootaStateRepository.resetForTest(logger = NoOpTransportDiagnosticLogger)
    }

    @After
    fun tearDown() {
        DhootaStateRepository.resetForTest(logger = NoOpTransportDiagnosticLogger)
        openDbs.forEach { runCatching { it.close() } }
        openDbs.clear()
        tempDbFiles.forEach { file ->
            file.delete()
            File("${file.path}-wal").delete()
            File("${file.path}-shm").delete()
        }
        tempDbFiles.clear()
    }

    private fun newInMemoryDb(): DhootaDatabase =
        DhootaDatabase.createInMemory(context).also { openDbs.add(it) }

    private fun newPersistentDb(name: String): DhootaDatabase {
        val dbFile = context.getDatabasePath(name)
        tempDbFiles.add(dbFile)
        return DhootaDatabase.createPersistent(context, name).also { openDbs.add(it) }
    }

    private suspend fun createIdentity(
        db: DhootaDatabase = newInMemoryDb(),
        nowMs: Long = baseNowMs
    ): Pair<DeviceIdentityManager, DeviceIdentity> {
        val mgr = DeviceIdentityManager(db, JvmDeviceKeyBackend())
        val res = mgr.initializeIdentity(nowMs)
        assertTrue("Expected Ready identity, got $res", res is IdentityLoadResult.Ready)
        return mgr to (res as IdentityLoadResult.Ready).identity
    }

    private fun toRecipientKey(id: DeviceIdentity): AuthorizedRecipientKey =
        AuthorizedRecipientKey(
            nodeId = id.nodeId,
            signingKeyFingerprint = id.signingKeyFingerprint,
            encryptionPublicKeyBytes = id.encryptionPublicKeyBytes,
            encryptionKeyFingerprint = id.encryptionKeyFingerprint
        )

    private fun makeSignedSos(
        idMgr: DeviceIdentityManager,
        sosId: String = "sos_m4_001",
        policy: String = DestinationPolicies.COMMUNITY_ASSISTANCE,
        sentMs: Long = baseNowMs,
        ttlMs: Long = 3_600_000L,
        hops: Int = 0,
        eventSeq: Long = 1L
    ): DhootaMessage {
        val unsigned = DhootaMessage(
            v = SECURITY_PROTOCOL_VERSION,
            type = MessageType.SOS,
            sosId = sosId,
            senderId = idMgr.currentIdentityOrNull()!!.nodeId,
            name = "Asha",
            lat = 12.9716,
            lon = 77.5946,
            accM = 10f,
            fixTimeMs = sentMs - 2_000L,
            live = true,
            sentMs = sentMs,
            hops = hops,
            eventSeq = eventSeq,
            expiresAtMs = sentMs + ttlMs,
            destinationPolicy = policy
        )
        return DhootaMessageSigner.signOriginMessage(unsigned, idMgr, ttlMs = ttlMs)
    }

    // 1. Authorized destination prioritized over ordinary carrier relay
    @Test
    fun t01_destinationPolicy_authorizedDestinationPrioritizedOverCarrierRelay() = runBlocking {
        val (originMgr, originId) = createIdentity()
        val (_, recipientId) = createIdentity()
        val encRes = DhootaMessageSigner.createEncryptedSignedEmergencyMessage(
            type = MessageType.SOS,
            sosId = "sos_dest_1",
            eventSeq = 1L,
            sentMs = baseNowMs,
            payload = ProtectedEmergencyPayload("Victim", 12.9, 77.5, 8f, baseNowMs, true),
            recipients = listOf(toRecipientKey(recipientId)),
            identityManager = originMgr,
            destinationPolicy = DestinationPolicies.E2EE_AUTHORIZED_RECIPIENTS
        )
        assertTrue(encRes is SignedEncryptedMessageResult.Ready)
        val msg = (encRes as SignedEncryptedMessageResult.Ready).message

        // Even with remainingCopyBudget == 1 (wait phase), authorized destination gets direct delivery!
        val decision = DestinationAwareRoutingEngine.evaluateForwarding(
            ForwardingEvaluationContext(
                localNodeId = originId.nodeId,
                message = msg,
                peer = PeerRoutingProfile(
                    nodeId = recipientId.nodeId,
                    isConnected = true,
                    isAuthenticatedDevice = true,
                    trustState = PeerTrustState.TRUSTED_PEER,
                    carrierEnabled = false,
                    isAuthorizedEncryptionRecipient = true
                ),
                remainingCopyBudget = 1,
                strategy = ReplicationStrategy.SPRAY_AND_WAIT_BINARY
            )
        )
        assertTrue(decision.allowForward)
        assertTrue(decision.isDestinationDelivery)
        assertEquals(RoutingDecisionReason.AUTHORIZED_DESTINATION, decision.reason)
        assertEquals(1, decision.copiesToAllocate)
    }

    // 2. Missing destination encryption key fails closed without plaintext fallback
    @Test
    fun t02_destinationPolicy_missingEncryptionKeyFailsClosedNoPlaintextFallback() = runBlocking {
        val (originMgr, originId) = createIdentity()
        val noKeyRes = DhootaMessageSigner.createEncryptedSignedEmergencyMessage(
            type = MessageType.SOS,
            sosId = "sos_hc_failclosed",
            eventSeq = 1L,
            sentMs = baseNowMs,
            payload = ProtectedEmergencyPayload("Victim", 12.9, 77.5, 8f, baseNowMs, true),
            recipients = emptyList(),
            identityManager = originMgr,
            destinationPolicy = DestinationPolicies.AUTHORIZED_HEALTHCARE_RECIPIENT
        )
        assertTrue(noKeyRes is SignedEncryptedMessageResult.FailedClosed)

        val unencryptedStub = makeSignedSos(originMgr, policy = DestinationPolicies.AUTHORIZED_HEALTHCARE_RECIPIENT)
        val decision = DestinationAwareRoutingEngine.evaluateForwarding(
            ForwardingEvaluationContext(
                localNodeId = originId.nodeId,
                message = unencryptedStub,
                peer = PeerRoutingProfile(
                    nodeId = "peer_carrier_1",
                    isConnected = true,
                    isAuthenticatedDevice = true,
                    trustState = PeerTrustState.TRUSTED_PEER,
                    carrierEnabled = true
                ),
                remainingCopyBudget = 4,
                strategy = ReplicationStrategy.SPRAY_AND_WAIT_BINARY,
                destinationKeyProvisioned = false
            )
        )
        assertFalse(decision.allowForward)
        assertEquals(RoutingDecisionReason.DESTINATION_KEY_NOT_PROVISIONED, decision.reason)
    }

    // 3. Self-declared role ("Doctor", "ASHA") NEVER grants healthcare routing or alert privilege
    @Test
    fun t03_selfDeclaredRole_neverGrantsHealthcareDestinationOrAlertPrivilege() = runBlocking {
        val db = newInMemoryDb()
        val (originMgr, originId) = createIdentity(db)
        val (_, fakeDocId) = createIdentity()
        val encRes = DhootaMessageSigner.createEncryptedSignedEmergencyMessage(
            type = MessageType.SOS,
            sosId = "sos_self_role",
            eventSeq = 1L,
            sentMs = baseNowMs,
            payload = ProtectedEmergencyPayload("Victim", 12.9, 77.5, 8f, baseNowMs, true),
            recipients = listOf(toRecipientKey(fakeDocId)),
            identityManager = originMgr,
            destinationPolicy = DestinationPolicies.AUTHORIZED_HEALTHCARE_RECIPIENT
        )
        val msg = (encRes as SignedEncryptedMessageResult.Ready).message

        val decision = DestinationAwareRoutingEngine.evaluateForwarding(
            ForwardingEvaluationContext(
                localNodeId = originId.nodeId,
                message = msg,
                peer = PeerRoutingProfile(
                    nodeId = fakeDocId.nodeId,
                    isConnected = true,
                    isAuthenticatedDevice = true,
                    trustState = PeerTrustState.TRUSTED_PEER,
                    carrierEnabled = true,
                    isAuthorizedEncryptionRecipient = true,
                    hasVerifiedHealthcareCredential = false,
                    selfDeclaredRole = "Doctor / ASHA Worker"
                ),
                remainingCopyBudget = 1, // wait phase: only genuine authorized destination may receive
                strategy = ReplicationStrategy.SPRAY_AND_WAIT_BINARY
            )
        )
        assertFalse(decision.allowForward)
        assertFalse(decision.isDestinationDelivery)
        assertEquals(RoutingDecisionReason.BUDGET_EXHAUSTED, decision.reason)

        // Alert gate also denies healthcare emergency alert without verified healthcare credential
        val gate = NotificationGatePolicy(db)
        val alertDecision = gate.evaluateAndRecord(
            NotificationGateInput(
                sosId = "sos_self_role",
                originNodeId = originId.nodeId,
                messageId = msg.messageId!!,
                destinationPolicy = DestinationPolicies.AUTHORIZED_HEALTHCARE_RECIPIENT,
                originVerified = true,
                freshnessState = LifecycleFreshnessState.FRESH_CONFIRMED,
                isCancelled = false,
                localIsAuthorizedRecipient = true,
                localHasVerifiedHealthcareCredential = false,
                nowMs = baseNowMs
            )
        )
        assertFalse(alertDecision.playAlarmAndFullScreen)
        assertEquals(NotificationDecisionType.SHOW_MINIMAL_CARRIER_BADGE_ONLY, alertDecision.type)
    }

    // 4. Untrusted or unauthenticated peer NEVER receives forwarded emergency messages
    @Test
    fun t04_untrustedOrUnauthenticatedPeer_neverReceivesForwardedMessage() = runBlocking {
        val (originMgr, originId) = createIdentity()
        val msg = makeSignedSos(originMgr)

        val untrusted = DestinationAwareRoutingEngine.evaluateForwarding(
            ForwardingEvaluationContext(
                localNodeId = originId.nodeId,
                message = msg,
                peer = PeerRoutingProfile(
                    nodeId = "stranger_01",
                    isConnected = true,
                    isAuthenticatedDevice = true,
                    trustState = PeerTrustState.UNKNOWN_PEER,
                    carrierEnabled = true
                ),
                remainingCopyBudget = 4,
                strategy = ReplicationStrategy.SPRAY_AND_WAIT_BINARY
            )
        )
        assertFalse(untrusted.allowForward)
        assertEquals(RoutingDecisionReason.PEER_NOT_TRUSTED, untrusted.reason)

        val unauth = DestinationAwareRoutingEngine.evaluateForwarding(
            ForwardingEvaluationContext(
                localNodeId = originId.nodeId,
                message = msg,
                peer = PeerRoutingProfile(
                    nodeId = "peer_no_handshake",
                    isConnected = true,
                    isAuthenticatedDevice = false,
                    trustState = PeerTrustState.TRUSTED_PEER,
                    carrierEnabled = true
                ),
                remainingCopyBudget = 4,
                strategy = ReplicationStrategy.SPRAY_AND_WAIT_BINARY
            )
        )
        assertFalse(unauth.allowForward)
        assertEquals(RoutingDecisionReason.PEER_NOT_TRUSTED, unauth.reason)
    }

    // 5. Carrier opt-out is respected (CARRIER_NOT_ENABLED)
    @Test
    fun t05_carrierOptOut_rejectedWithCarrierNotEnabled() = runBlocking {
        val (originMgr, originId) = createIdentity()
        val msg = makeSignedSos(originMgr, policy = DestinationPolicies.GENERAL_CARRIER_RELAY)
        val decision = DestinationAwareRoutingEngine.evaluateForwarding(
            ForwardingEvaluationContext(
                localNodeId = originId.nodeId,
                message = msg,
                peer = PeerRoutingProfile(
                    nodeId = "peer_opted_out",
                    isConnected = true,
                    isAuthenticatedDevice = true,
                    trustState = PeerTrustState.TRUSTED_PEER,
                    carrierEnabled = false
                ),
                remainingCopyBudget = 4,
                strategy = ReplicationStrategy.SPRAY_AND_WAIT_BINARY
            )
        )
        assertFalse(decision.allowForward)
        assertEquals(RoutingDecisionReason.CARRIER_NOT_ENABLED, decision.reason)
    }

    // 6. Hop limit MAX_RELAY_HOPS (3) is strictly enforced
    @Test
    fun t06_hopLimit_strictlyEnforcedAtMaxRelayHops() = runBlocking {
        val (originMgr, originId) = createIdentity()
        val msgAtMaxHops = makeSignedSos(originMgr, hops = MAX_RELAY_HOPS)
        val decision = DestinationAwareRoutingEngine.evaluateForwarding(
            ForwardingEvaluationContext(
                localNodeId = originId.nodeId,
                message = msgAtMaxHops,
                peer = PeerRoutingProfile(
                    nodeId = "peer_hop_4",
                    isConnected = true,
                    isAuthenticatedDevice = true,
                    trustState = PeerTrustState.TRUSTED_PEER,
                    carrierEnabled = true
                ),
                remainingCopyBudget = 8,
                strategy = ReplicationStrategy.SPRAY_AND_WAIT_BINARY
            )
        )
        assertFalse(decision.allowForward)
        assertEquals(RoutingDecisionReason.MAX_HOPS_REACHED, decision.reason)
    }

    // 7. Binary Spray-and-Wait conserves copy budget across multi-hop handoffs on honest nodes
    @Test
    fun t07_sprayAndWaitBinary_conservesCopyBudgetAcrossMultiHopHandoffs() = runBlocking {
        val dbOrigin = newInMemoryDb()
        val dbCarrierA = newInMemoryDb()
        val originRep = ControlledReplicationManager(
            dbOrigin,
            ReplicationConfig(ReplicationStrategy.SPRAY_AND_WAIT_BINARY, initialCopyBudget = 4)
        )
        val carrierARep = ControlledReplicationManager(
            dbCarrierA,
            ReplicationConfig(ReplicationStrategy.SPRAY_AND_WAIT_BINARY, initialCopyBudget = 4)
        )

        val msgKey = "SOS|sos_budget|origin|1000"
        originRep.initializeBudgetIfAbsent(msgKey, "sos_budget", initialCopies = 4, nowMs = baseNowMs)

        // Origin (L=4) hands off floor(4/2) = 2 copies to Carrier A
        val res1 = originRep.reserveCopiesForHandoff(msgKey, "sos_budget", "carrierA", "$msgKey->carrierA", false, baseNowMs)
        assertTrue(res1 is BudgetReservationOutcome.Reserved)
        assertEquals(2, (res1 as BudgetReservationOutcome.Reserved).allocatedCopies)
        assertTrue(originRep.commitHandoffAfterCustodyAck("$msgKey->carrierA", baseNowMs + 100))

        // Carrier A receives allocated 2 copies; hands off 1 copy to Carrier B
        carrierARep.initializeBudgetIfAbsent(msgKey, "sos_budget", initialCopies = res1.allocatedCopies, nowMs = baseNowMs + 100)
        val res2 = carrierARep.reserveCopiesForHandoff(msgKey, "sos_budget", "carrierB", "$msgKey->carrierB", false, baseNowMs + 200)
        assertTrue(res2 is BudgetReservationOutcome.Reserved)
        assertEquals(1, (res2 as BudgetReservationOutcome.Reserved).allocatedCopies)
        assertTrue(carrierARep.commitHandoffAfterCustodyAck("$msgKey->carrierB", baseNowMs + 300))

        // Origin (now L=2) hands off 1 copy to Carrier C
        val res3 = originRep.reserveCopiesForHandoff(msgKey, "sos_budget", "carrierC", "$msgKey->carrierC", false, baseNowMs + 400)
        assertTrue(res3 is BudgetReservationOutcome.Reserved)
        assertEquals(1, (res3 as BudgetReservationOutcome.Reserved).allocatedCopies)
        assertTrue(originRep.commitHandoffAfterCustodyAck("$msgKey->carrierC", baseNowMs + 500))

        // Total copies held across honest nodes: Origin(1) + CarrierA(1) + CarrierB(1) + CarrierC(1) == 4!
        val originRem = originRep.getBudget(msgKey)!!.remainingBudget
        val carrierARem = carrierARep.getBudget(msgKey)!!.remainingBudget
        assertEquals(1, originRem)
        assertEquals(1, carrierARem)
        assertEquals(4, originRem + carrierARem + res2.allocatedCopies + res3.allocatedCopies)
    }

    // 8. Wait phase (L == 1) refuses carrier relay while still delivering to authorized destination
    @Test
    fun t08_waitPhase_refusesNonDestinationCarrierButDeliversToAuthorizedDestination() = runBlocking {
        val db = newInMemoryDb()
        val rep = ControlledReplicationManager(
            db,
            ReplicationConfig(ReplicationStrategy.SPRAY_AND_WAIT_BINARY, initialCopyBudget = 2)
        )
        val msgKey = "SOS|sos_wait|origin|1000"
        rep.initializeBudgetIfAbsent(msgKey, "sos_wait", initialCopies = 1, nowMs = baseNowMs)

        val carrierDenied = rep.reserveCopiesForHandoff(msgKey, "sos_wait", "carrierX", "$msgKey->carrierX", false, baseNowMs)
        assertTrue(carrierDenied is BudgetReservationOutcome.Denied)
        assertEquals(RoutingDecisionReason.BUDGET_EXHAUSTED, (carrierDenied as BudgetReservationOutcome.Denied).reason)

        val destAllowed = rep.reserveCopiesForHandoff(msgKey, "sos_wait", "authDest", "$msgKey->authDest", true, baseNowMs)
        assertTrue(destAllowed is BudgetReservationOutcome.Reserved)
        assertEquals(1, (destAllowed as BudgetReservationOutcome.Reserved).allocatedCopies)
    }

    // 9. Concurrent peer handoffs cannot double-allocate the same copy budget
    @Test
    fun t09_concurrentReservations_cannotDoubleAllocateCopyBudget() = runBlocking {
        val db = newInMemoryDb()
        val rep = ControlledReplicationManager(
            db,
            ReplicationConfig(ReplicationStrategy.SPRAY_AND_WAIT_BINARY, initialCopyBudget = 2)
        )
        val msgKey = "SOS|sos_race|origin|1000"
        rep.initializeBudgetIfAbsent(msgKey, "sos_race", initialCopies = 2, nowMs = baseNowMs)

        // With L=2, only ONE non-destination carrier can receive 1 copy; the other MUST be denied (wait phase L=1)
        val results = listOf("peerA", "peerB", "peerC").map { peer ->
            async {
                rep.reserveCopiesForHandoff(msgKey, "sos_race", peer, "$msgKey->$peer", false, baseNowMs)
            }
        }.awaitAll()

        val reservedCount = results.count { it is BudgetReservationOutcome.Reserved }
        val deniedCount = results.count { it is BudgetReservationOutcome.Denied }
        assertEquals(1, reservedCount)
        assertEquals(2, deniedCount)

        val budget = rep.getBudget(msgKey)!!
        assertEquals(1, budget.remainingBudget)
        assertEquals(1, budget.reservedBudget)
    }

    // 10. Copy-budget commit happens ONLY AFTER durable CUSTODY_ACK
    @Test
    fun t10_budgetCommit_onlyAfterDurableCustodyAck() = runBlocking {
        val db = newInMemoryDb()
        val rep = ControlledReplicationManager(
            db,
            ReplicationConfig(ReplicationStrategy.SPRAY_AND_WAIT_BINARY, initialCopyBudget = 4)
        )
        val msgKey = "SOS|sos_ack_commit|origin|1000"
        val transferKey = "$msgKey->peer1"
        rep.initializeBudgetIfAbsent(msgKey, "sos_ack_commit", 4, baseNowMs)

        val reserved = rep.reserveCopiesForHandoff(msgKey, "sos_ack_commit", "peer1", transferKey, false, baseNowMs)
        assertTrue(reserved is BudgetReservationOutcome.Reserved)

        // Before CUSTODY_ACK: committedCopies MUST still be 0, reservation MUST be RESERVED
        assertEquals(0, rep.getBudget(msgKey)!!.committedCopies)
        assertEquals(BudgetReservationStates.RESERVED, db.forwardingBudgetDao().getReservation(transferKey)!!.state)

        // After durable CUSTODY_ACK: committedCopies advances to 2 and reservedBudget drops to 0
        assertTrue(rep.commitHandoffAfterCustodyAck(transferKey, baseNowMs + 500))
        val afterCommit = rep.getBudget(msgKey)!!
        assertEquals(2, afterCommit.committedCopies)
        assertEquals(0, afterCommit.reservedBudget)
        assertEquals(2, afterCommit.remainingBudget)
        assertEquals(BudgetReservationStates.COMMITTED, db.forwardingBudgetDao().getReservation(transferKey)!!.state)
    }

    // 11. Failed/canceled/expired handoff releases reserved copies back into remainingBudget
    @Test
    fun t11_failedOrExpiredHandoff_releasesReservedCopiesForRetry() = runBlocking {
        val db = newInMemoryDb()
        val rep = ControlledReplicationManager(
            db,
            ReplicationConfig(ReplicationStrategy.SPRAY_AND_WAIT_BINARY, initialCopyBudget = 4, reservationTimeoutMs = 5_000L)
        )
        val msgKey = "SOS|sos_release|origin|1000"
        val transferKey = "$msgKey->peerFail"
        rep.initializeBudgetIfAbsent(msgKey, "sos_release", 4, baseNowMs)

        rep.reserveCopiesForHandoff(msgKey, "sos_release", "peerFail", transferKey, false, baseNowMs)
        assertEquals(2, rep.getBudget(msgKey)!!.remainingBudget)
        assertEquals(2, rep.getBudget(msgKey)!!.reservedBudget)

        assertTrue(rep.releaseReservationOnFailureOrExpiry(transferKey, baseNowMs + 1_000L))
        val restored = rep.getBudget(msgKey)!!
        assertEquals(4, restored.remainingBudget)
        assertEquals(0, restored.reservedBudget)
        assertEquals(BudgetReservationStates.RELEASED, db.forwardingBudgetDao().getReservation(transferKey)!!.state)

        // Retry after release succeeds cleanly
        val retryRes = rep.reserveCopiesForHandoff(msgKey, "sos_release", "peerFail", transferKey, false, baseNowMs + 2_000L)
        assertTrue(retryRes is BudgetReservationOutcome.Reserved)
    }

    // 12. Restart recovery reconciles abandoned RESERVED allocations back into remainingBudget
    @Test
    fun t12_restartRecovery_reconcilesAbandonedReservations() = runBlocking {
        val dbName = "m4_budget_restart.db"
        val db1 = newPersistentDb(dbName)
        val rep1 = ControlledReplicationManager(
            db1,
            ReplicationConfig(ReplicationStrategy.SPRAY_AND_WAIT_BINARY, initialCopyBudget = 4)
        )
        val msgKey = "SOS|sos_restart_b|origin|1000"
        rep1.initializeBudgetIfAbsent(msgKey, "sos_restart_b", 4, baseNowMs)
        rep1.reserveCopiesForHandoff(msgKey, "sos_restart_b", "peerCrash", "$msgKey->peerCrash", false, baseNowMs)
        db1.close()

        // Reopen database simulating process death & restart
        val db2 = DhootaDatabase.createPersistent(context, dbName).also { openDbs.add(it) }
        val rep2 = ControlledReplicationManager(db2)
        val releasedCount = rep2.reconcileExpiredReservations(nowMs = baseNowMs + 100L, releaseAllActiveOnRestart = true)
        assertEquals(1, releasedCount)
        val recovered = rep2.getBudget(msgKey)!!
        assertEquals(4, recovered.remainingBudget)
        assertEquals(0, recovered.reservedBudget)
    }

    // 13. Duplicate incoming message delivery NEVER inflates copy budget
    @Test
    fun t13_duplicateIncomingDelivery_neverIncreasesCopyBudget() = runBlocking {
        val db = newInMemoryDb()
        val rep = ControlledReplicationManager(
            db,
            ReplicationConfig(ReplicationStrategy.SPRAY_AND_WAIT_BINARY, initialCopyBudget = 4)
        )
        val msgKey = "SOS|sos_dup_budget|origin|1000"
        rep.initializeBudgetIfAbsent(msgKey, "sos_dup_budget", 2, baseNowMs)
        val dup = rep.initializeBudgetIfAbsent(msgKey, "sos_dup_budget", 8, baseNowMs + 1_000L)
        assertEquals(2, dup.totalBudget)
        assertEquals(2, dup.remainingBudget)
    }

    // 14. Verified relay path tracking records ONLY verified attestation chains and custody-confirmed hops
    @Test
    fun t14_relayPathTracking_recordsVerifiedChainedAttestationsAndCustodyHops() = runBlocking {
        val db = newInMemoryDb()
        val (originMgr, originId) = createIdentity()
        val (relay1Mgr, relay1Id) = createIdentity()
        val (relay2Mgr, relay2Id) = createIdentity()
        val tracker = RelayPathTracker(db)

        val originSos = makeSignedSos(originMgr, sosId = "sos_trail_1")
        val hop1Msg = DhootaMessageSigner.forwardWithRelayAttestation(originSos, 1, relay1Mgr, baseNowMs + 1_000L)
        val hop2Msg = DhootaMessageSigner.forwardWithRelayAttestation(hop1Msg, 2, relay2Mgr, baseNowMs + 2_000L)

        // Origin signature remains valid after two relay hops!
        assertTrue(DhootaMessageSigner.verifyOriginSignature(hop2Msg) is com.example.security.SignatureVerificationResult.Valid)

        val res = tracker.recordVerifiedAttestationChain(hop2Msg, "destNode")
        assertTrue(res is RelayTrailVerificationResult.Verified)
        assertEquals(2, (res as RelayTrailVerificationResult.Verified).hopCountRecorded)

        val trail = tracker.getVerifiedNodeTrail("sos_trail_1", originId.nodeId)
        assertEquals(listOf(originId.nodeId, relay1Id.nodeId, relay2Id.nodeId), trail)

        tracker.recordCustodyConfirmedHop("sos_trail_1", hop2Msg.messageId!!, relay2Id.nodeId, "destNode", 3, baseNowMs + 3_000L)
        val fullTrail = tracker.getVerifiedNodeTrail("sos_trail_1", originId.nodeId)
        assertEquals(listOf(originId.nodeId, relay1Id.nodeId, relay2Id.nodeId, "destNode"), fullTrail)
    }

    // 15. Forged or tampered relay attestation is rejected fail-closed and NEVER stored as verified
    @Test
    fun t15_forgedRelayAttestation_rejectedAndExcludedFromTrail() = runBlocking {
        val db = newInMemoryDb()
        val (originMgr, _) = createIdentity()
        val (relay1Mgr, _) = createIdentity()
        val tracker = RelayPathTracker(db)

        val originSos = makeSignedSos(originMgr, sosId = "sos_forged_att")
        val hop1Msg = DhootaMessageSigner.forwardWithRelayAttestation(originSos, 1, relay1Mgr, baseNowMs + 1_000L)
        val tampered = hop1Msg.copy(relayAttestation = hop1Msg.relayAttestation + "TAMPERED")

        val res = tracker.recordVerifiedAttestationChain(tampered, "destNode")
        assertTrue(res is RelayTrailVerificationResult.Rejected)
        assertTrue(tracker.getVerifiedTrailEvents("sos_forged_att").isEmpty())
    }

    // 16. Unverified send attempt NEVER appears in visible relay trail
    @Test
    fun t16_unverifiedSendAttempt_neverAppearsInVisibleTrail() = runBlocking {
        val db = newInMemoryDb()
        val tracker = RelayPathTracker(db)
        assertFalse(tracker.shouldExposeUnverifiedSendAttempt())
        assertTrue(tracker.getVerifiedTrailEvents("sos_unverified_only").isEmpty())
        assertEquals("", tracker.formatPiiFreeTrail("sos_unverified_only"))
    }

    // 17. Verified relay path trail contains ZERO PII (no victim name, coordinates, phone, medical notes)
    @Test
    fun t17_verifiedRelayTrail_containsZeroPii() = runBlocking {
        val db = newInMemoryDb()
        val (originMgr, originId) = createIdentity()
        val (relay1Mgr, _) = createIdentity()
        val tracker = RelayPathTracker(db)

        val sos = makeSignedSos(originMgr, sosId = "sos_nopii").copy(name = "Priya SecretName")
        val signedSos = DhootaMessageSigner.signOriginMessage(sos, originMgr)
        val hop1 = DhootaMessageSigner.forwardWithRelayAttestation(signedSos, 1, relay1Mgr, baseNowMs + 500L)
        tracker.recordVerifiedAttestationChain(hop1, "nodeDest")

        val formatted = tracker.formatPiiFreeTrail("sos_nopii", originId.nodeId)
        assertFalse(formatted.contains("Priya"))
        assertFalse(formatted.contains("SecretName"))
        assertFalse(formatted.contains("12.9716"))
        assertFalse(formatted.contains("77.5946"))
    }

    // 18. Notification gating separates carrier forwarding from emergency alerting
    @Test
    fun t18_notificationGate_carrierRelaySilentWhileAuthorizedRecipientAlerts() = runBlocking {
        val db = newInMemoryDb()
        val gate = NotificationGatePolicy(db)

        val carrierDecision = gate.evaluateAndRecord(
            NotificationGateInput(
                sosId = "sos_carrier_silent",
                originNodeId = "origin1",
                messageId = "msg1",
                destinationPolicy = DestinationPolicies.GENERAL_CARRIER_RELAY,
                originVerified = true,
                freshnessState = LifecycleFreshnessState.FRESH_CONFIRMED,
                isCancelled = false,
                nowMs = baseNowMs
            )
        )
        assertFalse(carrierDecision.playAlarmAndFullScreen)
        assertEquals(NotificationDecisionType.SHOW_MINIMAL_CARRIER_BADGE_ONLY, carrierDecision.type)

        val e2eeRecipientDecision = gate.evaluateAndRecord(
            NotificationGateInput(
                sosId = "sos_e2ee_recipient",
                originNodeId = "origin1",
                messageId = "msg2",
                destinationPolicy = DestinationPolicies.E2EE_AUTHORIZED_RECIPIENTS,
                originVerified = true,
                freshnessState = LifecycleFreshnessState.FRESH_CONFIRMED,
                isCancelled = false,
                localIsAuthorizedRecipient = true,
                nowMs = baseNowMs
            )
        )
        assertTrue(e2eeRecipientDecision.playAlarmAndFullScreen)
        assertEquals(NotificationDecisionType.SHOW_EMERGENCY_ALERT, e2eeRecipientDecision.type)
    }

    // 19. Notification deduplication persists in Room across retries and restarts
    @Test
    fun t19_notificationDeduplication_persistsAcrossRestart() = runBlocking {
        val dbName = "m4_notif_dedupe.db"
        val db1 = newPersistentDb(dbName)
        val gate1 = NotificationGatePolicy(db1)
        val input = NotificationGateInput(
            sosId = "sos_dedupe_1",
            originNodeId = "originA",
            messageId = "msg_1",
            destinationPolicy = DestinationPolicies.COMMUNITY_ASSISTANCE,
            originVerified = true,
            freshnessState = LifecycleFreshnessState.FRESH_CONFIRMED,
            isCancelled = false,
            localIsAuthorizedCommunityHelper = true,
            userAlertsConsented = true,
            nowMs = baseNowMs
        )
        val first = gate1.evaluateAndRecord(input)
        assertEquals(NotificationDecisionType.SHOW_EMERGENCY_ALERT, first.type)
        db1.close()

        val db2 = DhootaDatabase.createPersistent(context, dbName).also { openDbs.add(it) }
        val gate2 = NotificationGatePolicy(db2)
        val second = gate2.evaluateAndRecord(input.copy(messageId = "msg_1_retry", nowMs = baseNowMs + 5_000L))
        assertFalse(second.playAlarmAndFullScreen)
        assertEquals(NotificationDecisionType.SUPPRESS_DUPLICATE, second.type)
    }

    // 20. Per-origin and global alert rate limits suppress alert storms
    @Test
    fun t20_notificationRateLimits_suppressOriginAndGlobalAlertStorms() = runBlocking {
        val db = newInMemoryDb()
        val gate = NotificationGatePolicy(
            db,
            NotificationGateConfig(maxAlertsPerOriginInWindow = 2, maxGlobalAlertsInWindow = 3, rateWindowMs = 60_000L)
        )
        fun input(sosId: String, origin: String) = NotificationGateInput(
            sosId = sosId,
            originNodeId = origin,
            messageId = "m_$sosId",
            destinationPolicy = DestinationPolicies.LOCAL_EMERGENCY_BROADCAST,
            originVerified = true,
            freshnessState = LifecycleFreshnessState.FRESH_CONFIRMED,
            isCancelled = false,
            userAlertsConsented = true,
            nowMs = baseNowMs
        )

        assertEquals(NotificationDecisionType.SHOW_EMERGENCY_ALERT, gate.evaluateAndRecord(input("s1", "orig1")).type)
        assertEquals(NotificationDecisionType.SHOW_EMERGENCY_ALERT, gate.evaluateAndRecord(input("s2", "orig1")).type)
        // 3rd alert from same origin hits per-origin cap
        assertEquals(NotificationDecisionType.SUPPRESS_RATE_LIMITED, gate.evaluateAndRecord(input("s3", "orig1")).type)
        // 1st alert from second origin succeeds (global count = 3)
        assertEquals(NotificationDecisionType.SHOW_EMERGENCY_ALERT, gate.evaluateAndRecord(input("s4", "orig2")).type)
        // Next alert from third origin hits global cap
        assertEquals(NotificationDecisionType.SUPPRESS_RATE_LIMITED, gate.evaluateAndRecord(input("s5", "orig3")).type)
    }

    // 21. Unverified, cancelled, expired, clock-uncertain, and opted-out alerts are suppressed
    @Test
    fun t21_notificationGate_suppressesUnverifiedCancelledExpiredUncertainAndOptedOut() = runBlocking {
        val db = newInMemoryDb()
        val gate = NotificationGatePolicy(db)
        val base = NotificationGateInput(
            sosId = "s_base",
            originNodeId = "orig",
            messageId = "m_base",
            destinationPolicy = DestinationPolicies.LOCAL_EMERGENCY_BROADCAST,
            originVerified = true,
            freshnessState = LifecycleFreshnessState.FRESH_CONFIRMED,
            isCancelled = false,
            userAlertsConsented = true,
            nowMs = baseNowMs
        )
        assertEquals(NotificationDecisionType.SUPPRESS_UNVERIFIED, gate.evaluateAndRecord(base.copy(sosId = "u1", originVerified = false)).type)
        assertEquals(NotificationDecisionType.SUPPRESS_CANCELLED, gate.evaluateAndRecord(base.copy(sosId = "c1", isCancelled = true)).type)
        assertEquals(NotificationDecisionType.SUPPRESS_EXPIRED_OR_UNCERTAIN, gate.evaluateAndRecord(base.copy(sosId = "e1", freshnessState = LifecycleFreshnessState.EXPIRED)).type)
        assertEquals(NotificationDecisionType.SUPPRESS_EXPIRED_OR_UNCERTAIN, gate.evaluateAndRecord(base.copy(sosId = "q1", freshnessState = LifecycleFreshnessState.EXPIRY_UNCERTAIN_QUARANTINED)).type)
        assertEquals(NotificationDecisionType.SUPPRESS_USER_OPTED_OUT, gate.evaluateAndRecord(base.copy(sosId = "o1", userAlertsConsented = false)).type)
    }

    // 22. ClockConfidenceEvaluator confirms FRESH_CONFIRMED under valid origin TTL and monotonic elapsed time
    @Test
    fun t22_clockConfidence_confirmsFreshWhenBothOriginAndMonotonicTtlValid() {
        val res = ClockConfidenceEvaluator.evaluate(
            originSentMs = baseNowMs,
            originExpiresAtMs = baseNowMs + 3_600_000L,
            nowWallMs = baseNowMs + 60_000L,
            localReceiveWallMs = baseNowMs + 5_000L,
            localReceiveElapsedRealtimeMs = 100_000L,
            nowElapsedRealtimeMs = 155_000L,
            rebootedSinceReceipt = false,
            localClockConfidence = ClockConfidence.CONFIDENT
        )
        assertEquals(LifecycleFreshnessState.FRESH_CONFIRMED, res.freshnessState)
        assertEquals(ClockConfidence.CONFIDENT, res.clockConfidence)
        assertTrue(res.remainingLocalCarryMs > 0L)
    }

    // 23. ClockConfidenceEvaluator expires message when origin expiry passes OR monotonic carry TTL is exceeded
    @Test
    fun t23_clockConfidence_expiresOnWallExpiryOrMonotonicCarryExhaustion() {
        val wallExpired = ClockConfidenceEvaluator.evaluate(
            originSentMs = baseNowMs,
            originExpiresAtMs = baseNowMs + 60_000L,
            nowWallMs = baseNowMs + 120_000L,
            localReceiveWallMs = baseNowMs + 1_000L
        )
        assertEquals(LifecycleFreshnessState.EXPIRED, wallExpired.freshnessState)

        // Even if device wall clock is turned BACKWARD, monotonic elapsedRealtime still expires it!
        val monotonicExpired = ClockConfidenceEvaluator.evaluate(
            originSentMs = baseNowMs,
            originExpiresAtMs = baseNowMs + 60_000L,
            nowWallMs = baseNowMs + 10_000L,
            localReceiveWallMs = baseNowMs + 5_000L,
            localReceiveElapsedRealtimeMs = 50_000L,
            nowElapsedRealtimeMs = 50_000L + 65_000L,
            rebootedSinceReceipt = false
        )
        assertEquals(LifecycleFreshnessState.EXPIRED, monotonicExpired.freshnessState)
    }

    // 24. Offline clock skew quarantines as EXPIRY_UNCERTAIN_QUARANTINED and handles reboot safely
    @Test
    fun t24_clockConfidence_quarantinesOfflineSkewAndHandlesRebootSafely() {
        // Origin clock 2 hours ahead of local wall clock -> quarantined, NOT falsely fresh or silently dropped
        val skewed = ClockConfidenceEvaluator.evaluate(
            originSentMs = baseNowMs + 2L * 3_600_000L,
            originExpiresAtMs = baseNowMs + 6L * 3_600_000L,
            nowWallMs = baseNowMs,
            localReceiveWallMs = baseNowMs
        )
        assertEquals(LifecycleFreshnessState.EXPIRY_UNCERTAIN_QUARANTINED, skewed.freshnessState)
        assertEquals(ClockConfidence.UNCERTAIN_OFFLINE_DRIFT, skewed.clockConfidence)

        // After device reboot (elapsedRealtime resets to smaller value), evaluator handles cleanly without crash
        val afterReboot = ClockConfidenceEvaluator.evaluate(
            originSentMs = baseNowMs,
            originExpiresAtMs = baseNowMs + 3_600_000L,
            nowWallMs = baseNowMs + 300_000L,
            localReceiveWallMs = baseNowMs + 10_000L,
            localReceiveElapsedRealtimeMs = 900_000L,
            nowElapsedRealtimeMs = 15_000L, // reset after reboot
            rebootedSinceReceipt = true
        )
        assertEquals(LifecycleFreshnessState.FRESH_CONFIRMED, afterReboot.freshnessState)
        assertTrue(afterReboot.rebootedSinceReceipt)
    }

    // 25. CANCEL arriving BEFORE SOS creates durable tombstone and blocks later SOS
    @Test
    fun t25_cancellation_cancelBeforeSosBlocksLaterSos() = runBlocking {
        val db = newInMemoryDb()
        val (originMgr, originId) = createIdentity(db)
        val cancelCoord = CancellationLifecycleCoordinator(db)

        val cancelMsg = DhootaMessageSigner.signOriginMessage(
            DhootaMessage(
                v = SECURITY_PROTOCOL_VERSION,
                type = MessageType.CANCEL,
                sosId = "sos_cancel_first",
                senderId = originId.nodeId,
                name = "",
                sentMs = baseNowMs,
                eventSeq = 2L,
                destinationPolicy = DestinationPolicies.LOCAL_EMERGENCY_BROADCAST
            ),
            originMgr
        )
        val res = cancelCoord.admitAuthenticatedCancel(cancelMsg, baseNowMs)
        assertTrue(res is CancellationAdmissionResult.AcceptedAndCancelled)
        assertTrue(cancelCoord.isCancelled("sos_cancel_first"))

        // Later SOS evaluation sees isCancelled == true and blocks forwarding
        val lateSos = makeSignedSos(originMgr, sosId = "sos_cancel_first", eventSeq = 1L)
        val routingDecision = DestinationAwareRoutingEngine.evaluateForwarding(
            ForwardingEvaluationContext(
                localNodeId = "carrier1",
                message = lateSos,
                peer = PeerRoutingProfile("carrier2", true, true, PeerTrustState.TRUSTED_PEER, true),
                remainingCopyBudget = 4,
                strategy = ReplicationStrategy.SPRAY_AND_WAIT_BINARY,
                isCancelled = cancelCoord.isCancelled("sos_cancel_first")
            )
        )
        assertFalse(routingDecision.allowForward)
        assertEquals(RoutingDecisionReason.MESSAGE_CANCELLED, routingDecision.reason)
    }

    // 26. CANCEL arriving DURING relay suppresses SOS forwarding while propagating CANCEL
    @Test
    fun t26_cancellation_duringRelayStopsSosAndPropagatesCancel() = runBlocking {
        val db = newInMemoryDb()
        val (originMgr, originId) = createIdentity(db)
        val cancelCoord = CancellationLifecycleCoordinator(db)
        val cancelMsg = DhootaMessageSigner.signOriginMessage(
            DhootaMessage(
                v = SECURITY_PROTOCOL_VERSION,
                type = MessageType.CANCEL,
                sosId = "sos_mid_relay",
                senderId = originId.nodeId,
                name = "",
                sentMs = baseNowMs + 10_000L,
                eventSeq = 3L,
                destinationPolicy = DestinationPolicies.LOCAL_EMERGENCY_BROADCAST
            ),
            originMgr
        )
        val admitted = cancelCoord.admitAuthenticatedCancel(cancelMsg, baseNowMs + 10_000L)
        assertTrue(admitted is CancellationAdmissionResult.AcceptedAndCancelled)
        assertTrue((admitted as CancellationAdmissionResult.AcceptedAndCancelled).propagateToPeers)

        // CANCEL itself STILL propagates even when isCancelled == true and remainingCopyBudget == 0
        val cancelForward = DestinationAwareRoutingEngine.evaluateForwarding(
            ForwardingEvaluationContext(
                localNodeId = "carrier1",
                message = cancelMsg,
                peer = PeerRoutingProfile("carrier2", true, true, PeerTrustState.TRUSTED_PEER, true),
                remainingCopyBudget = 0,
                strategy = ReplicationStrategy.SPRAY_AND_WAIT_BINARY,
                isCancelled = true
            )
        )
        assertTrue(cancelForward.allowForward)
        assertEquals(RoutingDecisionReason.ELIGIBLE_CARRIER, cancelForward.reason)
    }

    // 27. CANCEL tombstone survives database/process restart
    @Test
    fun t27_cancellation_tombstoneSurvivesRestart() = runBlocking {
        val dbName = "m4_cancel_restart.db"
        val db1 = newPersistentDb(dbName)
        val (originMgr, originId) = createIdentity()
        val cancelCoord1 = CancellationLifecycleCoordinator(db1)
        val cancelMsg = DhootaMessageSigner.signOriginMessage(
            DhootaMessage(
                v = SECURITY_PROTOCOL_VERSION,
                type = MessageType.CANCEL,
                sosId = "sos_survive_cancel",
                senderId = originId.nodeId,
                name = "",
                sentMs = baseNowMs,
                eventSeq = 5L,
                destinationPolicy = DestinationPolicies.LOCAL_EMERGENCY_BROADCAST
            ),
            originMgr
        )
        cancelCoord1.admitAuthenticatedCancel(cancelMsg, baseNowMs)
        db1.close()

        val db2 = DhootaDatabase.createPersistent(context, dbName).also { openDbs.add(it) }
        val cancelCoord2 = CancellationLifecycleCoordinator(db2)
        assertTrue(cancelCoord2.isCancelled("sos_survive_cancel"))
    }

    // 28. CANCEL propagates across multiple hops even if original SOS has expired
    @Test
    fun t28_cancellation_propagatesEvenWhenOriginalSosExpired() = runBlocking {
        val (originMgr, originId) = createIdentity()
        val cancelMsg = DhootaMessageSigner.signOriginMessage(
            DhootaMessage(
                v = SECURITY_PROTOCOL_VERSION,
                type = MessageType.CANCEL,
                sosId = "sos_expired_cancel",
                senderId = originId.nodeId,
                name = "",
                sentMs = baseNowMs,
                hops = 2,
                eventSeq = 4L,
                destinationPolicy = DestinationPolicies.LOCAL_EMERGENCY_BROADCAST
            ),
            originMgr
        )
        val decision = DestinationAwareRoutingEngine.evaluateForwarding(
            ForwardingEvaluationContext(
                localNodeId = "carrier2",
                message = cancelMsg,
                peer = PeerRoutingProfile("carrier3", true, true, PeerTrustState.TRUSTED_PEER, true),
                remainingCopyBudget = 1,
                strategy = ReplicationStrategy.SPRAY_AND_WAIT_BINARY,
                isCancelled = true,
                freshnessState = LifecycleFreshnessState.EXPIRED // Even if SOS expired!
            )
        )
        assertTrue(decision.allowForward)
        assertEquals(RoutingDecisionReason.ELIGIBLE_CARRIER, decision.reason)
    }

    // 29. Cross-origin CANCEL is REJECTED fail-closed; valid CANCEL supersedes older UPDATE
    @Test
    fun t29_cancellation_blocksCrossOriginCancelAndSupersedesOlderUpdate() = runBlocking {
        val db = newInMemoryDb()
        val (victimMgr, victimId) = createIdentity()
        val (attackerMgr, attackerId) = createIdentity()
        val cancelCoord = CancellationLifecycleCoordinator(db)

        // Seed existing SOS record owned by victimId
        db.replayProtectionDao().upsertSosSequence(
            com.example.persistence.SosSequenceEntity(
                sosId = "sos_victim_owned",
                originNodeId = victimId.nodeId,
                latestAcceptedSeq = 2L,
                latestEventTimestampMs = baseNowMs,
                cancelled = false,
                updatedAtMs = baseNowMs
            )
        )

        // Attacker tries to cancel victim's SOS
        val attackerCancel = DhootaMessageSigner.signOriginMessage(
            DhootaMessage(
                v = SECURITY_PROTOCOL_VERSION,
                type = MessageType.CANCEL,
                sosId = "sos_victim_owned",
                senderId = attackerId.nodeId,
                name = "",
                sentMs = baseNowMs + 1_000L,
                eventSeq = 3L,
                destinationPolicy = DestinationPolicies.LOCAL_EMERGENCY_BROADCAST
            ),
            attackerMgr
        )
        val rejected = cancelCoord.admitAuthenticatedCancel(attackerCancel, baseNowMs + 1_000L)
        assertTrue(rejected is CancellationAdmissionResult.Rejected)
        assertEquals("CROSS_ORIGIN_CANCEL_REJECTED", (rejected as CancellationAdmissionResult.Rejected).code)
        assertFalse(cancelCoord.isCancelled("sos_victim_owned"))

        // Victim's own CANCEL succeeds even with lower seq than older UPDATE if sent genuinely
        val victimCancel = DhootaMessageSigner.signOriginMessage(
            DhootaMessage(
                v = SECURITY_PROTOCOL_VERSION,
                type = MessageType.CANCEL,
                sosId = "sos_victim_owned",
                senderId = victimId.nodeId,
                name = "",
                sentMs = baseNowMs + 2_000L,
                eventSeq = 3L,
                destinationPolicy = DestinationPolicies.LOCAL_EMERGENCY_BROADCAST
            ),
            victimMgr
        )
        val accepted = cancelCoord.admitAuthenticatedCancel(victimCancel, baseNowMs + 2_000L)
        assertTrue(accepted is CancellationAdmissionResult.AcceptedAndCancelled)
        assertTrue(cancelCoord.isCancelled("sos_victim_owned"))
    }

    // 30. Location coalescing suppresses rapid GPS jitter, preserves live upgrade, and enforces rate limit
    @Test
    fun t30_locationUpdates_coalescingLiveUpgradeAndRateLimit() {
        val coord = LocationUpdateCoordinator(
            LocationCoalescingConfig(
                minUpdateIntervalMs = 15_000L,
                minDisplacementMeters = 10.0,
                maxUpdatesPerWindow = 3,
                rateWindowMs = 60_000L
            )
        )
        val sosId = "sos_loc_1"
        val first = coord.evaluateOutgoingUpdate(
            sosId,
            LocationUpdateSample(12.9716, 77.5946, 25f, baseNowMs - 10_000L, live = false, LocationAvailabilityState.LAST_KNOWN_FIX),
            baseNowMs
        )
        assertTrue(first is LocationUpdateDecision.Emit)

        // Identical sample -> duplicate skipped
        val dup = coord.evaluateOutgoingUpdate(
            sosId,
            LocationUpdateSample(12.9716, 77.5946, 25f, baseNowMs - 10_000L, live = false, LocationAvailabilityState.LAST_KNOWN_FIX),
            baseNowMs + 2_000L
        )
        assertTrue(dup is LocationUpdateDecision.DuplicateSkip)

        // Small jitter 2 seconds later -> coalesced skip
        val jitter = coord.evaluateOutgoingUpdate(
            sosId,
            LocationUpdateSample(12.971605, 77.594605, 22f, baseNowMs + 2_000L, live = false, LocationAvailabilityState.LAST_KNOWN_FIX),
            baseNowMs + 3_000L
        )
        assertTrue(jitter is LocationUpdateDecision.CoalescedSkip)

        // Upgrade from last-known -> LIVE fix immediately emits!
        val upgraded = coord.evaluateOutgoingUpdate(
            sosId,
            LocationUpdateSample(12.97161, 77.59461, 8f, baseNowMs + 4_000L, live = true, LocationAvailabilityState.LIVE_FIX),
            baseNowMs + 4_000L
        )
        assertTrue(upgraded is LocationUpdateDecision.Emit)
        assertTrue((upgraded as LocationUpdateDecision.Emit).sample.live)

        // 3rd emit after minUpdateInterval succeeds
        val third = coord.evaluateOutgoingUpdate(
            sosId,
            LocationUpdateSample(12.9720, 77.5950, 7f, baseNowMs + 20_000L, live = true, LocationAvailabilityState.LIVE_FIX),
            baseNowMs + 20_000L
        )
        assertTrue(third is LocationUpdateDecision.Emit)

        // 4th emit inside 60s window hits maxUpdatesPerWindow == 3
        val fourth = coord.evaluateOutgoingUpdate(
            sosId,
            LocationUpdateSample(12.9730, 77.5960, 7f, baseNowMs + 36_000L, live = true, LocationAvailabilityState.LIVE_FIX),
            baseNowMs + 36_000L
        )
        assertTrue(fourth is LocationUpdateDecision.RateLimitedSkip)
    }

    // 31. Unavailable location never fabricates coordinates; older UPDATE never overwrites newer fix
    @Test
    fun t31_locationUpdates_unavailableNeverFabricatesAndOutOfOrderRejected() {
        val coord = LocationUpdateCoordinator()
        val unavail = coord.evaluateOutgoingUpdate(
            "sos_noloc",
            LocationUpdateSample(null, null, null, null, false, LocationAvailabilityState.UNAVAILABLE_NO_PERMISSION),
            baseNowMs
        )
        assertTrue(unavail is LocationUpdateDecision.UnavailableKeepSosActive)

        // Receiver-side ordering rejects older eventSeq
        assertFalse(
            coord.isNewerAcceptedLocationUpdate(
                incomingEventSeq = 2L,
                incomingSentMs = baseNowMs + 5_000L,
                incomingFixTimeMs = baseNowMs + 4_000L,
                currentLatestEventSeq = 4L,
                currentLatestSentMs = baseNowMs + 10_000L,
                currentLatestFixTimeMs = baseNowMs + 9_000L
            )
        )
        assertTrue(
            coord.isNewerAcceptedLocationUpdate(
                incomingEventSeq = 5L,
                incomingSentMs = baseNowMs + 12_000L,
                incomingFixTimeMs = baseNowMs + 11_000L,
                currentLatestEventSeq = 4L,
                currentLatestSentMs = baseNowMs + 10_000L,
                currentLatestFixTimeMs = baseNowMs + 9_000L
            )
        )
    }

    // 32. Responder feedback is separate from CUSTODY_ACK, signed, persisted, idempotent, and truthfully worded
    @Test
    fun t32_responderFeedback_durableSignedIdempotentSurvivesDisconnectAndTruthfulWording() = runBlocking {
        val dbResponder = newInMemoryDb()
        val dbCarrier = newInMemoryDb()
        val dbOrigin = newInMemoryDb()
        val (responderMgr, _) = createIdentity(dbResponder)
        val (_, originId) = createIdentity(dbOrigin)

        val responderFbMgr = ResponderFeedbackManager(dbResponder)
        val carrierFbMgr = ResponderFeedbackManager(dbCarrier)
        val originFbMgr = ResponderFeedbackManager(dbOrigin)

        // Responder creates signed ASSISTANCE_ACCEPTED feedback while origin is offline
        val (signedMsg, savedEntity) = responderFbMgr.createAndPersistFeedback(
            sosId = "sos_fb_1",
            originNodeId = originId.nodeId,
            feedbackType = ResponderFeedbackType.ASSISTANCE_ACCEPTED,
            responderDisplayName = "Rohan",
            identityManager = responderMgr,
            eventSeq = 1L,
            nowMs = baseNowMs
        )
        assertEquals(MessageType.GOING, signedMsg.type)
        assertEquals(ResponderFeedbackType.ASSISTANCE_ACCEPTED.name, signedMsg.feedbackType)
        assertEquals(ResponderFeedbackDeliveryStates.QUEUED, savedEntity.deliveryState)
        assertEquals(1, responderFbMgr.getPendingFeedbackForRelay(baseNowMs + 100L).size)

        // Intermediate carrier stores it in QUEUED state for return relay
        val carrierIngest = carrierFbMgr.ingestIncomingFeedback(signedMsg, "carrierNode", originId.nodeId, baseNowMs + 500L)
        assertTrue(carrierIngest is FeedbackIngestionResult.Persisted)
        assertFalse((carrierIngest as FeedbackIngestionResult.Persisted).deliveredToOrigin)
        assertEquals(1, carrierFbMgr.getPendingFeedbackForRelay(baseNowMs + 600L).size)

        // Origin reconnects and receives it -> DELIVERED_TO_ORIGIN; duplicate is idempotent
        val originIngest1 = originFbMgr.ingestIncomingFeedback(signedMsg, originId.nodeId, originId.nodeId, baseNowMs + 1_000L)
        assertTrue(originIngest1 is FeedbackIngestionResult.Persisted)
        assertTrue((originIngest1 as FeedbackIngestionResult.Persisted).deliveredToOrigin)
        assertFalse(originIngest1.duplicateIgnored)

        val originIngest2 = originFbMgr.ingestIncomingFeedback(signedMsg, originId.nodeId, originId.nodeId, baseNowMs + 1_500L)
        assertTrue(originIngest2 is FeedbackIngestionResult.Persisted)
        assertTrue((originIngest2 as FeedbackIngestionResult.Persisted).duplicateIgnored)
        assertEquals(1, originFbMgr.getFeedbackForSos("sos_fb_1").size)

        // Verify truthful UI wording NEVER claims "Help is on the way" or "Help is coming"
        for (fbType in ResponderFeedbackType.entries) {
            val copy = ResponderFeedbackManager.truthfulStatusText(fbType, "Rohan")
            assertFalse("Copy must never say 'Help is on the way': $copy", copy.contains("Help is on the way", ignoreCase = true))
            assertFalse("Copy must never say 'Help is coming': $copy", copy.contains("Help is coming", ignoreCase = true))
            assertTrue("Copy must explicitly state unverified scope: $copy", copy.contains("unverified", ignoreCase = true))
        }
    }

    // 33. Unprovisioned Exit Gateway stub always returns DisabledInCurrentMilestone with zero external transmission
    @Test
    fun t33_exitGatewayStub_disabledInM4WithZeroExternalTransmission() = runBlocking {
        val stub = UnprovisionedExitGatewayStub()
        assertFalse(stub.config.enabled)
        assertFalse(stub.config.externalDispatchAllowed)
        val result = stub.submitEncryptedEnvelope(
            GatewaySubmissionRequest(
                sosId = "sos_gw_1",
                messageId = "msg_gw_1",
                originNodeId = "orig_1",
                destinationPolicy = DestinationPolicies.EXIT_GATEWAY,
                signedEnvelopeJson = "{}",
                createdAtMs = baseNowMs
            )
        )
        assertTrue(result is GatewaySubmissionResult.DisabledInCurrentMilestone)
        assertFalse(DestinationPolicyCatalog.specFor(DestinationPolicies.EXIT_GATEWAY)!!.enabledInM4)
    }

    // 34. Anti-spam resource controls enforce bounds and NEVER evict active non-expired SOS
    @Test
    fun t34_antiSpamAndResourceLimits_boundedAndProtectsActiveSos() = runBlocking {
        val db = newInMemoryDb()
        val guard = ResourceAndSpamGuard(
            db,
            ResourceLimitsConfig(
                maxStoredMessages = 2,
                maxPeerTransfersPerWindow = 2,
                maxOriginEventsPerWindow = 2,
                rateWindowMs = 60_000L
            )
        )

        // Oversized wire payload & oversized attestation rejected
        assertTrue(guard.checkWireAndAttestationBounds(MAX_WIRE_MESSAGE_BYTES + 1, null) is AntiSpamDecision.Rejected)
        assertTrue(guard.checkWireAndAttestationBounds(512, "x".repeat(3_000)) is AntiSpamDecision.Rejected)
        assertTrue(guard.checkWireAndAttestationBounds(512, "a;b;c;d;e") is AntiSpamDecision.Rejected)

        // Per-origin & per-peer rate limits
        assertEquals(AntiSpamDecision.Allowed, guard.checkAndRecordOriginEventRate("orig1", "s1", baseNowMs))
        assertEquals(AntiSpamDecision.Allowed, guard.checkAndRecordOriginEventRate("orig1", "s2", baseNowMs + 100))
        assertTrue(guard.checkAndRecordOriginEventRate("orig1", "s3", baseNowMs + 200) is AntiSpamDecision.Rejected)

        assertEquals(AntiSpamDecision.Allowed, guard.checkAndRecordPeerTransferRate("peer1", "s1", baseNowMs))
        assertEquals(AntiSpamDecision.Allowed, guard.checkAndRecordPeerTransferRate("peer1", "s2", baseNowMs + 100))
        assertTrue(guard.checkAndRecordPeerTransferRate("peer1", "s3", baseNowMs + 200) is AntiSpamDecision.Rejected)

        // Safe storage eviction: insert 2 active non-expired SOS + 1 expired SOS; only expired SOS is evicted!
        fun msgRow(key: String, sosId: String, expiresAt: Long, state: String) = MessageEntity(
            messageKey = key, sosId = sosId, messageType = MessageType.SOS.name,
            originNodeId = "orig", immediateSenderNodeId = null, createdAtMs = baseNowMs,
            expiresAtMs = expiresAt, hopCount = 0, maxHopCount = 3,
            encryptedPayloadBlob = byteArrayOf(1), payloadIv = byteArrayOf(2),
            payloadIntegrityHash = "h_$key", receivedAtMs = baseNowMs,
            lifecycleState = state, isOwnMessage = false
        )
        db.messageDao().upsert(msgRow("k_active1", "s_a1", baseNowMs + 60_000L, MessageLifecycleStates.ACTIVE_INCOMING))
        db.messageDao().upsert(msgRow("k_active2", "s_a2", baseNowMs + 60_000L, MessageLifecycleStates.ACTIVE_OWN))
        db.messageDao().upsert(msgRow("k_expired", "s_exp", baseNowMs - 1_000L, MessageLifecycleStates.EXPIRED))

        val evicted = guard.enforceSafeStorageCap(baseNowMs)
        assertEquals(1, evicted)
        assertNotNull(db.messageDao().getByKey("k_active1"))
        assertNotNull(db.messageDao().getByKey("k_active2"))
        assertEquals(null, db.messageDao().getByKey("k_expired"))

        // Diagnostic ring buffer remains strictly bounded
        val ring = BoundedDiagnosticLogBuffer(maxEntries = 3)
        repeat(10) { ring.record("evt_$it") }
        assertEquals(3, ring.size())
        assertEquals(listOf("evt_7", "evt_8", "evt_9"), ring.snapshot())
    }

    // 35. Non-destructive Room migration v3 -> v4 + truthful Compose UI labels for expired/uncertain & verified trail
    @Test
    fun t35_roomMigrationV3ToV4_preservesDataAndUiShowsTruthfulM4Labels() = runBlocking {
        val dbName = "m4_migration_v3_v4.db"
        val dbFile = context.getDatabasePath(dbName)
        dbFile.parentFile?.mkdirs()
        tempDbFiles.add(dbFile)

        // 1. Construct a genuine Room v3 SQLite schema with pre-existing M2/M3 records
        SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { sqlite ->
            sqlite.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `messages` (
                    `message_key` TEXT NOT NULL, `sos_id` TEXT NOT NULL, `message_type` TEXT NOT NULL,
                    `origin_node_id` TEXT NOT NULL, `immediate_sender_node_id` TEXT,
                    `created_at_ms` INTEGER NOT NULL, `expires_at_ms` INTEGER NOT NULL,
                    `hop_count` INTEGER NOT NULL, `max_hop_count` INTEGER NOT NULL,
                    `encrypted_payload_blob` BLOB NOT NULL, `payload_iv` BLOB NOT NULL,
                    `payload_integrity_hash` TEXT NOT NULL, `received_at_ms` INTEGER NOT NULL,
                    `lifecycle_state` TEXT NOT NULL, `is_own_message` INTEGER NOT NULL,
                    PRIMARY KEY(`message_key`)
                )
                """.trimIndent()
            )
            sqlite.execSQL("CREATE INDEX IF NOT EXISTS `index_messages_sos_id` ON `messages` (`sos_id`)")
            sqlite.execSQL("CREATE INDEX IF NOT EXISTS `index_messages_expires_at` ON `messages` (`expires_at_ms`)")
            sqlite.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `outbox_entries` (
                    `transfer_key` TEXT NOT NULL, `message_key` TEXT NOT NULL, `sos_id` TEXT NOT NULL,
                    `message_type` TEXT NOT NULL, `sender_id` TEXT NOT NULL, `sent_ms` INTEGER NOT NULL,
                    `target_node_id` TEXT NOT NULL, `transfer_state` TEXT NOT NULL, `attempt_count` INTEGER NOT NULL,
                    `next_retry_at_ms` INTEGER NOT NULL, `last_attempt_at_ms` INTEGER NOT NULL,
                    `last_failure_reason` TEXT, `created_at_ms` INTEGER NOT NULL,
                    `custody_confirmed_at_ms` INTEGER, `last_reconciled_at_ms` INTEGER NOT NULL DEFAULT 0,
                    PRIMARY KEY(`transfer_key`)
                )
                """.trimIndent()
            )
            sqlite.execSQL("CREATE INDEX IF NOT EXISTS `index_outbox_entries_message_key` ON `outbox_entries` (`message_key`)")
            sqlite.execSQL("CREATE INDEX IF NOT EXISTS `index_outbox_entries_target_state` ON `outbox_entries` (`target_node_id`, `transfer_state`)")
            sqlite.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `inbox_entries` (
                    `message_key` TEXT NOT NULL, `sos_id` TEXT NOT NULL, `immediate_sender_node_id` TEXT NOT NULL,
                    `persisted_at_ms` INTEGER NOT NULL, `admission_state` TEXT NOT NULL,
                    `alert_presented` INTEGER NOT NULL, `ack_state` TEXT NOT NULL,
                    PRIMARY KEY(`message_key`)
                )
                """.trimIndent()
            )
            sqlite.execSQL("CREATE INDEX IF NOT EXISTS `index_inbox_entries_sos_id` ON `inbox_entries` (`sos_id`)")
            sqlite.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `custody_acks` (
                    `ack_id` TEXT NOT NULL, `acknowledged_message_key` TEXT NOT NULL, `sos_id` TEXT NOT NULL,
                    `original_sender_node_id` TEXT NOT NULL, `acknowledging_node_id` TEXT NOT NULL,
                    `direction` TEXT NOT NULL, `target_node_id` TEXT NOT NULL, `created_at_ms` INTEGER NOT NULL,
                    `delivery_state` TEXT NOT NULL, `retry_at_ms` INTEGER NOT NULL, `attempt_count` INTEGER NOT NULL,
                    PRIMARY KEY(`ack_id`)
                )
                """.trimIndent()
            )
            sqlite.execSQL("CREATE INDEX IF NOT EXISTS `index_custody_acks_acknowledged_message_key` ON `custody_acks` (`acknowledged_message_key`)")
            sqlite.execSQL("CREATE INDEX IF NOT EXISTS `index_custody_acks_sos_id` ON `custody_acks` (`sos_id`)")
            sqlite.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `transfer_attempts` (
                    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `transfer_key` TEXT NOT NULL,
                    `message_key` TEXT NOT NULL, `sos_id` TEXT NOT NULL, `message_type` TEXT NOT NULL,
                    `target_node_id` TEXT NOT NULL, `attempt_number` INTEGER NOT NULL, `payload_id` INTEGER,
                    `endpoint_id` TEXT, `transfer_state` TEXT NOT NULL, `failure_reason` TEXT,
                    `created_at_ms` INTEGER NOT NULL, `updated_at_ms` INTEGER NOT NULL, `retry_eligible` INTEGER NOT NULL
                )
                """.trimIndent()
            )
            sqlite.execSQL("CREATE INDEX IF NOT EXISTS `index_transfer_attempts_transfer_key` ON `transfer_attempts` (`transfer_key`)")
            sqlite.execSQL("CREATE INDEX IF NOT EXISTS `index_transfer_attempts_sos_id` ON `transfer_attempts` (`sos_id`)")
            sqlite.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `routing_state` (
                    `record_key` TEXT NOT NULL, `kind` TEXT NOT NULL, `sos_id` TEXT NOT NULL,
                    `node_id` TEXT NOT NULL, `detail` TEXT NOT NULL,
                    `created_at_ms` INTEGER NOT NULL, `expires_at_ms` INTEGER NOT NULL,
                    PRIMARY KEY(`record_key`)
                )
                """.trimIndent()
            )
            sqlite.execSQL("CREATE INDEX IF NOT EXISTS `index_routing_state_kind_sos_id` ON `routing_state` (`kind`, `sos_id`)")
            sqlite.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `device_identity` (
                    `installation_slot` TEXT NOT NULL, `node_id` TEXT NOT NULL, `signing_public_key_b64` TEXT NOT NULL,
                    `signing_key_fingerprint` TEXT NOT NULL, `encryption_public_key_b64` TEXT NOT NULL,
                    `encryption_key_fingerprint` TEXT NOT NULL, `created_at_ms` INTEGER NOT NULL,
                    `key_status` TEXT NOT NULL, PRIMARY KEY(`installation_slot`)
                )
                """.trimIndent()
            )
            sqlite.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `trusted_peers` (
                    `node_id` TEXT NOT NULL, `signing_public_key_b64` TEXT NOT NULL,
                    `signing_key_fingerprint` TEXT NOT NULL, `encryption_public_key_b64` TEXT NOT NULL,
                    `encryption_key_fingerprint` TEXT NOT NULL, `trust_state` TEXT NOT NULL,
                    `is_authorized_recipient` INTEGER NOT NULL, `verified_at_ms` INTEGER,
                    `revoked_at_ms` INTEGER, `last_seen_at_ms` INTEGER NOT NULL, PRIMARY KEY(`node_id`)
                )
                """.trimIndent()
            )
            sqlite.execSQL("CREATE INDEX IF NOT EXISTS `index_trusted_peers_signing_key_fingerprint` ON `trusted_peers` (`signing_key_fingerprint`)")
            sqlite.execSQL("CREATE INDEX IF NOT EXISTS `index_trusted_peers_trust_state` ON `trusted_peers` (`trust_state`)")
            sqlite.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `replay_records` (
                    `message_id` TEXT NOT NULL, `sos_id` TEXT NOT NULL, `origin_node_id` TEXT NOT NULL,
                    `event_type` TEXT NOT NULL, `event_seq` INTEGER NOT NULL, `created_at_ms` INTEGER NOT NULL,
                    `expires_at_ms` INTEGER NOT NULL, `recorded_at_ms` INTEGER NOT NULL, PRIMARY KEY(`message_id`)
                )
                """.trimIndent()
            )
            sqlite.execSQL("CREATE INDEX IF NOT EXISTS `index_replay_records_sos_id` ON `replay_records` (`sos_id`)")
            sqlite.execSQL("CREATE INDEX IF NOT EXISTS `index_replay_records_expires_at_ms` ON `replay_records` (`expires_at_ms`)")
            sqlite.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `sos_sequence_state` (
                    `sos_id` TEXT NOT NULL, `origin_node_id` TEXT NOT NULL, `latest_accepted_seq` INTEGER NOT NULL,
                    `latest_event_timestamp_ms` INTEGER NOT NULL, `cancelled` INTEGER NOT NULL,
                    `updated_at_ms` INTEGER NOT NULL, PRIMARY KEY(`sos_id`)
                )
                """.trimIndent()
            )
            sqlite.execSQL(
                """
                INSERT INTO `messages` VALUES (
                    'SOS|sos_v3|orig|1000', 'sos_v3', 'SOS', 'orig', NULL, 1000, 9999999999999,
                    0, 3, X'0102', X'0304', 'hash_v3', 1000, 'ACTIVE_INCOMING', 0
                )
                """.trimIndent()
            )
            sqlite.version = 3
        }

        // 2. Open with Room v4 -> executes MIGRATION_3_4 non-destructively
        val migratedDb = DhootaDatabase.createPersistent(context, dbName).also { openDbs.add(it) }
        val preserved = migratedDb.messageDao().getByKey("SOS|sos_v3|orig|1000")
        assertNotNull("Pre-existing v3 message must survive v3->v4 migration", preserved)
        assertEquals("sos_v3", preserved!!.sosId)

        // All 6 new M4 tables work immediately after migration
        val rep = ControlledReplicationManager(migratedDb)
        rep.initializeBudgetIfAbsent("SOS|sos_v3|orig|1000", "sos_v3", 4, baseNowMs)
        assertEquals(4, rep.getBudget("SOS|sos_v3|orig|1000")!!.remainingBudget)

        // 3. Compose UI check: EXPIRED / EXPIRY UNCERTAIN badges, verified trail, and truthful responder wording
        val expiredAlert = HeldAlert(
            sosId = "sos_ui_exp",
            originNodeId = "nodeA",
            victimName = "Kiran",
            lat = null,
            lon = null,
            accM = null,
            fixTimeMs = null,
            live = false,
            sentMs = baseNowMs - 50_000L,
            receivedAtMs = baseNowMs - 40_000L,
            hops = 2,
            freshnessState = LifecycleFreshnessState.EXPIRED.name,
            verifiedRelayTrail = listOf("nodeA", "nodeB", "nodeC")
        )
        val uncertainAlert = expiredAlert.copy(
            sosId = "sos_ui_unc",
            victimName = "Dev",
            freshnessState = LifecycleFreshnessState.EXPIRY_UNCERTAIN_QUARANTINED.name,
            verifiedRelayTrail = emptyList()
        )
        composeRule.setContent {
            DhootaTheme {
                CarrierHomeScreen(
                    state = DhootaAppState(
                        prefsLoaded = true,
                        userName = "Carrier",
                        setupCompleted = true,
                        heldAlerts = listOf(expiredAlert, uncertainAlert)
                    ),
                    onToggleCarrying = {},
                    onUpdateUserName = {},
                    onToggleSideKeyMode = {},
                    onOpenSos = {},
                    onOpenAlert = {},
                    onRefreshReadiness = {},
                    onPreviewIncomingSos = {}
                )
            }
        }
        composeRule.onNodeWithTag("home_held_alert_sos_ui_exp").performScrollTo()
        composeRule.onNodeWithTag("home_held_alert_badge_sos_ui_exp", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithText("EXPIRED", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithText("Verified path: nodeA -> nodeB -> nodeC", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithTag("home_held_alert_sos_ui_unc").performScrollTo()
        composeRule.onNodeWithText("EXPIRY UNCERTAIN", useUnmergedTree = true).assertIsDisplayed()
        assertEquals(0, composeRule.onAllNodesWithText("Help is on the way", substring = true, ignoreCase = true).fetchSemanticsNodes().size)
    }
}
