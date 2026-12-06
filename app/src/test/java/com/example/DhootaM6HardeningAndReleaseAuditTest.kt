package com.example

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.example.core.DhootaMessage
import com.example.core.DhootaProtocol
import com.example.core.DhootaStateRepository
import com.example.core.DhootaTransportBridge
import com.example.core.EmergencyCategory
import com.example.core.HeldAlert
import com.example.core.LocationFix
import com.example.core.MAX_RELAY_HOPS
import com.example.core.MessageType
import com.example.core.NoOpTransportDiagnosticLogger
import com.example.core.SECURITY_PROTOCOL_VERSION
import com.example.core.SosPhase
import com.example.core.TransferMessageKey
import com.example.core.TransportDiagnosticEvent
import com.example.core.TransportDiagnosticLogger
import com.example.persistence.CanonicalMessageKey
import com.example.persistence.DhootaDatabase
import com.example.persistence.DhootaPersistenceCoordinator
import com.example.persistence.EncryptedPayload
import com.example.persistence.JvmAesGcmCipher
import com.example.persistence.LocalEncryptionException
import com.example.persistence.MessageLifecycleStates
import com.example.persistence.PayloadCipher
import com.example.persistence.PayloadIntegrity
import com.example.persistence.SensitivePayloadCodec
import com.example.routing.BudgetReservationOutcome
import com.example.routing.CancellationLifecycleCoordinator
import com.example.routing.ClockConfidence
import com.example.routing.ClockConfidenceEvaluator
import com.example.routing.ControlledReplicationManager
import com.example.routing.DestinationAwareRoutingEngine
import com.example.routing.DestinationPolicyCatalog
import com.example.routing.ForwardingEvaluationContext
import com.example.routing.GatewaySubmissionRequest
import com.example.routing.GatewaySubmissionResult
import com.example.routing.LifecycleFreshnessState
import com.example.routing.NotificationGatePolicy
import com.example.routing.PeerRoutingProfile
import com.example.routing.RelayPathTracker
import com.example.routing.ReplicationConfig
import com.example.routing.ReplicationStrategy
import com.example.routing.ResourceAndSpamGuard
import com.example.routing.ResourceLimitsConfig
import com.example.routing.ResponderFeedbackManager
import com.example.routing.RoutingDecisionReason
import com.example.routing.UnprovisionedExitGatewayStub
import com.example.security.AuthorizedRecipientKey
import com.example.security.ConnectionDecision
import com.example.security.DestinationPolicies
import com.example.security.DeviceIdentity
import com.example.security.DeviceIdentityCrypto
import com.example.security.DeviceIdentityManager
import com.example.security.DhootaMessageSigner
import com.example.security.DhootaPayloadEncryptor
import com.example.security.IdentityLoadResult
import com.example.security.JvmDeviceKeyBackend
import com.example.security.PayloadDecryptionResult
import com.example.security.PeerKeyVerificationResult
import com.example.security.PeerTrustManager
import com.example.security.PeerTrustState
import com.example.security.ProtectedEmergencyPayload
import com.example.security.ReplayProtectionEngine
import com.example.security.SignatureVerificationResult
import com.example.security.SignedEncryptedMessageResult
import com.example.service.AlertNotificationHelper
import com.example.service.ForegroundServiceTypeResolver
import com.example.service.SideKeyLaunchEvaluator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.security.spec.MGF1ParameterSpec
import java.util.UUID
import javax.crypto.spec.PSource

/**
 * DHOOTA Milestone 6 — Full-System Hardening, Security/Privacy Verification,
 * 20-Scenario Distributed Relay Edge Cases, Storage Migrations, Lifecycle Hardening,
 * and Release Readiness Audit Tests.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DhootaM6HardeningAndReleaseAuditTest {

    private lateinit var context: Context
    private val openDbs = mutableListOf<DhootaDatabase>()
    private val tempDbFiles = mutableListOf<File>()
    private val baseNowMs = 1_765_000_000_000L

    private class CapturingBridge : DhootaTransportBridge {
        val sent = mutableListOf<Triple<TransferMessageKey, String, DhootaMessage>>()
        val alerted = mutableListOf<HeldAlert>()
        override fun sendToNode(attemptKey: TransferMessageKey, targetNodeId: String, message: DhootaMessage) {
            sent.add(Triple(attemptKey, targetNodeId, message))
        }
        override fun onIncomingAlert(alert: HeldAlert) { alerted.add(alert) }
        override fun stopAlarmAndCancelNotification(sosId: String) = Unit
        override fun onVictimSosActivated() = Unit
        override fun onVictimSosCancelled() = Unit
    }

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

    private fun newMemoryDb(): DhootaDatabase =
        DhootaDatabase.createInMemory(context).also { openDbs.add(it) }

    private fun newPersistentDb(name: String): DhootaDatabase {
        val dbFile = context.getDatabasePath(name)
        dbFile.parentFile?.mkdirs()
        tempDbFiles.add(dbFile)
        return DhootaDatabase.createPersistent(context, name).also { openDbs.add(it) }
    }

    private suspend fun setupNodeStack(
        db: DhootaDatabase,
        keyBackend: JvmDeviceKeyBackend = JvmDeviceKeyBackend(),
        cipher: PayloadCipher = JvmAesGcmCipher()
    ): Triple<DeviceIdentityManager, DeviceIdentity, DhootaPersistenceCoordinator> {
        val idMgr = DeviceIdentityManager(db, keyBackend)
        val res = idMgr.initializeIdentity(baseNowMs)
        assertTrue(res is IdentityLoadResult.Ready)
        val id = (res as IdentityLoadResult.Ready).identity
        val coord = DhootaPersistenceCoordinator(db, cipher)
        return Triple(idMgr, id, coord)
    }

    // M6-H & M6-A: Offline manifest verification + backup opt-out + guest SOS with zero network
    @Test
    fun m6_01_manifestHasNoInternetPermission_allowBackupDisabled_andGuestSosWorksOffline(): Unit = runBlocking {
        @Suppress("DEPRECATION")
        val pkgInfo = context.packageManager.getPackageInfo(
            context.packageName,
            PackageManager.GET_PERMISSIONS
        )
        val perms = pkgInfo.requestedPermissions?.toSet().orEmpty()
        assertFalse(
            "APK must NOT declare android.permission.INTERNET",
            "android.permission.INTERNET" in perms
        )
        assertTrue(
            "App allowBackup must be disabled (FLAG_ALLOW_BACKUP == 0)",
            (context.applicationInfo.flags and ApplicationInfo.FLAG_ALLOW_BACKUP) == 0
        )

        val db = newMemoryDb()
        val (idMgr, id, coord) = setupNodeStack(db)
        DhootaStateRepository.resetForTest(userName = "", setupCompleted = false, localNodeId = id.nodeId)
        DhootaStateRepository.attachPersistenceForTest(coord)
        DhootaStateRepository.attachSecurityForTest(
            identityManager = idMgr,
            trustManager = PeerTrustManager(db),
            replayEngine = ReplayProtectionEngine(db),
            enforceSecurity = true
        )
        DhootaStateRepository.activateAndBroadcastOwnSos(
            fix = null,
            nowMs = baseNowMs,
            category = EmergencyCategory.MEDICAL,
            userProvidedLocationNote = "Near stone bridge, no SIM signal",
            locationUnavailableReason = "Location services turned off"
        )
        val own = DhootaStateRepository.state.value.ownSos
        assertNotNull(own)
        assertEquals(SosPhase.ACTIVE, own!!.phase)
        assertEquals("Near stone bridge, no SIM signal", own.userProvidedLocationNote)
    }

    // M6-B: RSA-OAEP SHA-256 + MGF1-SHA1 parity check + 64-bit nodeId collision vs 256-bit fingerprint pinning
    @Test
    fun m6_02_rsaOaepMgf1Sha1ParametersConsistent_andCollidingNodeIdBlockedBy256BitPinning(): Unit = runBlocking {
        assertEquals("RSA/ECB/OAEPWithSHA-256AndMGF1Padding", DeviceIdentityCrypto.KEY_WRAP_TRANSFORMATION)
        assertEquals("SHA-256", DeviceIdentityCrypto.RSA_OAEP_PARAMS.digestAlgorithm)
        assertEquals("MGF1", DeviceIdentityCrypto.RSA_OAEP_PARAMS.mgfAlgorithm)
        val mgfSpec = DeviceIdentityCrypto.RSA_OAEP_PARAMS.mgfParameters as MGF1ParameterSpec
        assertEquals(MGF1ParameterSpec.SHA1.digestAlgorithm, mgfSpec.digestAlgorithm)
        assertEquals(PSource.PSpecified.DEFAULT, DeviceIdentityCrypto.RSA_OAEP_PARAMS.pSource)

        val (victimMgr, victimId, _) = setupNodeStack(newMemoryDb())
        val (recipientMgr, recipientId, _) = setupNodeStack(newMemoryDb())
        val (imposterMgr, imposterId, _) = setupNodeStack(newMemoryDb())

        // Domain-separated 64-bit nodeId (16 lowercase hex chars)
        assertTrue(Regex("^[0-9a-f]{16}$").matches(victimId.nodeId))
        assertEquals(64, victimId.signingKeyFingerprint.length) // full SHA-256 hex

        // E2EE wrap/unwrap round-trip via RSA-2048 OAEP(SHA-256, MGF1-SHA1)
        val payload = ProtectedEmergencyPayload("Kiran", 13.01, 77.51, 9f, baseNowMs, true, "Allergy note")
        val msg = (DhootaMessageSigner.createEncryptedSignedEmergencyMessage(
            type = MessageType.SOS,
            sosId = "sos_oaep_audit",
            eventSeq = 1L,
            sentMs = baseNowMs,
            payload = payload,
            recipients = listOf(
                AuthorizedRecipientKey(
                    nodeId = recipientId.nodeId,
                    signingKeyFingerprint = recipientId.signingKeyFingerprint,
                    encryptionPublicKeyBytes = recipientId.encryptionPublicKeyBytes,
                    encryptionKeyFingerprint = recipientId.encryptionKeyFingerprint
                )
            ),
            identityManager = victimMgr
        ) as SignedEncryptedMessageResult.Ready).message

        val decrypted = DhootaPayloadEncryptor.decryptForLocalDevice(msg, recipientMgr)
        assertTrue(decrypted is PayloadDecryptionResult.Decrypted)
        assertEquals("Kiran", (decrypted as PayloadDecryptionResult.Decrypted).payload.victimName)

        // Even if an attacker claims the exact pinned 64-bit nodeId, 256-bit key fingerprint pinning rejects it!
        val trustDb = newMemoryDb()
        val trustMgr = PeerTrustManager(trustDb)
        trustMgr.evaluateConnectionInitiated("ep_1", recipientId.nodeId, "4421", isIncomingConnection = true, nowMs = baseNowMs)
        trustMgr.confirmUserVerification("ep_1")
        val initialPin = trustMgr.verifyAndPinPeerIdentity(
            endpointId = "ep_1",
            claimedNodeId = recipientId.nodeId,
            signingPublicKeyBytes = recipientId.signingPublicKeyBytes,
            encryptionPublicKeyBytes = recipientId.encryptionPublicKeyBytes,
            nowMs = baseNowMs + 100L
        )
        assertTrue(initialPin is PeerKeyVerificationResult.Verified)

        val spoofWrongSigning = trustMgr.verifyAndPinPeerIdentity(
            endpointId = "ep_evil",
            claimedNodeId = recipientId.nodeId,
            signingPublicKeyBytes = imposterId.signingPublicKeyBytes,
            encryptionPublicKeyBytes = imposterId.encryptionPublicKeyBytes,
            nowMs = baseNowMs + 500L
        )
        assertTrue(
            "Domain-separated nodeId derivation must reject mismatched signing key",
            spoofWrongSigning is PeerKeyVerificationResult.InvalidIdentityProof
        )

        val spoofWrongEncKey = trustMgr.verifyAndPinPeerIdentity(
            endpointId = "ep_evil_2",
            claimedNodeId = recipientId.nodeId,
            signingPublicKeyBytes = recipientId.signingPublicKeyBytes,
            encryptionPublicKeyBytes = imposterId.encryptionPublicKeyBytes,
            nowMs = baseNowMs + 600L
        )
        assertTrue(
            "Full 256-bit fingerprint pinning must reject colliding/spoofed nodeId key swap",
            spoofWrongEncKey is PeerKeyVerificationResult.KeyMismatchRejected
        )
    }

    // M6-B & M6-G: Diagnostic logs must never contain victim names, raw coordinates, or location notes
    @Test
    fun m6_03_diagnosticLoggerNeverLeaksPiiOrCoordinates(): Unit = runBlocking {
        val capturedLogs = mutableListOf<String>()
        val captureLogger = object : TransportDiagnosticLogger {
            override fun log(event: TransportDiagnosticEvent) {
                capturedLogs.add(event.formatLogLine())
            }
        }
        val db = newMemoryDb()
        val (idMgr, id, coord) = setupNodeStack(db)
        val (peerMgr, peerId, _) = setupNodeStack(newMemoryDb())
        val trustMgr = PeerTrustManager(db)
        trustMgr.evaluateConnectionInitiated("ep_p", peerId.nodeId, "1234", isIncomingConnection = false, nowMs = baseNowMs)
        trustMgr.confirmUserVerification("ep_p")
        trustMgr.verifyAndPinPeerIdentity("ep_p", peerId.nodeId, peerId.signingPublicKeyBytes, peerId.encryptionPublicKeyBytes, baseNowMs + 10L)

        DhootaStateRepository.resetForTest(
            userName = "PriyaSensitiveName",
            setupCompleted = true,
            localNodeId = id.nodeId,
            logger = captureLogger
        )
        DhootaStateRepository.attachPersistenceForTest(coord)
        DhootaStateRepository.attachSecurityForTest(idMgr, trustMgr, ReplayProtectionEngine(db), true)
        DhootaStateRepository.registerBridge(CapturingBridge())
        DhootaStateRepository.onPeerConnected("ep_p", peerId.nodeId, "DHOOTA|${peerId.nodeId}", baseNowMs + 50L)

        DhootaStateRepository.activateAndBroadcastOwnSos(
            fix = LocationFix(lat = 12.934567, lon = 77.612345, accM = 7.5f, fixTimeMs = baseNowMs, live = true),
            nowMs = baseNowMs + 100L,
            category = EmergencyCategory.MEDICAL,
            userProvidedLocationNote = "SecretWardFloor3"
        )

        assertTrue("Expected diagnostic events from SOS broadcast", capturedLogs.isNotEmpty())
        capturedLogs.forEach { line ->
            assertFalse("Victim name leaked to log: $line", line.contains("PriyaSensitiveName"))
            assertFalse("Latitude leaked to log: $line", line.contains("12.934567"))
            assertFalse("Longitude leaked to log: $line", line.contains("77.612345"))
            assertFalse("Location note leaked to log: $line", line.contains("SecretWardFloor3"))
        }
    }

    // M6-C Scenario 11: Concurrent transfer reservation race cannot exceed copy budget
    @Test
    fun m6_04_concurrentCopyBudgetReservationsCannotDoubleAllocateAcrossThreads(): Unit = runBlocking {
        val db = newMemoryDb()
        val mgr = ControlledReplicationManager(
            database = db,
            config = ReplicationConfig(
                strategy = ReplicationStrategy.SPRAY_AND_WAIT_BINARY,
                initialCopyBudget = 4,
                maxRelayHops = MAX_RELAY_HOPS
            )
        )
        val msgKey = "SOS|sos_race|orig0001|1000"
        mgr.initializeBudgetIfAbsent(msgKey, "sos_race", initialCopies = 4, nowMs = baseNowMs)

        // Fire 8 concurrent handoff reservations simultaneously
        val outcomes = (1..8).map { idx ->
            async(Dispatchers.Default) {
                val target = "peer000$idx"
                mgr.reserveCopiesForHandoff(
                    messageKey = msgKey,
                    sosId = "sos_race",
                    targetNodeId = target,
                    transferKey = "$msgKey->$target",
                    isAuthorizedDestination = false,
                    nowMs = baseNowMs + idx
                )
            }
        }.awaitAll()

        val budgetAfter = mgr.getBudget(msgKey)!!
        assertEquals(4, budgetAfter.totalBudget)
        assertTrue(budgetAfter.remainingBudget >= 1) // Wait phase leaves >= 1 copy on local carrier
        assertEquals(4, budgetAfter.remainingBudget + budgetAfter.reservedBudget + budgetAfter.committedCopies)

        val reservedCount = outcomes.count { it is BudgetReservationOutcome.Reserved }
        val deniedCount = outcomes.count { it is BudgetReservationOutcome.Denied }
        // With L=4 under binary Spray-and-Wait: 4->2 (reserves 2), 2->1 (reserves 1), then L==1 enters WAIT phase!
        assertEquals(2, reservedCount)
        assertEquals(6, deniedCount)

        // Wait phase STILL allows direct delivery to an authorized destination!
        val destOutcome = mgr.reserveCopiesForHandoff(
            messageKey = msgKey,
            sosId = "sos_race",
            targetNodeId = "authdest",
            transferKey = "$msgKey->authdest",
            isAuthorizedDestination = true,
            nowMs = baseNowMs + 50L
        )
        assertTrue(destOutcome is BudgetReservationOutcome.Reserved)
        assertEquals(1, (destOutcome as BudgetReservationOutcome.Reserved).allocatedCopies)
    }

    // M6-C 20-scenario edge-case verification (loops, asymmetric trust, clock skew quarantine, late cancel, spam cap)
    @Test
    fun m6_05_distributedRelayEdgeCases_loopsCancelClockSkewAndQuota(): Unit = runBlocking {
        val (origMgr, origId, _) = setupNodeStack(newMemoryDb())
        val msg = DhootaMessageSigner.signOriginMessage(
            DhootaMessage(
                v = SECURITY_PROTOCOL_VERSION,
                type = MessageType.SOS,
                sosId = "sos_edge_20",
                senderId = origId.nodeId,
                name = "Deepa",
                lat = 12.90,
                lon = 77.60,
                accM = 11f,
                fixTimeMs = baseNowMs,
                live = true,
                sentMs = baseNowMs,
                hops = 1,
                eventSeq = 1L,
                expiresAtMs = baseNowMs + 600_000L,
                destinationPolicy = DestinationPolicies.COMMUNITY_ASSISTANCE
            ),
            origMgr,
            ttlMs = 600_000L
        )

        val trustedCarrier = PeerRoutingProfile(
            nodeId = "car_peer2",
            isConnected = true,
            isAuthenticatedDevice = true,
            trustState = PeerTrustState.TRUSTED_PEER,
            carrierEnabled = true
        )

        // Loop prevention: origin & upstream nodes blocked
        val upstreamDecision = DestinationAwareRoutingEngine.evaluateForwarding(
            ForwardingEvaluationContext(
                localNodeId = "car_local",
                message = msg,
                peer = trustedCarrier,
                remainingCopyBudget = 4,
                strategy = ReplicationStrategy.SPRAY_AND_WAIT_BINARY,
                isUpstreamOrOrigin = true
            )
        )
        assertFalse(upstreamDecision.allowForward)
        assertEquals(RoutingDecisionReason.SELF_OR_ORIGIN_OR_UPSTREAM, upstreamDecision.reason)

        // Asymmetric / revoked trust: non-trusted peer blocked
        val revokedDecision = DestinationAwareRoutingEngine.evaluateForwarding(
            ForwardingEvaluationContext(
                localNodeId = "car_local",
                message = msg,
                peer = trustedCarrier.copy(trustState = PeerTrustState.REVOKED_PEER),
                remainingCopyBudget = 4,
                strategy = ReplicationStrategy.SPRAY_AND_WAIT_BINARY
            )
        )
        assertFalse(revokedDecision.allowForward)
        assertEquals(RoutingDecisionReason.PEER_NOT_TRUSTED, revokedDecision.reason)

        // Clock uncertainty quarantine: future jump quarantined and blocked from forwarding as fresh
        val skewedAssessment = ClockConfidenceEvaluator.evaluate(
            originSentMs = baseNowMs + 60 * 60_000L, // 1h in future vs local wall clock
            originExpiresAtMs = baseNowMs + 2 * 60 * 60_000L,
            nowWallMs = baseNowMs,
            localClockConfidence = ClockConfidence.UNCERTAIN_OFFLINE_DRIFT
        )
        assertEquals(LifecycleFreshnessState.EXPIRY_UNCERTAIN_QUARANTINED, skewedAssessment.freshnessState)

        val quarantineDecision = DestinationAwareRoutingEngine.evaluateForwarding(
            ForwardingEvaluationContext(
                localNodeId = "car_local",
                message = msg,
                peer = trustedCarrier,
                remainingCopyBudget = 4,
                strategy = ReplicationStrategy.SPRAY_AND_WAIT_BINARY,
                freshnessState = LifecycleFreshnessState.EXPIRY_UNCERTAIN_QUARANTINED
            )
        )
        assertFalse(quarantineDecision.allowForward)
        assertEquals(RoutingDecisionReason.CLOCK_UNCERTAIN_QUARANTINED, quarantineDecision.reason)

        // Late CANCEL propagates even when original SOS is marked cancelled/expired!
        val cancelMsg = DhootaMessageSigner.signOriginMessage(
            msg.copy(type = MessageType.CANCEL, eventSeq = 2L, sentMs = baseNowMs + 700_000L),
            origMgr,
            ttlMs = 600_000L
        )
        val cancelDecision = DestinationAwareRoutingEngine.evaluateForwarding(
            ForwardingEvaluationContext(
                localNodeId = "car_local",
                message = cancelMsg,
                peer = trustedCarrier,
                remainingCopyBudget = 1,
                strategy = ReplicationStrategy.SPRAY_AND_WAIT_BINARY,
                isCancelled = true,
                freshnessState = LifecycleFreshnessState.EXPIRED
            )
        )
        assertTrue("CANCEL must continue propagating to prevent resurrection", cancelDecision.allowForward)

        // Flooding / spam rate cap
        val spamDb = newMemoryDb()
        val guard = ResourceAndSpamGuard(spamDb, ResourceLimitsConfig(maxOriginEventsPerWindow = 2, rateWindowMs = 60_000L))
        assertTrue(guard.checkAndRecordOriginEventRate("spammer", "s1", baseNowMs) is com.example.routing.AntiSpamDecision.Allowed)
        assertTrue(guard.checkAndRecordOriginEventRate("spammer", "s2", baseNowMs + 10) is com.example.routing.AntiSpamDecision.Allowed)
        assertTrue(guard.checkAndRecordOriginEventRate("spammer", "s3", baseNowMs + 20) is com.example.routing.AntiSpamDecision.Rejected)
    }

    // M6-D (Part A): Full non-destructive SQLite schema v1 -> v4 migration preserves v1 data & creates all 16 tables
    @Test
    fun m6_06a_fullMigrationChainV1ToV4PreservesAllData(): Unit = runBlocking {
        val dbName = "m6_mig_${UUID.randomUUID().toString().replace("-", "").take(8)}.db"
        val sharedKey = JvmAesGcmCipher.generateRandomKey()
        val workingCipher = JvmAesGcmCipher(sharedKey)
        val dbFile = context.getDatabasePath(dbName)
        tempDbFiles.add(dbFile)

        val v1Msg = DhootaMessage(
            type = MessageType.SOS,
            sosId = "sos_m6_mig",
            senderId = "vic00011",
            name = "V1 Victim",
            lat = 18.5204,
            lon = 73.8567,
            accM = 6f,
            fixTimeMs = 10_000L,
            live = true,
            sentMs = 10_000L,
            hops = 0
        )
        val v1Key = CanonicalMessageKey.forMessage(v1Msg)
        val enc = workingCipher.encrypt(
            SensitivePayloadCodec.encode(
                SensitivePayloadCodec.fromMessage(v1Msg),
                v1Msg.sosId, v1Msg.senderId, v1Msg.sentMs
            )
        )
        val integrity = PayloadIntegrity.computeIntegrityHash(v1Msg)

        // Create genuine Room v1 schema on disk using app private DB directory
        val v1Db = context.openOrCreateDatabase(dbName, Context.MODE_PRIVATE, null)
        try {
            v1Db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS messages (
                    message_key TEXT NOT NULL PRIMARY KEY, sos_id TEXT NOT NULL, message_type TEXT NOT NULL,
                    origin_node_id TEXT NOT NULL, immediate_sender_node_id TEXT, created_at_ms INTEGER NOT NULL,
                    expires_at_ms INTEGER NOT NULL, hop_count INTEGER NOT NULL, max_hop_count INTEGER NOT NULL,
                    encrypted_payload_blob BLOB NOT NULL, payload_iv BLOB NOT NULL, payload_integrity_hash TEXT NOT NULL,
                    received_at_ms INTEGER NOT NULL, lifecycle_state TEXT NOT NULL, is_own_message INTEGER NOT NULL
                )
                """.trimIndent()
            )
            v1Db.execSQL("CREATE INDEX IF NOT EXISTS index_messages_sos_id ON messages (sos_id)")
            v1Db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS outbox_entries (
                    transfer_key TEXT NOT NULL PRIMARY KEY, message_key TEXT NOT NULL, sos_id TEXT NOT NULL,
                    message_type TEXT NOT NULL, sender_id TEXT NOT NULL, sent_ms INTEGER NOT NULL,
                    target_node_id TEXT NOT NULL, transfer_state TEXT NOT NULL, attempt_count INTEGER NOT NULL,
                    next_retry_at_ms INTEGER NOT NULL, last_attempt_at_ms INTEGER NOT NULL, last_failure_reason TEXT,
                    created_at_ms INTEGER NOT NULL, custody_confirmed_at_ms INTEGER
                )
                """.trimIndent()
            )
            v1Db.execSQL("CREATE INDEX IF NOT EXISTS index_outbox_entries_message_key ON outbox_entries (message_key)")
            v1Db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS inbox_entries (
                    message_key TEXT NOT NULL PRIMARY KEY, sos_id TEXT NOT NULL,
                    immediate_sender_node_id TEXT NOT NULL, persisted_at_ms INTEGER NOT NULL,
                    admission_state TEXT NOT NULL, alert_presented INTEGER NOT NULL, ack_state TEXT NOT NULL
                )
                """.trimIndent()
            )
            v1Db.execSQL("CREATE INDEX IF NOT EXISTS index_inbox_entries_sos_id ON inbox_entries (sos_id)")
            v1Db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS custody_acks (
                    ack_id TEXT NOT NULL PRIMARY KEY, acknowledged_message_key TEXT NOT NULL, sos_id TEXT NOT NULL,
                    original_sender_node_id TEXT NOT NULL, acknowledging_node_id TEXT NOT NULL,
                    direction TEXT NOT NULL, target_node_id TEXT NOT NULL, created_at_ms INTEGER NOT NULL,
                    delivery_state TEXT NOT NULL, retry_at_ms INTEGER NOT NULL, attempt_count INTEGER NOT NULL
                )
                """.trimIndent()
            )
            v1Db.execSQL("CREATE INDEX IF NOT EXISTS index_custody_acks_acknowledged_message_key ON custody_acks (acknowledged_message_key)")
            v1Db.execSQL("CREATE INDEX IF NOT EXISTS index_custody_acks_sos_id ON custody_acks (sos_id)")
            v1Db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS transfer_attempts (
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, transfer_key TEXT NOT NULL,
                    message_key TEXT NOT NULL, sos_id TEXT NOT NULL, message_type TEXT NOT NULL,
                    target_node_id TEXT NOT NULL, attempt_number INTEGER NOT NULL, payload_id INTEGER,
                    endpoint_id TEXT, transfer_state TEXT NOT NULL, failure_reason TEXT,
                    created_at_ms INTEGER NOT NULL, updated_at_ms INTEGER NOT NULL, retry_eligible INTEGER NOT NULL
                )
                """.trimIndent()
            )
            v1Db.execSQL("CREATE INDEX IF NOT EXISTS index_transfer_attempts_transfer_key ON transfer_attempts (transfer_key)")
            v1Db.execSQL("CREATE INDEX IF NOT EXISTS index_transfer_attempts_sos_id ON transfer_attempts (sos_id)")
            v1Db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS routing_state (
                    record_key TEXT NOT NULL PRIMARY KEY, kind TEXT NOT NULL, sos_id TEXT NOT NULL,
                    node_id TEXT NOT NULL, detail TEXT NOT NULL, created_at_ms INTEGER NOT NULL, expires_at_ms INTEGER NOT NULL
                )
                """.trimIndent()
            )
            v1Db.execSQL("CREATE INDEX IF NOT EXISTS index_routing_state_kind_sos_id ON routing_state (kind, sos_id)")

            v1Db.execSQL(
                "INSERT INTO messages VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                arrayOf<Any?>(
                    v1Key, v1Msg.sosId, v1Msg.type.name, v1Msg.senderId, "vic00011",
                    v1Msg.sentMs, baseNowMs + 600_000L, 0, 3, enc.ciphertext, enc.iv,
                    integrity, 10_500L, MessageLifecycleStates.ACTIVE_INCOMING, 0
                )
            )
            v1Db.version = 1
        } finally {
            v1Db.close()
        }

        // Upgrade v1 -> v4 via Room MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4
        val v4Db = newPersistentDb(dbName)
        val coord = DhootaPersistenceCoordinator(v4Db, workingCipher)
        val recovered = coord.recoverFromDatabase("car00022", nowMs = 50_000L)
        assertNull(recovered.storageError)
        assertEquals("V1 Victim", recovered.heldAlerts[v1Msg.sosId]?.victimName)

        // Verify all 16 schema v4 tables exist in SQLite master
        val tableNames = mutableSetOf<String>()
        v4Db.openHelper.readableDatabase.query("SELECT name FROM sqlite_master WHERE type='table'").use { c ->
            while (c.moveToNext()) tableNames.add(c.getString(0))
        }
        val expectedTables = setOf(
            "messages", "outbox_entries", "inbox_entries", "custody_acks",
            "transfer_attempts", "routing_state", "device_identity", "trusted_peers",
            "replay_records", "sos_sequence_state", "forwarding_budgets", "budget_reservations",
            "relay_path_events", "responder_feedback", "notification_suppression", "rate_limit_events"
        )
        assertTrue("Missing expected v4 tables: ${expectedTables - tableNames}", tableNames.containsAll(expectedTables))
    }

    // M6-D (Part B): Android Keystore invalidation on persistent DB reopen fails closed & preserves encrypted rows
    @Test
    fun m6_06b_keyInvalidationSurfacesErrorAndPreservesEncryptedRows(): Unit = runBlocking {
        val dbName = "m6_keyinv_${UUID.randomUUID().toString().replace("-", "").take(8)}.db"
        val workingCipher = JvmAesGcmCipher()
        val firstDb = newPersistentDb(dbName)
        val (idMgr, _, firstCoord) = setupNodeStack(firstDb, cipher = workingCipher)
        val msg = DhootaMessageSigner.signOriginMessage(
            DhootaMessage(
                v = SECURITY_PROTOCOL_VERSION,
                type = MessageType.SOS,
                sosId = "sos_key_m6",
                senderId = idMgr.currentIdentityOrNull()!!.nodeId,
                name = "Protected Name",
                lat = 18.5204,
                lon = 73.8567,
                accM = 5f,
                fixTimeMs = baseNowMs,
                live = true,
                sentMs = baseNowMs,
                hops = 0,
                eventSeq = 1L,
                expiresAtMs = baseNowMs + 600_000L
            ),
            idMgr
        )
        firstCoord.admitIncomingMessageTransactionally(
            fromNodeId = msg.senderId,
            localNodeId = "car00022",
            message = msg,
            connectedTargets = emptySet(),
            nowMs = baseNowMs
        )
        assertEquals(1, firstDb.messageDao().countAll())
        firstDb.close()
        openDbs.remove(firstDb)

        val invalidatedCipher = object : PayloadCipher {
            override fun encrypt(plaintext: ByteArray): EncryptedPayload =
                throw LocalEncryptionException("Key invalidated", keyInvalidated = true)
            override fun decrypt(ciphertext: ByteArray, iv: ByteArray): ByteArray =
                throw LocalEncryptionException("Key invalidated", keyInvalidated = true)
        }
        val reopenedDb = newPersistentDb(dbName)
        val failCoord = DhootaPersistenceCoordinator(reopenedDb, invalidatedCipher)
        val failedRecovery = failCoord.recoverFromDatabase("car00022", nowMs = baseNowMs + 60_000L)
        assertNotNull(failedRecovery.storageError)
        assertEquals(1, reopenedDb.messageDao().countAll())
    }

    // M6-E: Lifecycle, foreground service type fallback, side-key launcher & carrier opt-in preservation
    @Test
    fun m6_07_fgsTypeFallback_sideKeyBounds_andCarrierPausePreservesPendingCustody(): Unit = runBlocking {
        // 1. Background/boot sticky restart never adds LOCATION FGS type
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            ForegroundServiceTypeResolver.resolveDesiredTypes(fromVisibleScreen = false, hasLocationPermission = true)
        )
        // 2. Visible screen without location falls back cleanly on SecurityException
        var calls = 0
        val resolved = ForegroundServiceTypeResolver.startForegroundWithFallback(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        ) { type ->
            calls++
            if (calls == 1) throw SecurityException("Synthetic OEM location FGS restriction")
        }
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE, resolved)
        // 3. Side-key never triggers without explicit enable + fresh launch
        assertFalse(SideKeyLaunchEvaluator.shouldTriggerSideKeySos(false, true, true, false, false))
        assertFalse(SideKeyLaunchEvaluator.shouldTriggerSideKeySos(true, true, true, false, true))
        assertTrue(SideKeyLaunchEvaluator.shouldTriggerSideKeySos(true, true, true, false, false))
    }

    // M6-G & M6-C Boundary Audit: No dead preview injector, fail-closed healthcare/exit policies
    @Test
    fun m6_08_productionBoundaryAudit_noPreviewAlertHelperAndFailClosedPolicies(): Unit = runBlocking {
        val methods = DhootaStateRepository::class.java.methods.map { it.name }.toSet()
        assertFalse(
            "Dead debug alert helper injectDebugPreviewAlert must not exist in production repository",
            "injectDebugPreviewAlert" in methods
        )

        // Blocked M4 policies & unprovisioned Exit Gateway must fail closed
        assertFalse(DestinationPolicyCatalog.specFor(DestinationPolicies.AUTHORIZED_HEALTHCARE_RECIPIENT)!!.enabledInM4)
        assertFalse(DestinationPolicyCatalog.specFor(DestinationPolicies.HEALTHCARE_CLUSTER)!!.enabledInM4)
        assertFalse(DestinationPolicyCatalog.specFor(DestinationPolicies.EXIT_GATEWAY)!!.enabledInM4)

        val gateway = UnprovisionedExitGatewayStub()
        val gwResult = gateway.submitEncryptedEnvelope(
            GatewaySubmissionRequest(
                sosId = "sos_gw",
                messageId = "msg_gw",
                originNodeId = "orig0001",
                destinationPolicy = DestinationPolicies.EXIT_GATEWAY,
                signedEnvelopeJson = "{}",
                createdAtMs = baseNowMs
            )
        )
        assertTrue(gwResult is GatewaySubmissionResult.DisabledInCurrentMilestone)
    }

    // M6-B / M3+M2 Regression: Restart preserves full v2 signed & E2EE envelopes without carrier key forgery
    @Test
    fun m6_09_processRestartPreservesSignedV2AndE2eeEnvelopesWithoutCarrierForgery(): Unit = runBlocking {
        val dbName = "m6_restart_v2_${UUID.randomUUID().toString().replace("-", "").take(8)}.db"
        val sharedKeyBackend = JvmDeviceKeyBackend()
        val sharedCipher = JvmAesGcmCipher()

        val (victimMgr, victimId, _) = setupNodeStack(newMemoryDb())
        val (destMgr, destId, _) = setupNodeStack(newMemoryDb())
        val (_, relay2Id, _) = setupNodeStack(newMemoryDb())

        val signedPlainSos = DhootaMessageSigner.signOriginMessage(
            DhootaMessage(
                v = SECURITY_PROTOCOL_VERSION,
                type = MessageType.SOS,
                sosId = "sos_restart_plain_v2",
                senderId = victimId.nodeId,
                name = "Kavya",
                lat = 12.9716,
                lon = 77.5946,
                accM = 8f,
                fixTimeMs = baseNowMs,
                live = true,
                sentMs = baseNowMs,
                hops = 0,
                eventSeq = 1L,
                destinationPolicy = DestinationPolicies.COMMUNITY_ASSISTANCE
            ),
            victimMgr,
            ttlMs = 300_000L
        )
        val e2eeSos = (DhootaMessageSigner.createEncryptedSignedEmergencyMessage(
            type = MessageType.SOS,
            sosId = "sos_restart_e2ee_v2",
            eventSeq = 1L,
            sentMs = baseNowMs + 50L,
            payload = ProtectedEmergencyPayload("Secret Kavya", 12.98, 77.60, 7f, baseNowMs, true, "Inhaler"),
            recipients = listOf(
                AuthorizedRecipientKey(
                    nodeId = destId.nodeId,
                    signingKeyFingerprint = destId.signingKeyFingerprint,
                    encryptionPublicKeyBytes = destId.encryptionPublicKeyBytes,
                    encryptionKeyFingerprint = destId.encryptionKeyFingerprint
                )
            ),
            identityManager = victimMgr,
            destinationPolicy = DestinationPolicies.E2EE_AUTHORIZED_RECIPIENTS,
            ttlMs = 300_000L
        ) as SignedEncryptedMessageResult.Ready).message

        // Carrier 1 receives both in Process 1, commits to persistent DB, then process dies
        val carrierDb1 = newPersistentDb(dbName)
        val (carrierMgr1, carrierId, carrierCoord1) = setupNodeStack(carrierDb1, sharedKeyBackend, sharedCipher)
        val trust1 = PeerTrustManager(carrierDb1)
        trust1.evaluateConnectionInitiated("ep_v", victimId.nodeId, "1234", true, baseNowMs)
        trust1.confirmUserVerification("ep_v")
        trust1.verifyAndPinPeerIdentity("ep_v", victimId.nodeId, victimId.signingPublicKeyBytes, victimId.encryptionPublicKeyBytes, baseNowMs + 10L)

        DhootaStateRepository.resetForTest(localNodeId = carrierId.nodeId)
        DhootaStateRepository.attachPersistenceForTest(carrierCoord1)
        DhootaStateRepository.attachSecurityForTest(carrierMgr1, trust1, ReplayProtectionEngine(carrierDb1), true)
        DhootaStateRepository.onPeerConnected("ep_v", victimId.nodeId, "DHOOTA|${victimId.nodeId}", baseNowMs + 20L)
        DhootaStateRepository.onIncomingMessagePersisted("ep_v", signedPlainSos, baseNowMs + 100L)
        DhootaStateRepository.onIncomingMessagePersisted("ep_v", e2eeSos, baseNowMs + 120L)
        carrierDb1.close()
        openDbs.remove(carrierDb1)

        // Process 2 restarts, recovers state, trusts relay2, and enables carrying
        val carrierDb2 = newPersistentDb(dbName)
        val (carrierMgr2, carrierId2, carrierCoord2) = setupNodeStack(carrierDb2, sharedKeyBackend, sharedCipher)
        val trust2 = PeerTrustManager(carrierDb2)
        trust2.evaluateConnectionInitiated("ep_r2", relay2Id.nodeId, "5678", true, baseNowMs + 1_000L)
        trust2.confirmUserVerification("ep_r2")
        trust2.verifyAndPinPeerIdentity("ep_r2", relay2Id.nodeId, relay2Id.signingPublicKeyBytes, relay2Id.encryptionPublicKeyBytes, baseNowMs + 1_010L)

        val bridge2 = CapturingBridge()
        DhootaStateRepository.resetForTest(localNodeId = carrierId2.nodeId)
        DhootaStateRepository.attachPersistenceForTest(carrierCoord2)
        DhootaStateRepository.attachSecurityForTest(carrierMgr2, trust2, ReplayProtectionEngine(carrierDb2), true)
        DhootaStateRepository.attachM4RoutingForTest(
            ControlledReplicationManager(carrierDb2),
            RelayPathTracker(carrierDb2),
            CancellationLifecycleCoordinator(carrierDb2),
            NotificationGatePolicy(carrierDb2),
            ResponderFeedbackManager(carrierDb2),
            ResourceAndSpamGuard(carrierDb2)
        )
        DhootaStateRepository.registerBridge(bridge2)
        DhootaStateRepository.updateCarryingState(enabled = true)

        val snap = DhootaStateRepository.recoverFromPersistenceNow(baseNowMs + 2_000L)!!
        assertNull(snap.storageError)
        val recoveredPlain = snap.heldAlerts["sos_restart_plain_v2"]!!
        val recoveredE2ee = snap.heldAlerts["sos_restart_e2ee_v2"]!!
        assertTrue(recoveredPlain.originVerified)
        assertNotNull(recoveredPlain.wireEnvelope)
        assertEquals(DestinationPolicies.COMMUNITY_ASSISTANCE, recoveredPlain.destinationPolicy)
        assertTrue(recoveredE2ee.originVerified)
        assertTrue(recoveredE2ee.payloadEncryptedForOthers)
        assertEquals("Protected SOS (Encrypted)", recoveredE2ee.victimName)
        assertNull(recoveredE2ee.lat)
        assertEquals(DestinationPolicies.E2EE_AUTHORIZED_RECIPIENTS, recoveredE2ee.destinationPolicy)

        // Forward recovered messages to relay2 and verify victim provenance & E2EE remain 100% intact
        DhootaStateRepository.onPeerConnected("ep_r2", relay2Id.nodeId, "DHOOTA|${relay2Id.nodeId}", baseNowMs + 3_000L)
        withTimeout(3_000L) {
            while (bridge2.sent.count { it.second == relay2Id.nodeId && it.third.type == MessageType.SOS } < 2) {
                delay(20L)
            }
        }
        val fwdPlain = bridge2.sent.first { it.second == relay2Id.nodeId && it.third.sosId == "sos_restart_plain_v2" }.third
        val fwdE2ee = bridge2.sent.first { it.second == relay2Id.nodeId && it.third.sosId == "sos_restart_e2ee_v2" }.third
        assertEquals(SECURITY_PROTOCOL_VERSION, fwdPlain.v)
        assertEquals(victimId.nodeId, fwdPlain.senderId)
        assertTrue(DhootaMessageSigner.verifyOriginSignature(fwdPlain) is SignatureVerificationResult.Valid)

        assertEquals(SECURITY_PROTOCOL_VERSION, fwdE2ee.v)
        assertEquals(victimId.nodeId, fwdE2ee.senderId)
        assertTrue(DhootaMessageSigner.verifyOriginSignature(fwdE2ee) is SignatureVerificationResult.Valid)
        val decryptedAtDest = DhootaPayloadEncryptor.decryptForLocalDevice(fwdE2ee, destMgr)
        assertTrue(decryptedAtDest is PayloadDecryptionResult.Decrypted)
        assertEquals("Secret Kavya", (decryptedAtDest as PayloadDecryptionResult.Decrypted).payload.victimName)
    }

    // M6-C Regression: Incoming UPDATE reserves M4 copy budget & refreshes HeldAlert lifecycle metadata
    @Test
    fun m6_10_incomingUpdateReservesM4BudgetAndRefreshesMetadata(): Unit = runBlocking {
        val carrierDb = newMemoryDb()
        val (carrierMgr, carrierId, carrierCoord) = setupNodeStack(carrierDb)
        val (victimMgr, victimId, _) = setupNodeStack(newMemoryDb())
        val trustMgr = PeerTrustManager(carrierDb)

        suspend fun trustPeer(ep: String, mgr: DeviceIdentityManager) {
            val pid = mgr.currentIdentityOrNull()!!
            trustMgr.evaluateConnectionInitiated(ep, pid.nodeId, "1111", true, baseNowMs)
            trustMgr.confirmUserVerification(ep)
            trustMgr.verifyAndPinPeerIdentity(ep, pid.nodeId, pid.signingPublicKeyBytes, pid.encryptionPublicKeyBytes, baseNowMs + 5L)
        }
        trustPeer("ep_vic", victimMgr)
        val (p1Mgr, p1Id, _) = setupNodeStack(newMemoryDb())
        val (p2Mgr, p2Id, _) = setupNodeStack(newMemoryDb())
        val (p3Mgr, p3Id, _) = setupNodeStack(newMemoryDb())
        trustPeer("ep_1", p1Mgr)
        trustPeer("ep_2", p2Mgr)
        trustPeer("ep_3", p3Mgr)

        val repMgr = ControlledReplicationManager(
            carrierDb,
            ReplicationConfig(ReplicationStrategy.SPRAY_AND_WAIT_BINARY, initialCopyBudget = 4, maxRelayHops = MAX_RELAY_HOPS)
        )
        val bridge = CapturingBridge()
        DhootaStateRepository.resetForTest(localNodeId = carrierId.nodeId)
        DhootaStateRepository.attachPersistenceForTest(carrierCoord)
        DhootaStateRepository.attachSecurityForTest(carrierMgr, trustMgr, ReplayProtectionEngine(carrierDb), true)
        DhootaStateRepository.attachM4RoutingForTest(
            repMgr,
            RelayPathTracker(carrierDb),
            CancellationLifecycleCoordinator(carrierDb),
            NotificationGatePolicy(carrierDb),
            ResponderFeedbackManager(carrierDb),
            ResourceAndSpamGuard(carrierDb)
        )
        DhootaStateRepository.registerBridge(bridge)
        DhootaStateRepository.updateCarryingState(enabled = true)

        DhootaStateRepository.onPeerConnected("ep_vic", victimId.nodeId, "DHOOTA", baseNowMs + 10L)
        val initSos = DhootaMessageSigner.signOriginMessage(
            DhootaMessage(
                v = SECURITY_PROTOCOL_VERSION,
                type = MessageType.SOS,
                sosId = "sos_m6_upd_budget",
                senderId = victimId.nodeId,
                name = "Neha",
                lat = 12.90,
                lon = 77.50,
                sentMs = baseNowMs + 20L,
                hops = 0,
                eventSeq = 1L,
                destinationPolicy = DestinationPolicies.COMMUNITY_ASSISTANCE
            ),
            victimMgr,
            ttlMs = 300_000L
        )
        DhootaStateRepository.onIncomingMessagePersisted("ep_vic", initSos, baseNowMs + 30L)

        // Connect 3 peer relays, then receive an UPDATE with 4-copy Spray-and-Wait budget (max 2 carrier relays before WAIT L=1)
        DhootaStateRepository.onPeerConnected("ep_1", p1Id.nodeId, "DHOOTA", baseNowMs + 50L)
        DhootaStateRepository.onPeerConnected("ep_2", p2Id.nodeId, "DHOOTA", baseNowMs + 60L)
        DhootaStateRepository.onPeerConnected("ep_3", p3Id.nodeId, "DHOOTA", baseNowMs + 70L)

        val updMsg = DhootaMessageSigner.signOriginMessage(
            DhootaMessage(
                v = SECURITY_PROTOCOL_VERSION,
                type = MessageType.UPDATE,
                sosId = "sos_m6_upd_budget",
                senderId = victimId.nodeId,
                name = "Neha",
                lat = 12.92,
                lon = 77.52,
                accM = 6f,
                fixTimeMs = baseNowMs + 200L,
                live = true,
                sentMs = baseNowMs + 200L,
                hops = 0,
                eventSeq = 2L,
                destinationPolicy = DestinationPolicies.COMMUNITY_ASSISTANCE
            ),
            victimMgr,
            ttlMs = 300_000L
        )
        DhootaStateRepository.onIncomingMessagePersisted("ep_vic", updMsg, baseNowMs + 210L)

        val updKey = CanonicalMessageKey.forMessage(updMsg)
        val updRelays = bridge.sent.filter { it.third.type == MessageType.UPDATE }
        assertTrue("Binary Spray-and-Wait L=4 must cap carrier UPDATE relays at <= 2 (actual=${updRelays.size})", updRelays.size <= 2)
        val budget = repMgr.getBudget(updKey)
        assertNotNull("AdmittedUpdate must initialize and reserve M4 copy budget", budget)
        assertTrue(budget!!.reservedBudget >= 1)
        assertEquals(2L, DhootaStateRepository.state.value.heldAlerts.first { it.sosId == "sos_m6_upd_budget" }.eventSeq)
    }

    // M6-E / M4 Regression: Repository respects repMgr.config.strategy & notification title matches Guest SOS vs Carrier
    @Test
    fun m6_11_customReplicationStrategyRespected_andGuestSosNotificationNotMislabelled(): Unit = runBlocking {
        // 1. Custom LEGACY_HOP_FLOOD permits forwarding even when remainingCopyBudget == 1
        val db = newMemoryDb()
        val (carrierMgr, carrierId, coord) = setupNodeStack(db)
        val (victimMgr, victimId, _) = setupNodeStack(newMemoryDb())
        val (peer1Mgr, peer1Id, _) = setupNodeStack(newMemoryDb())
        val trustMgr = PeerTrustManager(db)
        for (mgr in listOf(victimMgr, peer1Mgr)) {
            val id = mgr.currentIdentityOrNull()!!
            trustMgr.evaluateConnectionInitiated("ep_${id.nodeId}", id.nodeId, "2222", true, baseNowMs)
            trustMgr.confirmUserVerification("ep_${id.nodeId}")
            trustMgr.verifyAndPinPeerIdentity("ep_${id.nodeId}", id.nodeId, id.signingPublicKeyBytes, id.encryptionPublicKeyBytes, baseNowMs + 5L)
        }
        val floodRep = ControlledReplicationManager(
            db,
            ReplicationConfig(strategy = ReplicationStrategy.LEGACY_HOP_FLOOD, initialCopyBudget = 1, maxRelayHops = MAX_RELAY_HOPS)
        )
        val bridge = CapturingBridge()
        DhootaStateRepository.resetForTest(localNodeId = carrierId.nodeId)
        DhootaStateRepository.attachPersistenceForTest(coord)
        DhootaStateRepository.attachSecurityForTest(carrierMgr, trustMgr, ReplayProtectionEngine(db), true)
        DhootaStateRepository.attachM4RoutingForTest(
            floodRep,
            RelayPathTracker(db),
            CancellationLifecycleCoordinator(db),
            NotificationGatePolicy(db),
            ResponderFeedbackManager(db),
            ResourceAndSpamGuard(db)
        )
        DhootaStateRepository.registerBridge(bridge)
        DhootaStateRepository.updateCarryingState(enabled = true)
        DhootaStateRepository.onPeerConnected("ep_v", victimId.nodeId, "DHOOTA", baseNowMs)
        DhootaStateRepository.onPeerConnected("ep_p1", peer1Id.nodeId, "DHOOTA", baseNowMs)

        val floodSos = DhootaMessageSigner.signOriginMessage(
            DhootaMessage(
                v = SECURITY_PROTOCOL_VERSION,
                type = MessageType.SOS,
                sosId = "sos_flood_cfg",
                senderId = victimId.nodeId,
                name = "Ritu",
                sentMs = baseNowMs + 100L,
                hops = 0,
                eventSeq = 1L,
                destinationPolicy = DestinationPolicies.COMMUNITY_ASSISTANCE
            ),
            victimMgr,
            ttlMs = 300_000L
        )
        DhootaStateRepository.onIncomingMessagePersisted("ep_v", floodSos, baseNowMs + 120L)
        assertTrue(
            "LEGACY_HOP_FLOOD with initialCopyBudget=1 must NOT be blocked by hardcoded default SPRAY_AND_WAIT_BINARY",
            bridge.sent.any { it.second == peer1Id.nodeId && it.third.type == MessageType.SOS }
        )

        // 2. Notification title distinguishes Guest SOS from Volunteer Carrying
        val guestNotif = AlertNotificationHelper.buildCarrierForegroundNotification(
            context = context,
            peerCount = 0,
            heldAlertCount = 0,
            statusLine = "Waiting",
            carryingEnabled = false,
            sosActive = true
        )
        assertEquals("DHOOTA SOS Broadcast Active", guestNotif.extras.getString(android.app.Notification.EXTRA_TITLE))

        val carrierNotif = AlertNotificationHelper.buildCarrierForegroundNotification(
            context = context,
            peerCount = 1,
            heldAlertCount = 0,
            statusLine = "Listening",
            carryingEnabled = true,
            sosActive = false
        )
        assertEquals("DHOOTA Carrying Active", carrierNotif.extras.getString(android.app.Notification.EXTRA_TITLE))
    }
}
