package com.example

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.example.core.DhootaMessage
import com.example.core.DhootaProtocol
import com.example.core.DhootaStateRepository
import com.example.core.DhootaTransportBridge
import com.example.core.HeldAlert
import com.example.core.MAX_FUTURE_CLOCK_SKEW_MS
import com.example.core.MAX_WIRE_MESSAGE_BYTES
import com.example.core.MessageType
import com.example.core.NoOpTransportDiagnosticLogger
import com.example.core.PROTOCOL_VERSION
import com.example.core.SECURITY_PROTOCOL_VERSION
import com.example.core.TransferMessageKey
import com.example.persistence.DeviceIdentityKeyStatuses
import com.example.persistence.DhootaDatabase
import com.example.persistence.DhootaPersistenceCoordinator
import com.example.persistence.JvmAesGcmCipher
import com.example.security.AuthorizedRecipientKey
import com.example.security.CanonicalEnvelopeEncoder
import com.example.security.ConnectionDecision
import com.example.security.ConnectionRateLimiter
import com.example.security.DestinationPolicies
import com.example.security.DeviceIdentity
import com.example.security.DeviceIdentityCrypto
import com.example.security.DeviceIdentityManager
import com.example.security.DhootaMessageSigner
import com.example.security.DhootaPayloadEncryptor
import com.example.security.DhootaProtocolValidator
import com.example.security.IdentityLoadResult
import com.example.security.JvmDeviceKeyBackend
import com.example.security.PayloadDecryptionResult
import com.example.security.PayloadEncryptionResult
import com.example.security.PeerKeyVerificationResult
import com.example.security.PeerTrustManager
import com.example.security.PeerTrustState
import com.example.security.ProtectedEmergencyPayload
import com.example.security.ProtocolValidationResult
import com.example.security.ReplayCheckResult
import com.example.security.ReplayProtectionEngine
import com.example.security.SignatureVerificationResult
import com.example.security.SignedEncryptedMessageResult
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * DHOOTA Milestone 3 Security, Device Identity, Peer Authentication, E2EE, Replay Protection
 * and Protocol Hardening verification suite (36 required tests + migration & privacy checks).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DhootaM3SecurityAndIdentityTest {

    private lateinit var context: Context
    private val openDbs = mutableListOf<DhootaDatabase>()
    private val tempDbFiles = mutableListOf<File>()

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

    private suspend fun createReadyIdentity(
        db: DhootaDatabase = newInMemoryDb(),
        backend: JvmDeviceKeyBackend = JvmDeviceKeyBackend(),
        nowMs: Long = 1_700_000_000_000L
    ): Triple<DeviceIdentityManager, DeviceIdentity, JvmDeviceKeyBackend> {
        val manager = DeviceIdentityManager(db, backend)
        val result = manager.initializeIdentity(nowMs)
        assertTrue("Expected Ready identity, got $result", result is IdentityLoadResult.Ready)
        return Triple(manager, (result as IdentityLoadResult.Ready).identity, backend)
    }

    private fun toAuthorizedRecipient(identity: DeviceIdentity): AuthorizedRecipientKey =
        AuthorizedRecipientKey(
            nodeId = identity.nodeId,
            signingKeyFingerprint = identity.signingKeyFingerprint,
            encryptionPublicKeyBytes = identity.encryptionPublicKeyBytes,
            encryptionKeyFingerprint = identity.encryptionKeyFingerprint
        )

    // =========================================================================
    // 1. DEVICE IDENTITY TESTS (Tests 1–5)
    // =========================================================================

    @Test
    fun test01_deviceIdentityGeneratedOnFirstBoot() = runBlocking {
        val db = newInMemoryDb()
        val (_, identity, _) = createReadyIdentity(db)

        assertTrue(identity.nodeId.matches(Regex("[0-9a-f]{16}")))
        assertEquals(64, identity.signingKeyFingerprint.length)
        assertEquals(64, identity.encryptionKeyFingerprint.length)
        assertNotEquals(identity.signingKeyFingerprint, identity.encryptionKeyFingerprint)
        assertTrue(DeviceIdentityCrypto.validateNodeIdMatchesPublicKey(identity.nodeId, identity.signingPublicKeyBytes))
        assertNotNull(DeviceIdentityCrypto.decodeEcPublicKey(identity.signingPublicKeyBytes))
        assertNotNull(DeviceIdentityCrypto.decodeRsaPublicKey(identity.encryptionPublicKeyBytes))
    }

    @Test
    fun test02_sameIdentityLoadedAcrossRestart() = runBlocking {
        val dbName = "m3_identity_restart_${System.nanoTime()}.db"
        val backend = JvmDeviceKeyBackend()

        val db1 = newPersistentDb(dbName)
        val mgr1 = DeviceIdentityManager(db1, backend)
        val first = mgr1.initializeIdentity(1_700_000_000_000L) as IdentityLoadResult.Ready
        db1.close()

        // Simulate process restart with new Room instance + same keystore backend
        val db2 = newPersistentDb(dbName)
        val mgr2 = DeviceIdentityManager(db2, backend)
        val second = mgr2.initializeIdentity(1_700_000_050_000L)

        assertTrue(second is IdentityLoadResult.Ready)
        val reloaded = (second as IdentityLoadResult.Ready).identity
        assertEquals(first.identity.nodeId, reloaded.nodeId)
        assertEquals(first.identity.signingKeyFingerprint, reloaded.signingKeyFingerprint)
        assertEquals(first.identity.encryptionKeyFingerprint, reloaded.encryptionKeyFingerprint)
        assertEquals(first.identity.createdAtMs, reloaded.createdAtMs)
    }

    @Test
    fun test03_privateKeyNotStoredInRoomOrPrefs() = runBlocking {
        val db = newInMemoryDb()
        val (_, identity, _) = createReadyIdentity(db)

        val stored = db.deviceIdentityDao().getLocalIdentity()
        assertNotNull(stored)
        assertEquals(identity.signingPublicKeyBase64, stored!!.signingPublicKeyBase64)
        assertEquals(identity.encryptionPublicKeyBase64, stored.encryptionPublicKeyBase64)
        assertEquals(DeviceIdentityKeyStatuses.ACTIVE, stored.keyStatus)

        // Verify stored key blobs decode strictly as X.509 public keys, never PKCS#8 private keys
        val signDecoded = DeviceIdentityCrypto.decodeBase64(stored.signingPublicKeyBase64)!!
        val encDecoded = DeviceIdentityCrypto.decodeBase64(stored.encryptionPublicKeyBase64)!!
        assertNotNull(DeviceIdentityCrypto.decodeEcPublicKey(signDecoded))
        assertNotNull(DeviceIdentityCrypto.decodeRsaPublicKey(encDecoded))
        val serializedRow = stored.toString()
        assertFalse(serializedRow.contains("PRIVATE KEY"))
    }

    @Test
    fun test04_keyInvalidationDetectedAndFailsClosed() = runBlocking {
        val db = newInMemoryDb()
        val (mgr1, firstId, backend) = createReadyIdentity(db)
        assertNotNull(mgr1.currentIdentityOrNull())

        backend.simulateKeyInvalidation()

        val mgr2 = DeviceIdentityManager(db, backend)
        val reload = mgr2.initializeIdentity(1_700_000_100_000L)

        assertTrue("Expected KeyInvalidated, got $reload", reload is IdentityLoadResult.KeyInvalidated)
        val inv = reload as IdentityLoadResult.KeyInvalidated
        assertEquals(firstId.nodeId, inv.persistedNodeId)
        assertEquals(firstId.signingKeyFingerprint, inv.persistedSigningFingerprint)
        assertNull("Identity must remain unavailable (fail-closed)", mgr2.currentIdentityOrNull())
        assertEquals(DeviceIdentityKeyStatuses.KEY_INVALIDATED, db.deviceIdentityDao().getLocalIdentity()?.keyStatus)
    }

    @Test
    fun test05_unexpectedKeyReplacementDetected() = runBlocking {
        val db = newInMemoryDb()
        val (_, firstId, backend) = createReadyIdentity(db)

        // Simulate keystore key material being silently replaced without updating persisted metadata
        backend.simulateUnexpectedKeyReplacement()

        val mgr2 = DeviceIdentityManager(db, backend)
        val reload = mgr2.initializeIdentity(1_700_000_200_000L)

        assertTrue("Expected KeyReplacedMismatch, got $reload", reload is IdentityLoadResult.KeyReplacedMismatch)
        val mismatch = reload as IdentityLoadResult.KeyReplacedMismatch
        assertEquals(firstId.nodeId, mismatch.persistedNodeId)
        assertNotEquals(mismatch.persistedSigningFingerprint, mismatch.actualSigningFingerprint)
        assertNull("Must NOT silently accept replacement key as old device", mgr2.currentIdentityOrNull())
        assertEquals(DeviceIdentityKeyStatuses.KEY_REPLACED_MISMATCH, db.deviceIdentityDao().getLocalIdentity()?.keyStatus)
    }

    // =========================================================================
    // 2. PEER AUTHENTICATION TESTS (Tests 6–10)
    // =========================================================================

    @Test
    fun test06_unknownPeerNotAutoAccepted() = runBlocking {
        val db = newInMemoryDb()
        val trustMgr = PeerTrustManager(db)
        val (_, peerId, _) = createReadyIdentity()

        val decision = trustMgr.evaluateConnectionInitiated(
            endpointId = "ep_unknown_1",
            advertisedNodeId = peerId.nodeId,
            authenticationDigits = "4829",
            isIncomingConnection = true,
            nowMs = 1_700_000_000_000L
        )

        assertTrue("Unknown peer must NEVER auto-accept", decision is ConnectionDecision.RequireUserVerification)
        val pending = (decision as ConnectionDecision.RequireUserVerification).pending
        assertEquals("4829", pending.authenticationDigits)
        assertEquals(peerId.nodeId, pending.advertisedNodeId)
        assertEquals(PeerTrustState.UNKNOWN_PEER, trustMgr.getPeerTrustState(peerId.nodeId))
    }

    @Test
    fun test07_verifiedPeerStoredAsTrusted() = runBlocking {
        val db = newInMemoryDb()
        val trustMgr = PeerTrustManager(db)
        val (_, peerId, _) = createReadyIdentity()

        val decision = trustMgr.evaluateConnectionInitiated(
            endpointId = "ep_1",
            advertisedNodeId = peerId.nodeId,
            authenticationDigits = "9173",
            isIncomingConnection = false,
            nowMs = 1_700_000_000_000L
        )
        assertTrue(decision is ConnectionDecision.RequireUserVerification)

        // User explicitly confirms Nearby authentication code
        assertNotNull(trustMgr.confirmUserVerification("ep_1"))

        val verify = trustMgr.verifyAndPinPeerIdentity(
            endpointId = "ep_1",
            claimedNodeId = peerId.nodeId,
            signingPublicKeyBytes = peerId.signingPublicKeyBytes,
            encryptionPublicKeyBytes = peerId.encryptionPublicKeyBytes,
            nowMs = 1_700_000_001_000L
        )

        assertTrue(verify is PeerKeyVerificationResult.Verified)
        val stored = trustMgr.getTrustedPeer(peerId.nodeId)
        assertNotNull(stored)
        assertEquals(PeerTrustState.TRUSTED_PEER.name, stored!!.trustState)
        assertEquals(peerId.signingKeyFingerprint, stored.signingKeyFingerprint)
        assertEquals(peerId.encryptionKeyFingerprint, stored.encryptionKeyFingerprint)
        // Trusting a peer device NEVER automatically grants confidential recipient authorization
        assertFalse(stored.isAuthorizedRecipient)
    }

    @Test
    fun test08_trustedPeerCanReconnectWithSameKey() = runBlocking {
        val db = newInMemoryDb()
        val trustMgr = PeerTrustManager(db)
        val (_, peerId, _) = createReadyIdentity()

        // First-contact verification
        trustMgr.evaluateConnectionInitiated("ep_a", peerId.nodeId, "1234", true, 1_700_000_000_000L)
        trustMgr.confirmUserVerification("ep_a")
        trustMgr.verifyAndPinPeerIdentity(
            endpointId = "ep_a",
            claimedNodeId = peerId.nodeId,
            signingPublicKeyBytes = peerId.signingPublicKeyBytes,
            encryptionPublicKeyBytes = peerId.encryptionPublicKeyBytes,
            nowMs = 1_700_000_001_000L
        )

        // Reconnect on new endpointId with same nodeId & same public key
        val reconnectDecision = trustMgr.evaluateConnectionInitiated(
            endpointId = "ep_b",
            advertisedNodeId = peerId.nodeId,
            authenticationDigits = "5678",
            isIncomingConnection = true,
            nowMs = 1_700_000_010_000L
        )
        assertTrue(reconnectDecision is ConnectionDecision.AutoAcceptTrusted)

        val continuity = trustMgr.verifyAndPinPeerIdentity(
            endpointId = "ep_b",
            claimedNodeId = peerId.nodeId,
            signingPublicKeyBytes = peerId.signingPublicKeyBytes,
            encryptionPublicKeyBytes = peerId.encryptionPublicKeyBytes,
            nowMs = 1_700_000_011_000L
        )
        assertTrue(continuity is PeerKeyVerificationResult.Verified)
    }

    @Test
    fun test09_peerReconnectingWithDifferentKeyRejected() = runBlocking {
        val db = newInMemoryDb()
        val trustMgr = PeerTrustManager(db)
        val (_, originalPeer, _) = createReadyIdentity()
        val (_, attackerPeer, _) = createReadyIdentity()

        // First-contact verification of originalPeer
        trustMgr.evaluateConnectionInitiated("ep_orig", originalPeer.nodeId, "2222", true, 1_700_000_000_000L)
        trustMgr.confirmUserVerification("ep_orig")
        trustMgr.verifyAndPinPeerIdentity(
            endpointId = "ep_orig",
            claimedNodeId = originalPeer.nodeId,
            signingPublicKeyBytes = originalPeer.signingPublicKeyBytes,
            encryptionPublicKeyBytes = originalPeer.encryptionPublicKeyBytes,
            nowMs = 1_700_000_001_000L
        )

        // Attacker attempts to reconnect claiming originalPeer.nodeId with attacker's signing key
        val spoofSigning = trustMgr.verifyAndPinPeerIdentity(
            endpointId = "ep_evil",
            claimedNodeId = originalPeer.nodeId,
            signingPublicKeyBytes = attackerPeer.signingPublicKeyBytes,
            encryptionPublicKeyBytes = attackerPeer.encryptionPublicKeyBytes,
            nowMs = 1_700_000_010_000L
        )
        assertFalse(spoofSigning is PeerKeyVerificationResult.Verified)

        // Even if signing key matches nodeId, substituting the encryption public key must be rejected!
        val spoofEnc = trustMgr.verifyAndPinPeerIdentity(
            endpointId = "ep_evil2",
            claimedNodeId = originalPeer.nodeId,
            signingPublicKeyBytes = originalPeer.signingPublicKeyBytes,
            encryptionPublicKeyBytes = attackerPeer.encryptionPublicKeyBytes,
            nowMs = 1_700_000_011_000L
        )
        assertTrue("Expected KeyMismatchRejected, got $spoofEnc", spoofEnc is PeerKeyVerificationResult.KeyMismatchRejected)
    }

    @Test
    fun test10_revokedPeerRejectedOnReconnectAndMessages() = runBlocking {
        val db = newInMemoryDb()
        val coordinator = DhootaPersistenceCoordinator(db, JvmAesGcmCipher())
        val (localMgr, _, _) = createReadyIdentity(db)
        val trustMgr = PeerTrustManager(db)
        val replayEngine = ReplayProtectionEngine(db)
        val (peerMgr, peerId, _) = createReadyIdentity()

        // Verify peer first, then revoke
        trustMgr.evaluateConnectionInitiated("ep_1", peerId.nodeId, "3344", true, 1_700_000_000_000L)
        trustMgr.confirmUserVerification("ep_1")
        trustMgr.verifyAndPinPeerIdentity("ep_1", peerId.nodeId, peerId.signingPublicKeyBytes, peerId.encryptionPublicKeyBytes, 1_700_000_001_000L)
        trustMgr.revokePeer(peerId.nodeId, 1_700_000_005_000L)

        // 1. Reconnect rejected
        val decision = trustMgr.evaluateConnectionInitiated("ep_2", peerId.nodeId, "9999", true, 1_700_000_010_000L)
        assertTrue(decision is ConnectionDecision.RejectPeer)
        assertEquals(PeerTrustState.REVOKED_PEER, (decision as ConnectionDecision.RejectPeer).state)

        // 2. Incoming signed message from revoked peer rejected by repository gate
        val disconnected = mutableListOf<String>()
        DhootaStateRepository.attachPersistenceForTest(coordinator)
        DhootaStateRepository.attachSecurityForTest(localMgr, trustMgr, replayEngine, enforceSecurity = true)
        DhootaStateRepository.registerBridge(object : DhootaTransportBridge {
            override fun sendToNode(attemptKey: TransferMessageKey, targetNodeId: String, message: DhootaMessage) {}
            override fun onIncomingAlert(alert: HeldAlert) {}
            override fun stopAlarmAndCancelNotification(sosId: String) {}
            override fun onVictimSosActivated() {}
            override fun onVictimSosCancelled() {}
            override fun disconnectEndpoint(endpointId: String) { disconnected.add(endpointId) }
        })

        val signedSos = DhootaMessageSigner.signOriginMessage(
            DhootaMessage(
                type = MessageType.SOS,
                sosId = "sos_revoked_1",
                senderId = peerId.nodeId,
                name = "Revoked User",
                sentMs = 1_700_000_010_000L
            ),
            peerMgr
        )
        DhootaStateRepository.onIncomingMessagePersisted("ep_2", signedSos, nowMs = 1_700_000_011_000L)

        assertTrue("Revoked peer SOS must NOT be admitted", DhootaStateRepository.state.value.heldAlerts.isEmpty())
        assertTrue("Revoked endpoint should be disconnected", "ep_2" in disconnected)
    }

    // =========================================================================
    // 3. DIGITAL SIGNATURE TESTS (Tests 11–18)
    // =========================================================================

    @Test
    fun test11_validOriginSignedSosAccepted() = runBlocking {
        val (victimMgr, victimId, _) = createReadyIdentity()
        val nowMs = 1_700_000_000_000L
        val signed = DhootaMessageSigner.signOriginMessage(
            DhootaMessage(
                type = MessageType.SOS,
                sosId = "sos_valid_1",
                senderId = victimId.nodeId,
                name = "Asha",
                lat = 12.9716,
                lon = 77.5946,
                accM = 10f,
                fixTimeMs = nowMs - 1000L,
                live = true,
                sentMs = nowMs
            ),
            victimMgr
        )

        val validation = DhootaProtocolValidator.validateMessage(signed, nowMs = nowMs + 1000L, requireSignedV2 = true)
        assertTrue("Expected valid signed SOS, got $validation", validation is ProtocolValidationResult.Valid)

        val wireRoundTrip = DhootaProtocol.decode(DhootaProtocol.encode(signed))!!
        val sigResult = DhootaMessageSigner.verifyOriginSignature(wireRoundTrip)
        assertTrue(sigResult is SignatureVerificationResult.Valid)
        assertEquals(victimId.signingKeyFingerprint, (sigResult as SignatureVerificationResult.Valid).signerPublicKeyFingerprint)
    }

    @Test
    fun test12_tamperedEmergencyBodyRejected() = runBlocking {
        val (victimMgr, victimId, _) = createReadyIdentity()
        val nowMs = 1_700_000_000_000L
        val signed = DhootaMessageSigner.signOriginMessage(
            DhootaMessage(
                type = MessageType.SOS,
                sosId = "sos_tamper_body",
                senderId = victimId.nodeId,
                name = "Asha",
                lat = 12.9716,
                lon = 77.5946,
                sentMs = nowMs
            ),
            victimMgr
        )

        val tamperedName = signed.copy(name = "Impostor")
        val tamperedCoords = signed.copy(lat = 13.0000)

        assertTrue(DhootaMessageSigner.verifyOriginSignature(tamperedName) is SignatureVerificationResult.Invalid)
        assertTrue(DhootaMessageSigner.verifyOriginSignature(tamperedCoords) is SignatureVerificationResult.Invalid)
        assertTrue(DhootaProtocolValidator.validateMessage(tamperedName, nowMs + 1000L, true) is ProtocolValidationResult.Rejected)
    }

    @Test
    fun test13_tamperedSenderOrTimestampRejected() = runBlocking {
        val (victimMgr, victimId, _) = createReadyIdentity()
        val nowMs = 1_700_000_000_000L
        val signed = DhootaMessageSigner.signOriginMessage(
            DhootaMessage(
                type = MessageType.SOS,
                sosId = "sos_tamper_meta",
                senderId = victimId.nodeId,
                name = "Asha",
                sentMs = nowMs
            ),
            victimMgr
        )

        val tamperedSender = signed.copy(senderId = "deadbeefcafebabe")
        val tamperedTime = signed.copy(sentMs = nowMs + 5000L)
        val tamperedSeq = signed.copy(eventSeq = 99L)

        assertTrue(DhootaMessageSigner.verifyOriginSignature(tamperedSender) is SignatureVerificationResult.Invalid)
        assertTrue(DhootaMessageSigner.verifyOriginSignature(tamperedTime) is SignatureVerificationResult.Invalid)
        assertTrue(DhootaMessageSigner.verifyOriginSignature(tamperedSeq) is SignatureVerificationResult.Invalid)
    }

    @Test
    fun test14_unsignedSosRejectedWhenSecurityRequired() = runBlocking {
        val nowMs = 1_700_000_000_000L
        val unsignedV1 = DhootaMessage(
            v = PROTOCOL_VERSION,
            type = MessageType.SOS,
            sosId = "sos_unsigned_v1",
            senderId = "abcd1234",
            name = "Unsigned",
            sentMs = nowMs
        )
        val unsignedV2 = unsignedV1.copy(
            v = SECURITY_PROTOCOL_VERSION,
            messageId = "msg_unsigned_1",
            expiresAtMs = nowMs + 60_000L,
            destinationPolicy = DestinationPolicies.LOCAL_EMERGENCY_BROADCAST
        )

        assertTrue(DhootaProtocolValidator.validateMessage(unsignedV1, nowMs, requireSignedV2 = true) is ProtocolValidationResult.Rejected)
        assertTrue(DhootaProtocolValidator.validateMessage(unsignedV2, nowMs, requireSignedV2 = true) is ProtocolValidationResult.Rejected)
    }

    @Test
    fun test15_carrierIncrementsHopCountWithoutBreakingOriginSignature() = runBlocking {
        val (victimMgr, victimId, _) = createReadyIdentity()
        val (carrier1Mgr, _, _) = createReadyIdentity()
        val (carrier2Mgr, _, _) = createReadyIdentity()
        val nowMs = 1_700_000_000_000L

        val signed = DhootaMessageSigner.signOriginMessage(
            DhootaMessage(
                type = MessageType.SOS,
                sosId = "sos_multihop",
                senderId = victimId.nodeId,
                name = "Asha",
                lat = 12.9716,
                lon = 77.5946,
                sentMs = nowMs,
                hops = 0
            ),
            victimMgr
        )

        val hop1 = DhootaMessageSigner.forwardWithRelayAttestation(signed, nextHops = 1, carrier1Mgr, nowMs + 1000L)
        val hop2 = DhootaMessageSigner.forwardWithRelayAttestation(hop1, nextHops = 2, carrier2Mgr, nowMs + 2000L)
        val hop3 = hop2.copy(hops = 3)

        assertTrue(DhootaMessageSigner.verifyOriginSignature(hop1) is SignatureVerificationResult.Valid)
        assertTrue(DhootaMessageSigner.verifyRelayAttestation(hop1))
        assertTrue(DhootaMessageSigner.verifyOriginSignature(hop2) is SignatureVerificationResult.Valid)
        assertTrue(DhootaMessageSigner.verifyRelayAttestation(hop2))
        assertTrue(DhootaMessageSigner.verifyOriginSignature(hop3) is SignatureVerificationResult.Valid)
    }

    @Test
    fun test16_validSignedCustodyAckAccepted() = runBlocking {
        val (victimMgr, victimId, _) = createReadyIdentity()
        val (carrierMgr, carrierId, _) = createReadyIdentity()
        val nowMs = 1_700_000_000_000L

        val signedSos = DhootaMessageSigner.signOriginMessage(
            DhootaMessage(
                type = MessageType.SOS,
                sosId = "sos_ack_ok",
                senderId = victimId.nodeId,
                name = "Asha",
                sentMs = nowMs
            ),
            victimMgr
        )
        val msgKey = "SOS|${signedSos.sosId}|${signedSos.senderId}|${signedSos.sentMs}"

        val signedAck = DhootaMessageSigner.createSignedCustodyAck(
            acknowledgedMessageKey = msgKey,
            sosId = signedSos.sosId,
            originalSenderNodeId = victimId.nodeId,
            originalPayloadDigest = signedSos.payloadDigest!!,
            identityManager = carrierMgr,
            nowMs = nowMs + 500L
        )

        val check = DhootaMessageSigner.verifyCustodyAckSignature(
            ackMsg = signedAck,
            expectedOriginalMessageKey = msgKey,
            expectedSosId = signedSos.sosId,
            expectedOriginalSenderId = victimId.nodeId,
            expectedReceiverNodeId = carrierId.nodeId,
            expectedReceiverSigningKeyBytes = carrierId.signingPublicKeyBytes,
            expectedOriginalPayloadDigest = signedSos.payloadDigest
        )
        assertTrue("Expected valid signed CUSTODY_ACK, got $check", check is SignatureVerificationResult.Valid)
    }

    @Test
    fun test17_forgedCustodyAckFromWrongDeviceRejected() = runBlocking {
        val (victimMgr, victimId, _) = createReadyIdentity()
        val (_, expectedCarrierId, _) = createReadyIdentity()
        val (attackerMgr, _, _) = createReadyIdentity()
        val nowMs = 1_700_000_000_000L

        val signedSos = DhootaMessageSigner.signOriginMessage(
            DhootaMessage(
                type = MessageType.SOS,
                sosId = "sos_ack_forged",
                senderId = victimId.nodeId,
                name = "Asha",
                sentMs = nowMs
            ),
            victimMgr
        )
        val msgKey = "SOS|${signedSos.sosId}|${signedSos.senderId}|${signedSos.sentMs}"

        // Attacker signs an ACK with its own key
        val forgedAck = DhootaMessageSigner.createSignedCustodyAck(
            acknowledgedMessageKey = msgKey,
            sosId = signedSos.sosId,
            originalSenderNodeId = victimId.nodeId,
            originalPayloadDigest = signedSos.payloadDigest!!,
            identityManager = attackerMgr,
            nowMs = nowMs + 500L
        )

        val check = DhootaMessageSigner.verifyCustodyAckSignature(
            ackMsg = forgedAck,
            expectedOriginalMessageKey = msgKey,
            expectedSosId = signedSos.sosId,
            expectedOriginalSenderId = victimId.nodeId,
            expectedReceiverNodeId = expectedCarrierId.nodeId,
            expectedReceiverSigningKeyBytes = expectedCarrierId.signingPublicKeyBytes,
            expectedOriginalPayloadDigest = signedSos.payloadDigest
        )
        assertTrue("Forged ACK from wrong device must be rejected", check is SignatureVerificationResult.Invalid)
    }

    @Test
    fun test18_custodyAckForDifferentMessageRejected() = runBlocking {
        val (victimMgr, victimId, _) = createReadyIdentity()
        val (carrierMgr, carrierId, _) = createReadyIdentity()
        val nowMs = 1_700_000_000_000L

        val sosA = DhootaMessageSigner.signOriginMessage(
            DhootaMessage(type = MessageType.SOS, sosId = "sos_A", senderId = victimId.nodeId, name = "A", sentMs = nowMs),
            victimMgr
        )
        val sosB = DhootaMessageSigner.signOriginMessage(
            DhootaMessage(type = MessageType.SOS, sosId = "sos_B", senderId = victimId.nodeId, name = "B", sentMs = nowMs + 100L),
            victimMgr
        )
        val keyA = "SOS|${sosA.sosId}|${sosA.senderId}|${sosA.sentMs}"
        val keyB = "SOS|${sosB.sosId}|${sosB.senderId}|${sosB.sentMs}"

        val ackForA = DhootaMessageSigner.createSignedCustodyAck(
            acknowledgedMessageKey = keyA,
            sosId = sosA.sosId,
            originalSenderNodeId = victimId.nodeId,
            originalPayloadDigest = sosA.payloadDigest!!,
            identityManager = carrierMgr,
            nowMs = nowMs + 500L
        )

        val checkAgainstB = DhootaMessageSigner.verifyCustodyAckSignature(
            ackMsg = ackForA,
            expectedOriginalMessageKey = keyB,
            expectedSosId = sosB.sosId,
            expectedOriginalSenderId = victimId.nodeId,
            expectedReceiverNodeId = carrierId.nodeId,
            expectedReceiverSigningKeyBytes = carrierId.signingPublicKeyBytes,
            expectedOriginalPayloadDigest = sosB.payloadDigest
        )
        assertTrue("ACK for message A must not validate message B", checkAgainstB is SignatureVerificationResult.Invalid)
    }

    // =========================================================================
    // 4. END-TO-END PAYLOAD ENCRYPTION TESTS (Tests 19–24)
    // =========================================================================

    @Test
    fun test19_authorizedRecipientDecryptsProtectedPayload() = runBlocking {
        val (victimMgr, _, _) = createReadyIdentity()
        val (recipientMgr, recipientId, _) = createReadyIdentity()
        val nowMs = 1_700_000_000_000L

        val secretPayload = ProtectedEmergencyPayload(
            victimName = "Meera Devi",
            lat = 12.971891,
            lon = 77.594566,
            accM = 8.5f,
            fixTimeMs = nowMs - 2_000L,
            live = true,
            privateNote = "Asthma inhaler needed"
        )

        val created = DhootaMessageSigner.createEncryptedSignedEmergencyMessage(
            type = MessageType.SOS,
            sosId = "sos_e2ee_1",
            eventSeq = 0L,
            sentMs = nowMs,
            payload = secretPayload,
            recipients = listOf(toAuthorizedRecipient(recipientId)),
            identityManager = victimMgr
        )
        assertTrue(created is SignedEncryptedMessageResult.Ready)
        val wireMsg = DhootaProtocol.decode(DhootaProtocol.encode((created as SignedEncryptedMessageResult.Ready).message))!!

        // Outer envelope leaks ZERO private fields
        assertEquals("", wireMsg.name)
        assertNull(wireMsg.lat)
        assertNull(wireMsg.lon)
        val wireJson = DhootaProtocol.encodeToString(wireMsg)
        assertFalse(wireJson.contains("Meera Devi"))
        assertFalse(wireJson.contains("Asthma"))

        val decrypted = DhootaPayloadEncryptor.decryptForLocalDevice(wireMsg, recipientMgr)
        assertTrue("Expected Decrypted, got $decrypted", decrypted is PayloadDecryptionResult.Decrypted)
        assertEquals(secretPayload, (decrypted as PayloadDecryptionResult.Decrypted).payload)
    }

    @Test
    fun test20_ordinaryCarrierCannotDecryptProtectedPayload() = runBlocking {
        val (victimMgr, _, _) = createReadyIdentity()
        val (carrierMgr, _, _) = createReadyIdentity()
        val (_, recipientId, _) = createReadyIdentity()
        val nowMs = 1_700_000_000_000L

        val created = DhootaMessageSigner.createEncryptedSignedEmergencyMessage(
            type = MessageType.SOS,
            sosId = "sos_e2ee_carrier",
            eventSeq = 0L,
            sentMs = nowMs,
            payload = ProtectedEmergencyPayload("Secret Victim", 12.97, 77.59, 10f, nowMs, true, "Confidential"),
            recipients = listOf(toAuthorizedRecipient(recipientId)),
            identityManager = victimMgr
        ) as SignedEncryptedMessageResult.Ready

        val carrierDecrypt = DhootaPayloadEncryptor.decryptForLocalDevice(created.message, carrierMgr)
        assertEquals(PayloadDecryptionResult.NotAuthorizedRecipient, carrierDecrypt)
    }

    @Test
    fun test21_ordinaryCarrierCanVerifyStoreAckAndForwardEncryptedEnvelope() = runBlocking {
        val (victimMgr, victimId, _) = createReadyIdentity()
        val (recipientMgr, recipientId, _) = createReadyIdentity()
        val carrierDb = newInMemoryDb()
        val (carrierMgr, _, _) = createReadyIdentity(carrierDb)
        val carrierTrust = PeerTrustManager(carrierDb)
        val carrierReplay = ReplayProtectionEngine(carrierDb)
        val carrierPersistence = DhootaPersistenceCoordinator(carrierDb, JvmAesGcmCipher())
        val nowMs = 1_700_000_000_000L

        val secretPayload = ProtectedEmergencyPayload("Priya Nair", 12.97, 77.59, 9f, nowMs, true, "Allergy info")
        val encryptedMsg = (DhootaMessageSigner.createEncryptedSignedEmergencyMessage(
            type = MessageType.SOS,
            sosId = "sos_e2ee_relay",
            eventSeq = 0L,
            sentMs = nowMs,
            payload = secretPayload,
            recipients = listOf(toAuthorizedRecipient(recipientId)),
            identityManager = victimMgr
        ) as SignedEncryptedMessageResult.Ready).message

        // Wire repository as ordinary carrier connected to victim + recipient
        val sentMessages = mutableListOf<Pair<String, DhootaMessage>>()
        DhootaStateRepository.attachPersistenceForTest(carrierPersistence)
        DhootaStateRepository.attachSecurityForTest(carrierMgr, carrierTrust, carrierReplay, enforceSecurity = true)
        DhootaStateRepository.registerBridge(object : DhootaTransportBridge {
            override fun sendToNode(attemptKey: TransferMessageKey, targetNodeId: String, message: DhootaMessage) {
                sentMessages.add(targetNodeId to message)
            }
            override fun onIncomingAlert(alert: HeldAlert) {}
            override fun stopAlarmAndCancelNotification(sosId: String) {}
            override fun onVictimSosActivated() {}
            override fun onVictimSosCancelled() {}
        })
        DhootaStateRepository.onPeerConnected("ep_victim", victimId.nodeId, "DHOOTA", nowMs)
        DhootaStateRepository.onPeerConnected("ep_recip", recipientId.nodeId, "DHOOTA", nowMs)

        // Carrier receives encrypted SOS
        DhootaStateRepository.onIncomingMessagePersisted("ep_victim", encryptedMsg, nowMs = nowMs + 500L)

        // 1. Carrier stored alert WITHOUT seeing victim's private name or coordinates
        val held = DhootaStateRepository.state.value.heldAlerts.firstOrNull { it.sosId == "sos_e2ee_relay" }
        assertNotNull(held)
        assertTrue(held!!.originVerified)
        assertTrue(held.payloadEncryptedForOthers)
        assertEquals("Protected SOS (Encrypted)", held.victimName)
        assertNull(held.lat)

        // 2. Carrier emitted a signed CUSTODY_ACK back to victim
        val sentAck = sentMessages.firstOrNull { it.first == victimId.nodeId && it.second.type == MessageType.CUSTODY_ACK }?.second
        assertNotNull("Carrier must emit signed CUSTODY_ACK after Room commit", sentAck)
        assertEquals(SECURITY_PROTOCOL_VERSION, sentAck!!.v)
        assertNotNull(sentAck.originSignature)

        // 3. Carrier forwarded intact encrypted SOS (hops = 1) to authorized recipient
        val forwardedSos = sentMessages.firstOrNull { it.first == recipientId.nodeId && it.second.type == MessageType.SOS }?.second
        assertNotNull("Carrier must forward encrypted SOS to next hop", forwardedSos)
        assertEquals(1, forwardedSos!!.hops)
        assertTrue(DhootaMessageSigner.verifyOriginSignature(forwardedSos) is SignatureVerificationResult.Valid)

        // 4. Authorized recipient decrypts the forwarded envelope cleanly!
        val decryptedAtRecipient = DhootaPayloadEncryptor.decryptForLocalDevice(forwardedSos, recipientMgr)
        assertTrue(decryptedAtRecipient is PayloadDecryptionResult.Decrypted)
        assertEquals(secretPayload, (decryptedAtRecipient as PayloadDecryptionResult.Decrypted).payload)
    }

    @Test
    fun test22_tamperedCiphertextOrAuthTagFailsDecryption() = runBlocking {
        val (victimMgr, _, _) = createReadyIdentity()
        val (recipientMgr, recipientId, _) = createReadyIdentity()
        val nowMs = 1_700_000_000_000L

        val msg = (DhootaMessageSigner.createEncryptedSignedEmergencyMessage(
            type = MessageType.SOS,
            sosId = "sos_e2ee_tamper_ct",
            eventSeq = 0L,
            sentMs = nowMs,
            payload = ProtectedEmergencyPayload("Asha", 12.97, 77.59, 10f, nowMs, true),
            recipients = listOf(toAuthorizedRecipient(recipientId)),
            identityManager = victimMgr
        ) as SignedEncryptedMessageResult.Ready).message

        val ctBytes = DeviceIdentityCrypto.decodeBase64(msg.encryptedPayload!!)!!
        ctBytes[ctBytes.lastIndex] = (ctBytes[ctBytes.lastIndex].toInt() xor 0xFF).toByte() // flip GCM auth tag bit
        val tampered = msg.copy(encryptedPayload = DeviceIdentityCrypto.encodeBase64(ctBytes))

        val res = DhootaPayloadEncryptor.decryptForLocalDevice(tampered, recipientMgr)
        assertTrue("Tampered ciphertext/tag MUST fail closed", res is PayloadDecryptionResult.AuthenticationFailed)
    }

    @Test
    fun test23_tamperedEnvelopeHeaderBreaksAadDecryption() = runBlocking {
        val (victimMgr, _, _) = createReadyIdentity()
        val (recipientMgr, recipientId, _) = createReadyIdentity()
        val nowMs = 1_700_000_000_000L

        val msg = (DhootaMessageSigner.createEncryptedSignedEmergencyMessage(
            type = MessageType.SOS,
            sosId = "sos_e2ee_aad",
            eventSeq = 0L,
            sentMs = nowMs,
            payload = ProtectedEmergencyPayload("Asha", 12.97, 77.59, 10f, nowMs, true),
            recipients = listOf(toAuthorizedRecipient(recipientId)),
            identityManager = victimMgr
        ) as SignedEncryptedMessageResult.Ready).message

        // Mutate header field bound into AES-GCM AAD
        val mutatedHeader = msg.copy(sosId = "sos_e2ee_aad_spoofed")
        val res = DhootaPayloadEncryptor.decryptForLocalDevice(mutatedHeader, recipientMgr)
        assertTrue("Header tampering MUST break GCM AAD verification", res is PayloadDecryptionResult.AuthenticationFailed)
    }

    @Test
    fun test24_missingRecipientPublicKeyFailsClosedNoPlaintextFallback() = runBlocking {
        val (victimMgr, _, _) = createReadyIdentity()
        val nowMs = 1_700_000_000_000L

        val encRes = DhootaPayloadEncryptor.encryptForRecipients(
            payload = ProtectedEmergencyPayload("Private", 12.97, 77.59, 10f, nowMs, true),
            canonicalHeaderAad = "aad".toByteArray(),
            recipients = emptyList()
        )
        assertTrue(encRes is PayloadEncryptionResult.MissingRecipientKey)

        val msgRes = DhootaMessageSigner.createEncryptedSignedEmergencyMessage(
            type = MessageType.SOS,
            sosId = "sos_no_key",
            eventSeq = 0L,
            sentMs = nowMs,
            payload = ProtectedEmergencyPayload("Private", 12.97, 77.59, 10f, nowMs, true),
            recipients = emptyList(),
            identityManager = victimMgr
        )
        assertTrue("Missing recipient key MUST fail closed without plaintext fallback", msgRes is SignedEncryptedMessageResult.FailedClosed)
    }

    // =========================================================================
    // 5. REPLAY PROTECTION & EVENT ORDERING TESTS (Tests 25–31)
    // =========================================================================

    @Test
    fun test25_duplicateMessageIdRejected() = runBlocking {
        val db = newInMemoryDb()
        val replay = ReplayProtectionEngine(db)
        val (victimMgr, victimId, _) = createReadyIdentity()
        val nowMs = 1_700_000_000_000L

        val sos = DhootaMessageSigner.signOriginMessage(
            DhootaMessage(type = MessageType.SOS, sosId = "sos_dup_1", senderId = victimId.nodeId, name = "Asha", sentMs = nowMs),
            victimMgr
        )

        assertEquals(ReplayCheckResult.Accepted, replay.evaluateAndRecord(sos, nowMs + 100L))
        val second = replay.evaluateAndRecord(sos, nowMs + 200L)
        assertTrue(second is ReplayCheckResult.DuplicateMessageRejected)
    }

    @Test
    fun test26_duplicateMessageIdStillRejectedAfterProcessRestart() = runBlocking {
        val dbName = "m3_replay_restart_${System.nanoTime()}.db"
        val (victimMgr, victimId, _) = createReadyIdentity()
        val nowMs = 1_700_000_000_000L

        val sos = DhootaMessageSigner.signOriginMessage(
            DhootaMessage(type = MessageType.SOS, sosId = "sos_restart_replay", senderId = victimId.nodeId, name = "Asha", sentMs = nowMs),
            victimMgr
        )

        val db1 = newPersistentDb(dbName)
        assertEquals(ReplayCheckResult.Accepted, ReplayProtectionEngine(db1).evaluateAndRecord(sos, nowMs + 100L))
        db1.close()

        // Reopen DB after simulated process death
        val db2 = newPersistentDb(dbName)
        val replayed = ReplayProtectionEngine(db2).evaluateAndRecord(sos, nowMs + 5_000L)
        assertTrue("Replayed messageId MUST remain rejected after restart", replayed is ReplayCheckResult.DuplicateMessageRejected)
    }

    @Test
    fun test27_olderUpdateCannotOverwriteNewerSosState() = runBlocking {
        val db = newInMemoryDb()
        val replay = ReplayProtectionEngine(db)
        val (victimMgr, victimId, _) = createReadyIdentity()
        val nowMs = 1_700_000_000_000L

        val sos0 = DhootaMessageSigner.signOriginMessage(
            DhootaMessage(type = MessageType.SOS, sosId = "sos_seq_1", senderId = victimId.nodeId, name = "Asha", sentMs = nowMs, eventSeq = 0L),
            victimMgr
        )
        val update2 = DhootaMessageSigner.signOriginMessage(
            DhootaMessage(type = MessageType.UPDATE, sosId = "sos_seq_1", senderId = victimId.nodeId, name = "Asha", lat = 12.98, lon = 77.60, sentMs = nowMs + 2_000L, eventSeq = 2L),
            victimMgr
        )
        val olderUpdate1 = DhootaMessageSigner.signOriginMessage(
            DhootaMessage(type = MessageType.UPDATE, sosId = "sos_seq_1", senderId = victimId.nodeId, name = "Asha", lat = 12.97, lon = 77.59, sentMs = nowMs + 1_000L, eventSeq = 1L),
            victimMgr
        )

        assertEquals(ReplayCheckResult.Accepted, replay.evaluateAndRecord(sos0, nowMs + 100L))
        assertEquals(ReplayCheckResult.Accepted, replay.evaluateAndRecord(update2, nowMs + 2_100L))
        val stale = replay.evaluateAndRecord(olderUpdate1, nowMs + 2_200L)
        assertTrue("Older UPDATE must NOT overwrite newer state", stale is ReplayCheckResult.StaleSequenceRejected)
    }

    @Test
    fun test28_expiredMessageRejected() = runBlocking {
        val db = newInMemoryDb()
        val replay = ReplayProtectionEngine(db)
        val (victimMgr, victimId, _) = createReadyIdentity()
        val sentMs = 1_700_000_000_000L

        val shortLived = DhootaMessageSigner.signOriginMessage(
            DhootaMessage(type = MessageType.SOS, sosId = "sos_exp", senderId = victimId.nodeId, name = "Asha", sentMs = sentMs),
            victimMgr,
            ttlMs = 60_000L
        )
        val afterExpiry = sentMs + 61_000L

        assertTrue(DhootaProtocolValidator.validateMessage(shortLived, nowMs = afterExpiry, requireSignedV2 = true) is ProtocolValidationResult.Rejected)
        assertTrue(replay.evaluateAndRecord(shortLived, nowMs = afterExpiry) is ReplayCheckResult.ExpiredMessageRejected)
    }

    @Test
    fun test29_excessivelyFutureTimestampRejected() = runBlocking {
        val db = newInMemoryDb()
        val replay = ReplayProtectionEngine(db)
        val (victimMgr, victimId, _) = createReadyIdentity()
        val nowMs = 1_700_000_000_000L
        val tooFarFuture = nowMs + MAX_FUTURE_CLOCK_SKEW_MS + 60_000L

        val futureMsg = DhootaMessageSigner.signOriginMessage(
            DhootaMessage(type = MessageType.SOS, sosId = "sos_future", senderId = victimId.nodeId, name = "Asha", sentMs = tooFarFuture),
            victimMgr
        )

        assertTrue(DhootaProtocolValidator.validateMessage(futureMsg, nowMs = nowMs, requireSignedV2 = true) is ProtocolValidationResult.Rejected)
        assertTrue(replay.evaluateAndRecord(futureMsg, nowMs = nowMs) is ReplayCheckResult.FutureTimestampRejected)
    }

    @Test
    fun test30_duplicateCustodyAckHandledIdempotently() = runBlocking {
        val db = newInMemoryDb()
        val replay = ReplayProtectionEngine(db)
        val (carrierMgr, _, _) = createReadyIdentity()
        val nowMs = 1_700_000_000_000L

        val signedAck = DhootaMessageSigner.createSignedCustodyAck(
            acknowledgedMessageKey = "SOS|sos_1|victim01|$nowMs",
            sosId = "sos_1",
            originalSenderNodeId = "victim01",
            originalPayloadDigest = "abcdef",
            identityManager = carrierMgr,
            nowMs = nowMs + 100L
        )

        assertEquals(ReplayCheckResult.Accepted, replay.evaluateAndRecord(signedAck, nowMs + 200L))
        val dup = replay.evaluateAndRecord(signedAck, nowMs + 300L)
        assertTrue("Duplicate CUSTODY_ACK must be idempotent", dup is ReplayCheckResult.DuplicateCustodyAckIdempotent)
    }

    @Test
    fun test31_cancelledSosCannotBeResurrectedAndCrossOriginCancelRejected() = runBlocking {
        val db = newInMemoryDb()
        val replay = ReplayProtectionEngine(db)
        val (victimMgr, victimId, _) = createReadyIdentity()
        val (attackerMgr, attackerId, _) = createReadyIdentity()
        val nowMs = 1_700_000_000_000L

        val sos = DhootaMessageSigner.signOriginMessage(
            DhootaMessage(type = MessageType.SOS, sosId = "sos_cancel_guard", senderId = victimId.nodeId, name = "Asha", sentMs = nowMs, eventSeq = 0L),
            victimMgr
        )
        assertEquals(ReplayCheckResult.Accepted, replay.evaluateAndRecord(sos, nowMs + 100L))

        // Cross-origin forged CANCEL from attacker targeting victim's sosId must be rejected!
        val forgedCancel = DhootaMessageSigner.signOriginMessage(
            DhootaMessage(type = MessageType.CANCEL, sosId = "sos_cancel_guard", senderId = attackerId.nodeId, name = "", sentMs = nowMs + 500L, eventSeq = 1L),
            attackerMgr
        )
        assertTrue(replay.evaluateAndRecord(forgedCancel, nowMs + 600L) is ReplayCheckResult.CrossOriginMutationRejected)

        // Authentic CANCEL from original victim succeeds and tombstones sosId
        val realCancel = DhootaMessageSigner.signOriginMessage(
            DhootaMessage(type = MessageType.CANCEL, sosId = "sos_cancel_guard", senderId = victimId.nodeId, name = "", sentMs = nowMs + 1_000L, eventSeq = 1L),
            victimMgr
        )
        assertEquals(ReplayCheckResult.Accepted, replay.evaluateAndRecord(realCancel, nowMs + 1_100L))

        // Resurrection attempt even with higher eventSeq is rejected!
        val resurrection = DhootaMessageSigner.signOriginMessage(
            DhootaMessage(type = MessageType.UPDATE, sosId = "sos_cancel_guard", senderId = victimId.nodeId, name = "Asha", sentMs = nowMs + 2_000L, eventSeq = 2L),
            victimMgr
        )
        assertTrue(replay.evaluateAndRecord(resurrection, nowMs + 2_100L) is ReplayCheckResult.CancelledSosResurrectionRejected)
    }

    // =========================================================================
    // 6. PROTOCOL VALIDATION, HARDENING, PRIVACY & MIGRATION TESTS (Tests 32–36)
    // =========================================================================

    @Test
    fun test32_malformedJsonSafelyRejected() {
        val inputs = listOf(
            "",
            "{",
            "not json at all",
            "{\"v\":2,\"type\":\"UNKNOWN_TYPE\",\"sosId\":\"s1\",\"senderId\":\"n1\"}",
            "{\"v\":2,\"type\":\"SOS\",\"sosId\":\"\",\"senderId\":\"n1\"}"
        )
        for (raw in inputs) {
            val res = DhootaProtocolValidator.validateRawPayload(raw.toByteArray(Charsets.UTF_8))
            assertTrue("Expected Rejected for '$raw'", res is ProtocolValidationResult.Rejected)
        }
    }

    @Test
    fun test33_oversizedPayloadRejected() {
        val oversized = ByteArray(MAX_WIRE_MESSAGE_BYTES + 1) { 'a'.code.toByte() }
        assertNull(DhootaProtocol.decode(oversized))
        val res = DhootaProtocolValidator.validateRawPayload(oversized)
        assertTrue(res is ProtocolValidationResult.Rejected)
        assertEquals("OVERSIZED_PAYLOAD", (res as ProtocolValidationResult.Rejected).code)
    }

    @Test
    fun test34_invalidCoordinatesRejected() = runBlocking {
        val (victimMgr, victimId, _) = createReadyIdentity()
        val nowMs = 1_700_000_000_000L

        val badLat = DhootaMessageSigner.signOriginMessage(
            DhootaMessage(type = MessageType.SOS, sosId = "sos_bad_lat", senderId = victimId.nodeId, name = "A", lat = 95.0, lon = 77.0, sentMs = nowMs),
            victimMgr
        )
        val badLon = DhootaMessageSigner.signOriginMessage(
            DhootaMessage(type = MessageType.SOS, sosId = "sos_bad_lon", senderId = victimId.nodeId, name = "A", lat = 12.0, lon = -181.0, sentMs = nowMs),
            victimMgr
        )
        val unpaired = DhootaMessageSigner.signOriginMessage(
            DhootaMessage(type = MessageType.SOS, sosId = "sos_unpaired", senderId = victimId.nodeId, name = "A", lat = 12.0, lon = null, sentMs = nowMs),
            victimMgr
        )

        assertTrue(DhootaProtocolValidator.validateMessage(badLat, nowMs + 100L, true) is ProtocolValidationResult.Rejected)
        assertTrue(DhootaProtocolValidator.validateMessage(badLon, nowMs + 100L, true) is ProtocolValidationResult.Rejected)
        assertTrue(DhootaProtocolValidator.validateMessage(unpaired, nowMs + 100L, true) is ProtocolValidationResult.Rejected)
    }

    @Test
    fun test35_unsupportedProtocolVersionAndInvalidHopsRejected() = runBlocking {
        val (victimMgr, victimId, _) = createReadyIdentity()
        val nowMs = 1_700_000_000_000L

        val valid = DhootaMessageSigner.signOriginMessage(
            DhootaMessage(type = MessageType.SOS, sosId = "sos_hops", senderId = victimId.nodeId, name = "A", sentMs = nowMs),
            victimMgr
        )

        val unsupportedVersionJson = """{"v":99,"type":"SOS","sosId":"s1","senderId":"n1","name":"A","sentMs":$nowMs,"hops":0}"""
        assertNull(DhootaProtocol.decodeFromString(unsupportedVersionJson))

        val negativeHops = valid.copy(hops = -1)
        val tooManyHops = valid.copy(hops = 4)
        assertTrue(DhootaProtocolValidator.validateMessage(negativeHops, nowMs + 100L, true) is ProtocolValidationResult.Rejected)
        assertTrue(DhootaProtocolValidator.validateMessage(tooManyHops, nowMs + 100L, true) is ProtocolValidationResult.Rejected)
    }

    @Test
    fun test36_connectionRateLimiterPrivacySafeDiscoveryAndMigrationV2ToV3() = runBlocking {
        // 1. Privacy-safe Nearby advertisement omits user name and all PII
        val advertised = DhootaProtocol.formatPrivacySafeAdvertisedName("0123456789abcdef")
        assertEquals("DHOOTA|0123456789abcdef", advertised)
        assertFalse(advertised.contains("Asha"))
        assertEquals("0123456789abcdef", DhootaProtocol.parseAdvertisedName(advertised).nodeId)

        // 2. Connection flood rate limiting rejects abusive bursts
        val limiter = ConnectionRateLimiter(windowMs = 30_000L, maxPerSourceInWindow = 2, maxGlobalInWindow = 5)
        assertTrue(limiter.allowAttempt("attacker|ep1", 10_000L))
        assertTrue(limiter.allowAttempt("attacker|ep1", 10_100L))
        assertFalse("3rd rapid connection attempt from same source must be rate-limited", limiter.allowAttempt("attacker|ep1", 10_200L))
        assertTrue("Allowed again after window expires", limiter.allowAttempt("attacker|ep1", 41_000L))

        // 3. Non-destructive Room migration v2 -> v3 preserves M2 records and creates M3 security tables
        val dbName = "m3_migration_v2_v3_${System.nanoTime()}.db"
        val dbFile = context.getDatabasePath(dbName)
        dbFile.parentFile?.mkdirs()
        tempDbFiles.add(dbFile)

        // Create a real SQLite schema v2 database using exact DDL from 2.json with an existing M2 message row
        SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { sqlite ->
            sqlite.execSQL(
                "CREATE TABLE IF NOT EXISTS `messages` (`message_key` TEXT NOT NULL, `sos_id` TEXT NOT NULL, `message_type` TEXT NOT NULL, `origin_node_id` TEXT NOT NULL, `immediate_sender_node_id` TEXT, `created_at_ms` INTEGER NOT NULL, `expires_at_ms` INTEGER NOT NULL, `hop_count` INTEGER NOT NULL, `max_hop_count` INTEGER NOT NULL, `encrypted_payload_blob` BLOB NOT NULL, `payload_iv` BLOB NOT NULL, `payload_integrity_hash` TEXT NOT NULL, `received_at_ms` INTEGER NOT NULL, `lifecycle_state` TEXT NOT NULL, `is_own_message` INTEGER NOT NULL, PRIMARY KEY(`message_key`))"
            )
            sqlite.execSQL("CREATE INDEX IF NOT EXISTS `index_messages_sos_id` ON `messages` (`sos_id`)")
            sqlite.execSQL("CREATE INDEX IF NOT EXISTS `index_messages_expires_at` ON `messages` (`expires_at_ms`)")
            sqlite.execSQL(
                "CREATE TABLE IF NOT EXISTS `outbox_entries` (`transfer_key` TEXT NOT NULL, `message_key` TEXT NOT NULL, `sos_id` TEXT NOT NULL, `message_type` TEXT NOT NULL, `sender_id` TEXT NOT NULL, `sent_ms` INTEGER NOT NULL, `target_node_id` TEXT NOT NULL, `transfer_state` TEXT NOT NULL, `attempt_count` INTEGER NOT NULL, `next_retry_at_ms` INTEGER NOT NULL, `last_attempt_at_ms` INTEGER NOT NULL, `last_failure_reason` TEXT, `created_at_ms` INTEGER NOT NULL, `custody_confirmed_at_ms` INTEGER, `last_reconciled_at_ms` INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(`transfer_key`))"
            )
            sqlite.execSQL("CREATE INDEX IF NOT EXISTS `index_outbox_entries_message_key` ON `outbox_entries` (`message_key`)")
            sqlite.execSQL("CREATE INDEX IF NOT EXISTS `index_outbox_entries_target_state` ON `outbox_entries` (`target_node_id`, `transfer_state`)")
            sqlite.execSQL(
                "CREATE TABLE IF NOT EXISTS `inbox_entries` (`message_key` TEXT NOT NULL, `sos_id` TEXT NOT NULL, `immediate_sender_node_id` TEXT NOT NULL, `persisted_at_ms` INTEGER NOT NULL, `admission_state` TEXT NOT NULL, `alert_presented` INTEGER NOT NULL, `ack_state` TEXT NOT NULL, PRIMARY KEY(`message_key`))"
            )
            sqlite.execSQL("CREATE INDEX IF NOT EXISTS `index_inbox_entries_sos_id` ON `inbox_entries` (`sos_id`)")
            sqlite.execSQL(
                "CREATE TABLE IF NOT EXISTS `custody_acks` (`ack_id` TEXT NOT NULL, `acknowledged_message_key` TEXT NOT NULL, `sos_id` TEXT NOT NULL, `original_sender_node_id` TEXT NOT NULL, `acknowledging_node_id` TEXT NOT NULL, `direction` TEXT NOT NULL, `target_node_id` TEXT NOT NULL, `created_at_ms` INTEGER NOT NULL, `delivery_state` TEXT NOT NULL, `retry_at_ms` INTEGER NOT NULL, `attempt_count` INTEGER NOT NULL, PRIMARY KEY(`ack_id`))"
            )
            sqlite.execSQL("CREATE INDEX IF NOT EXISTS `index_custody_acks_acknowledged_message_key` ON `custody_acks` (`acknowledged_message_key`)")
            sqlite.execSQL("CREATE INDEX IF NOT EXISTS `index_custody_acks_sos_id` ON `custody_acks` (`sos_id`)")
            sqlite.execSQL(
                "CREATE TABLE IF NOT EXISTS `transfer_attempts` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `transfer_key` TEXT NOT NULL, `message_key` TEXT NOT NULL, `sos_id` TEXT NOT NULL, `message_type` TEXT NOT NULL, `target_node_id` TEXT NOT NULL, `attempt_number` INTEGER NOT NULL, `payload_id` INTEGER, `endpoint_id` TEXT, `transfer_state` TEXT NOT NULL, `failure_reason` TEXT, `created_at_ms` INTEGER NOT NULL, `updated_at_ms` INTEGER NOT NULL, `retry_eligible` INTEGER NOT NULL)"
            )
            sqlite.execSQL("CREATE INDEX IF NOT EXISTS `index_transfer_attempts_transfer_key` ON `transfer_attempts` (`transfer_key`)")
            sqlite.execSQL("CREATE INDEX IF NOT EXISTS `index_transfer_attempts_sos_id` ON `transfer_attempts` (`sos_id`)")
            sqlite.execSQL(
                "CREATE TABLE IF NOT EXISTS `routing_state` (`record_key` TEXT NOT NULL, `kind` TEXT NOT NULL, `sos_id` TEXT NOT NULL, `node_id` TEXT NOT NULL, `detail` TEXT NOT NULL, `created_at_ms` INTEGER NOT NULL, `expires_at_ms` INTEGER NOT NULL, PRIMARY KEY(`record_key`))"
            )
            sqlite.execSQL("CREATE INDEX IF NOT EXISTS `index_routing_state_kind_sos_id` ON `routing_state` (`kind`, `sos_id`)")
            sqlite.execSQL(
                """
                INSERT INTO messages VALUES (
                    'SOS|sos_legacy_v2|nodeA|1700000000000',
                    'sos_legacy_v2',
                    'SOS',
                    'nodeA',
                    'nodeA',
                    1700000000000,
                    1700086400000,
                    0,
                    3,
                    X'010203',
                    X'0102030405060708090A0B0C',
                    'hash_v2',
                    1700000000100,
                    'ACTIVE_CARRIER',
                    0
                )
                """.trimIndent()
            )
            sqlite.version = 2
        }

        // Open with Room v3 + MIGRATION_2_3
        val migratedDb = newPersistentDb(dbName)
        val preserved = migratedDb.messageDao().getByKey("SOS|sos_legacy_v2|nodeA|1700000000000")
        assertNotNull("MIGRATION_2_3 MUST preserve existing M2 messages", preserved)
        assertEquals("sos_legacy_v2", preserved!!.sosId)

        // Verify new M3 tables are operational on migrated DB
        val (migratedIdentityMgr, _, _) = createReadyIdentity(migratedDb)
        assertNotNull(migratedIdentityMgr.currentIdentityOrNull())
        assertNotNull(migratedDb.deviceIdentityDao().getLocalIdentity())
    }
}
