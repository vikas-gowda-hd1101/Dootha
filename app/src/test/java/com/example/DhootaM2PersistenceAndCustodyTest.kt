package com.example

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.example.core.DhootaMessage
import com.example.core.DhootaProtocol
import com.example.core.DhootaStateRepository
import com.example.core.DhootaTransportBridge
import com.example.core.HeldAlert
import com.example.core.LocationFix
import com.example.core.MessageType
import com.example.core.NearbyTransferStatus
import com.example.core.SosPhase
import com.example.core.TransferMessageKey
import com.example.core.TransferState
import com.example.core.TransportDiagnosticEvent
import com.example.core.TransportDiagnosticLogger
import com.example.persistence.CanonicalMessageKey
import com.example.persistence.CustodyAckDeliveryStates
import com.example.persistence.CustodyAckDirections
import com.example.persistence.CustodyAckEntity
import com.example.persistence.CustodyAckProcessResult
import com.example.persistence.DhootaDatabase
import com.example.persistence.DhootaPersistenceCoordinator
import com.example.persistence.EncryptedPayload
import com.example.persistence.InboxAdmissionStates
import com.example.persistence.InboxEntity
import com.example.persistence.IncomingAdmissionResult
import com.example.persistence.JvmAesGcmCipher
import com.example.persistence.LocalEncryptionException
import com.example.persistence.LocalRetentionPolicy
import com.example.persistence.MessageEntity
import com.example.persistence.MessageLifecycleStates
import com.example.persistence.OutboxDeliveryStates
import com.example.persistence.OutboxEntity
import com.example.persistence.PayloadCipher
import com.example.persistence.PayloadIntegrity
import com.example.persistence.RoutingStateKinds
import com.example.persistence.SensitivePayloadCodec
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
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DhootaM2PersistenceAndCustodyTest {

    private lateinit var context: Context
    private val openDatabases = mutableListOf<DhootaDatabase>()
    private val tempDbNames = mutableListOf<String>()

    private class RecordingBridge : DhootaTransportBridge {
        val sent = mutableListOf<Triple<TransferMessageKey, String, DhootaMessage>>()
        val alerted = mutableListOf<HeldAlert>()
        val stoppedAlerts = mutableListOf<String>()
        var nextPayloadId = 1_000L

        override fun sendToNode(attemptKey: TransferMessageKey, targetNodeId: String, message: DhootaMessage) {
            sent += Triple(attemptKey, targetNodeId, message)
        }

        override fun onIncomingAlert(alert: HeldAlert) {
            alerted += alert
        }

        override fun stopAlarmAndCancelNotification(sosId: String) {
            stoppedAlerts += sosId
        }

        override fun onVictimSosActivated() = Unit
        override fun onVictimSosCancelled() = Unit
    }

    private class RecordingLogger : TransportDiagnosticLogger {
        val events = mutableListOf<TransportDiagnosticEvent>()
        override fun log(event: TransportDiagnosticEvent) {
            events += event
        }
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        DhootaStateRepository.resetForTest(userName = "CarrierA", setupCompleted = true, localNodeId = "car00001")
    }

    @After
    fun tearDown() {
        DhootaStateRepository.resetForTest()
        openDatabases.forEach { runCatching { it.close() } }
        openDatabases.clear()
        tempDbNames.forEach { name ->
            runCatching { context.deleteDatabase(name) }
        }
        tempDbNames.clear()
    }

    private fun newInMemoryCoordinator(
        cipher: PayloadCipher = JvmAesGcmCipher(),
        policy: LocalRetentionPolicy = LocalRetentionPolicy()
    ): DhootaPersistenceCoordinator {
        val db = DhootaDatabase.createInMemory(context)
        openDatabases += db
        return DhootaPersistenceCoordinator(db, cipher, policy)
    }

    private fun newFileDbName(): String {
        val name = "dhoota_m2_test_${UUID.randomUUID().toString().replace("-", "").take(10)}.db"
        tempDbNames += name
        return name
    }

    private fun openFileCoordinator(
        dbName: String,
        cipher: PayloadCipher = JvmAesGcmCipher(),
        policy: LocalRetentionPolicy = LocalRetentionPolicy()
    ): DhootaPersistenceCoordinator {
        val db = DhootaDatabase.createPersistent(context, dbName)
        openDatabases += db
        return DhootaPersistenceCoordinator(db, cipher, policy)
    }

    private fun sampleSos(
        sosId: String = "sos_m2_1",
        senderId: String = "vic00001",
        name: String = "Priya Nair",
        lat: Double = 12.97189,
        lon: Double = 77.59456,
        sentMs: Long = 10_000L,
        hops: Int = 0
    ): DhootaMessage = DhootaMessage(
        type = MessageType.SOS,
        sosId = sosId,
        senderId = senderId,
        name = name,
        lat = lat,
        lon = lon,
        accM = 8f,
        fixTimeMs = sentMs - 1_000L,
        live = true,
        sentMs = sentMs,
        hops = hops
    )

    // 1. Incoming SOS persists message, inbox, upstream route, pending custody ACK, and forwarding outbox in a Room transaction
    @Test
    fun test01_incomingSosPersistsAllRecordsTransactionally() = runBlocking {
        val coordinator = newInMemoryCoordinator()
        val sos = sampleSos()
        val msgKey = CanonicalMessageKey.forMessage(sos)

        val result = coordinator.admitIncomingMessageTransactionally(
            fromNodeId = "vic00001",
            localNodeId = "car00001",
            message = sos,
            connectedTargets = setOf("vic00001", "car00002", "car00003"),
            nowMs = 11_000L
        )

        assertTrue(result is IncomingAdmissionResult.AdmittedNew)
        val admitted = result as IncomingAdmissionResult.AdmittedNew
        assertEquals(msgKey, admitted.messageKey)
        assertEquals(listOf("car00002", "car00003"), admitted.forwardTargets.sorted())

        val storedMsg = coordinator.database.messageDao().getByKey(msgKey)
        assertNotNull(storedMsg)
        assertEquals(sos.sosId, storedMsg!!.sosId)
        assertEquals(MessageLifecycleStates.ACTIVE_INCOMING, storedMsg.lifecycleState)

        val inbox = coordinator.database.inboxDao().getByKey(msgKey)
        assertNotNull(inbox)
        assertEquals(InboxAdmissionStates.ADMITTED, inbox!!.admissionState)

        val upstreams = coordinator.database.routingStateDao()
            .getByKindAndSos(RoutingStateKinds.UPSTREAM_NODE, sos.sosId)
        assertEquals(listOf("vic00001"), upstreams.map { it.nodeId })

        val outboundAcks = coordinator.database.custodyAckDao().getPendingOutbound()
        assertEquals(1, outboundAcks.size)
        assertEquals(msgKey, outboundAcks.first().acknowledgedMessageKey)
        assertEquals("vic00001", outboundAcks.first().targetNodeId)

        val outbox = coordinator.database.outboxDao().getBySosId(sos.sosId)
        assertEquals(setOf("car00002", "car00003"), outbox.map { it.targetNodeId }.toSet())
    }

    // 2. Custody ACK is emitted ONLY AFTER the Room transaction commits
    @Test
    fun test02_custodyAckEmittedOnlyAfterRoomCommit() = runBlocking {
        val coordinator = newInMemoryCoordinator()
        val bridge = RecordingBridge()
        DhootaStateRepository.resetForTest(userName = "CarrierA", setupCompleted = true, localNodeId = "car00001")
        DhootaStateRepository.attachPersistenceForTest(coordinator)
        DhootaStateRepository.registerBridge(bridge)
        DhootaStateRepository.onPeerConnected("ep_vic", "vic00001", "Priya", nowMs = 10_000L)

        val sos = sampleSos()
        val msgKey = CanonicalMessageKey.forMessage(sos)

        // Verify before admission DB has 0 messages and bridge sent 0 ACKs
        assertNull(coordinator.database.messageDao().getByKey(msgKey))
        assertTrue(bridge.sent.none { it.third.type == MessageType.CUSTODY_ACK })

        DhootaStateRepository.onIncomingMessagePersisted("ep_vic", sos, nowMs = 11_000L)

        // After commit, both the DB record AND the emitted CUSTODY_ACK exist
        assertNotNull(coordinator.database.messageDao().getByKey(msgKey))
        val sentAcks = bridge.sent.filter { it.third.type == MessageType.CUSTODY_ACK }
        assertEquals(1, sentAcks.size)
        assertEquals("vic00001", sentAcks.first().second)
        assertEquals(msgKey, sentAcks.first().third.ackMessageKey)
        assertEquals("car00001", sentAcks.first().third.senderId)
    }

    // 3. Persistence failure rolls back and emits NO custody ACK
    @Test
    fun test03_persistenceFailureRollsBackAndEmitsNoCustodyAck() = runBlocking {
        val coordinator = newInMemoryCoordinator()
        val bridge = RecordingBridge()
        DhootaStateRepository.resetForTest(userName = "CarrierA", setupCompleted = true, localNodeId = "car00001")
        DhootaStateRepository.attachPersistenceForTest(coordinator)
        DhootaStateRepository.registerBridge(bridge)
        DhootaStateRepository.onPeerConnected("ep_vic", "vic00001", "Priya", nowMs = 10_000L)

        val sos = sampleSos(sosId = "sos_fail_tx")
        val msgKey = CanonicalMessageKey.forMessage(sos)

        DhootaStateRepository.onIncomingMessagePersisted(
            fromEndpointId = "ep_vic",
            message = sos,
            nowMs = 11_000L,
            simulatePersistenceFailure = true
        )

        // Room transaction rolled back completely
        assertNull(coordinator.database.messageDao().getByKey(msgKey))
        assertNull(coordinator.database.inboxDao().getByKey(msgKey))
        assertTrue(coordinator.database.custodyAckDao().getAll().isEmpty())
        assertTrue(coordinator.database.outboxDao().getAll().isEmpty())
        // ZERO CUSTODY_ACK emitted and ZERO alert triggered
        assertTrue(bridge.sent.none { it.third.type == MessageType.CUSTODY_ACK })
        assertTrue(bridge.alerted.isEmpty())
        assertNotNull(DhootaStateRepository.state.value.localStorageError)
    }

    // 4. Duplicate incoming message with matching hash does NOT create a second incident/message and DOES re-emit CUSTODY_ACK
    @Test
    fun test04_duplicateMatchingHashDoesNotDuplicateAndReEmitsCustodyAck() = runBlocking {
        val coordinator = newInMemoryCoordinator()
        val bridge = RecordingBridge()
        DhootaStateRepository.resetForTest(userName = "CarrierA", setupCompleted = true, localNodeId = "car00001")
        DhootaStateRepository.attachPersistenceForTest(coordinator)
        DhootaStateRepository.registerBridge(bridge)
        DhootaStateRepository.onPeerConnected("ep_vic", "vic00001", "Priya", nowMs = 10_000L)

        val sos = sampleSos(sosId = "sos_dup_1")
        DhootaStateRepository.onIncomingMessagePersisted("ep_vic", sos, nowMs = 11_000L)
        assertEquals(1, bridge.alerted.size)
        assertEquals(1, bridge.sent.count { it.third.type == MessageType.CUSTODY_ACK })

        // First ACK fails/drops so sender retries at t=15_000L
        val firstAckKey = bridge.sent.first { it.third.type == MessageType.CUSTODY_ACK }.first
        DhootaStateRepository.onSendPayloadTaskFailed(firstAckKey, "LINK_DROP", nowMs = 12_000L)

        // Duplicate identical SOS arrives again
        DhootaStateRepository.onIncomingMessagePersisted("ep_vic", sos, nowMs = 15_000L)

        // Still ONLY 1 message row, still ONLY 1 alert triggered, and a second CUSTODY_ACK emitted!
        assertEquals(1, coordinator.database.messageDao().countAll())
        assertEquals(1, bridge.alerted.size)
        assertEquals(2, bridge.sent.count { it.third.type == MessageType.CUSTODY_ACK })
    }

    // 5. Conflicting payload hash for existing key is rejected & logged as INTEGRITY_CONFLICT without overwriting or ACKing
    @Test
    fun test05_conflictingPayloadHashRejectedWithoutOverwriteOrAck() = runBlocking {
        val coordinator = newInMemoryCoordinator()
        val bridge = RecordingBridge()
        val logger = RecordingLogger()
        DhootaStateRepository.resetForTest(
            userName = "CarrierA",
            setupCompleted = true,
            localNodeId = "car00001",
            logger = logger
        )
        DhootaStateRepository.attachPersistenceForTest(coordinator)
        DhootaStateRepository.registerBridge(bridge)
        DhootaStateRepository.onPeerConnected("ep_vic", "vic00001", "Priya", nowMs = 10_000L)

        val original = sampleSos(sosId = "sos_conflict_1", name = "Priya Nair", lat = 12.97189)
        val msgKey = CanonicalMessageKey.forMessage(original)
        DhootaStateRepository.onIncomingMessagePersisted("ep_vic", original, nowMs = 11_000L)
        val originalStored = coordinator.database.messageDao().getByKey(msgKey)!!
        val acksBeforeConflict = bridge.sent.count { it.third.type == MessageType.CUSTODY_ACK }

        // Same canonical key (type, sosId, senderId, sentMs) but altered payload fields
        val tampered = original.copy(name = "Tampered Name", lat = 99.0)
        DhootaStateRepository.onIncomingMessagePersisted("ep_vic", tampered, nowMs = 12_000L)

        // Original row unchanged
        val afterConflict = coordinator.database.messageDao().getByKey(msgKey)!!
        assertEquals(originalStored.payloadIntegrityHash, afterConflict.payloadIntegrityHash)
        assertTrue(originalStored.encryptedPayloadBlob.contentEquals(afterConflict.encryptedPayloadBlob))
        // No new CUSTODY_ACK emitted
        assertEquals(acksBeforeConflict, bridge.sent.count { it.third.type == MessageType.CUSTODY_ACK })
        // Conflict recorded in routing_state and diagnostic events
        val conflicts = coordinator.database.routingStateDao()
            .getByKindAndSos(RoutingStateKinds.INTEGRITY_CONFLICT, original.sosId)
        assertEquals(1, conflicts.size)
        assertTrue(logger.events.any { it.event == "INTEGRITY_CONFLICT_REJECTED" })
    }

    // 6. PayloadTransferUpdate.Status.SUCCESS moves OutboxEntity ONLY to TRANSPORT_COMPLETED_AWAITING_CUSTODY, NOT CUSTODY_CONFIRMED
    @Test
    fun test06_transportSuccessMovesOnlyToAwaitingCustodyNotConfirmed() = runBlocking {
        val coordinator = newInMemoryCoordinator()
        val bridge = RecordingBridge()
        DhootaStateRepository.resetForTest(userName = "VictimA", setupCompleted = true, localNodeId = "vic00001")
        DhootaStateRepository.attachPersistenceForTest(coordinator)
        DhootaStateRepository.registerBridge(bridge)
        DhootaStateRepository.onPeerConnected("ep_car", "car00001", "Carrier1", nowMs = 10_000L)

        DhootaStateRepository.activateAndBroadcastOwnSosPersisted(
            fix = LocationFix(12.9716, 77.5946, 10f, 10_000L, true),
            nowMs = 10_500L
        )
        val (attemptKey, _, _) = bridge.sent.single()
        DhootaStateRepository.onOutgoingPayloadBound(attemptKey, 501L, "ep_car", nowMs = 10_600L)
        DhootaStateRepository.onSendPayloadAccepted(attemptKey, 501L, "ep_car", nowMs = 10_700L)
        DhootaStateRepository.onPayloadTransferUpdatePersisted(501L, NearbyTransferStatus.SUCCESS, nowMs = 11_000L)

        val outbox = coordinator.database.outboxDao().getByKey(attemptKey.keyString)!!
        assertEquals(OutboxDeliveryStates.TRANSPORT_COMPLETED_AWAITING_CUSTODY, outbox.transferState)
        assertNull(outbox.custodyConfirmedAtMs)

        val ownSos = DhootaStateRepository.state.value.ownSos!!
        assertTrue("car00001" in ownSos.transportCompletedNodeIds)
        assertTrue("car00001" in ownSos.awaitingCustodyNodeIds)
        assertTrue(ownSos.custodyConfirmedNodeIds.isEmpty())
    }

    // 7. Matching CUSTODY_ACK confirms ONLY expected target node and preserves message for other peers
    @Test
    fun test07_matchingCustodyAckConfirmsOnlyExpectedTargetAndPreservesForOthers() = runBlocking {
        val coordinator = newInMemoryCoordinator()
        val bridge = RecordingBridge()
        DhootaStateRepository.resetForTest(userName = "VictimA", setupCompleted = true, localNodeId = "vic00001")
        DhootaStateRepository.attachPersistenceForTest(coordinator)
        DhootaStateRepository.registerBridge(bridge)
        DhootaStateRepository.onPeerConnected("ep_c1", "car00001", "Carrier1", nowMs = 10_000L)
        DhootaStateRepository.onPeerConnected("ep_c2", "car00002", "Carrier2", nowMs = 10_000L)

        DhootaStateRepository.activateAndBroadcastOwnSosPersisted(
            fix = LocationFix(12.9716, 77.5946, 10f, 10_000L, true),
            nowMs = 10_500L
        )
        val c1Send = bridge.sent.first { it.second == "car00001" }
        val c2Send = bridge.sent.first { it.second == "car00002" }
        val msgKey = CanonicalMessageKey.forMessage(c1Send.third)

        // Both finish transport
        DhootaStateRepository.onOutgoingPayloadBound(c1Send.first, 601L, "ep_c1", nowMs = 10_600L)
        DhootaStateRepository.onPayloadTransferUpdatePersisted(601L, NearbyTransferStatus.SUCCESS, nowMs = 10_700L)
        DhootaStateRepository.onOutgoingPayloadBound(c2Send.first, 602L, "ep_c2", nowMs = 10_600L)
        DhootaStateRepository.onPayloadTransferUpdatePersisted(602L, NearbyTransferStatus.SUCCESS, nowMs = 10_700L)

        // Only car00001 returns a durable CUSTODY_ACK
        val ackFromC1 = DhootaProtocol.createCustodyAck(
            acknowledgedMessageKey = msgKey,
            sosId = c1Send.third.sosId,
            originalSenderNodeId = "vic00001",
            acknowledgingNodeId = "car00001",
            nowMs = 11_000L
        )
        DhootaStateRepository.onIncomingMessagePersisted("ep_c1", ackFromC1, nowMs = 11_000L)

        val c1Outbox = coordinator.database.outboxDao().getByKey(c1Send.first.keyString)!!
        val c2Outbox = coordinator.database.outboxDao().getByKey(c2Send.first.keyString)!!
        assertEquals(OutboxDeliveryStates.CUSTODY_CONFIRMED, c1Outbox.transferState)
        assertNotNull(c1Outbox.custodyConfirmedAtMs)
        assertEquals(OutboxDeliveryStates.TRANSPORT_COMPLETED_AWAITING_CUSTODY, c2Outbox.transferState)
        assertNull(c2Outbox.custodyConfirmedAtMs)

        // Stored message preserved for car00002 and future peers
        assertNotNull(coordinator.database.messageDao().getByKey(msgKey))
        assertEquals(setOf("car00001"), DhootaStateRepository.state.value.ownSos!!.custodyConfirmedNodeIds)
        assertEquals(setOf("car00002"), DhootaStateRepository.state.value.ownSos!!.awaitingCustodyNodeIds)
    }

    // 8. Unexpected-node or mismatched-key CUSTODY_ACK is rejected and does NOT confirm custody
    @Test
    fun test08_unexpectedNodeCustodyAckIsRejected() = runBlocking {
        val coordinator = newInMemoryCoordinator()
        val bridge = RecordingBridge()
        DhootaStateRepository.resetForTest(userName = "VictimA", setupCompleted = true, localNodeId = "vic00001")
        DhootaStateRepository.attachPersistenceForTest(coordinator)
        DhootaStateRepository.registerBridge(bridge)
        DhootaStateRepository.onPeerConnected("ep_c1", "car00001", "Carrier1", nowMs = 10_000L)
        DhootaStateRepository.onPeerConnected("ep_rogue", "rogue999", "Other", nowMs = 10_000L)

        DhootaStateRepository.activateAndBroadcastOwnSosPersisted(null, nowMs = 10_500L)
        val c1Send = bridge.sent.first { it.second == "car00001" }
        val msgKey = CanonicalMessageKey.forMessage(c1Send.third)
        DhootaStateRepository.onOutgoingPayloadBound(c1Send.first, 701L, "ep_c1", nowMs = 10_600L)
        DhootaStateRepository.onPayloadTransferUpdatePersisted(701L, NearbyTransferStatus.SUCCESS, nowMs = 10_700L)

        // Spoofed/unexpected ACK claiming car00001's identity from ep_rogue (fromNodeId = rogue999)
        val spoofedAck = DhootaProtocol.createCustodyAck(
            acknowledgedMessageKey = msgKey,
            sosId = c1Send.third.sosId,
            originalSenderNodeId = "vic00001",
            acknowledgingNodeId = "car00001",
            nowMs = 11_000L
        )
        DhootaStateRepository.onIncomingMessagePersisted("ep_rogue", spoofedAck, nowMs = 11_000L)

        // Also test an ACK for a non-existent message key from car00001
        val wrongKeyAck = DhootaProtocol.createCustodyAck(
            acknowledgedMessageKey = "SOS|nonexistent|vic00001|999",
            sosId = c1Send.third.sosId,
            originalSenderNodeId = "vic00001",
            acknowledgingNodeId = "car00001",
            nowMs = 11_100L
        )
        val directResult = coordinator.processIncomingCustodyAckTransactionally("car00001", wrongKeyAck, 11_100L)
        assertTrue(directResult is CustodyAckProcessResult.Rejected)

        val c1Outbox = coordinator.database.outboxDao().getByKey(c1Send.first.keyString)!!
        assertEquals(OutboxDeliveryStates.TRANSPORT_COMPLETED_AWAITING_CUSTODY, c1Outbox.transferState)
        assertTrue(DhootaStateRepository.state.value.ownSos!!.custodyConfirmedNodeIds.isEmpty())
    }

    // 9. Missing CUSTODY_ACK after TRANSPORT_COMPLETED_AWAITING_CUSTODY triggers bounded retry
    @Test
    fun test09_missingCustodyAckTriggersBoundedRetryAndDuplicateReAck() = runBlocking {
        val policy = LocalRetentionPolicy(custodyAckTimeoutMs = 5_000L)
        val coordinator = newInMemoryCoordinator(policy = policy)
        val bridge = RecordingBridge()
        DhootaStateRepository.resetForTest(userName = "VictimA", setupCompleted = true, localNodeId = "vic00001")
        DhootaStateRepository.attachPersistenceForTest(coordinator)
        DhootaStateRepository.registerBridge(bridge)
        DhootaStateRepository.onPeerConnected("ep_c1", "car00001", "Carrier1", nowMs = 10_000L)

        DhootaStateRepository.activateAndBroadcastOwnSosPersisted(null, nowMs = 10_500L)
        val (attemptKey, _, sosMsg) = bridge.sent.single()
        DhootaStateRepository.onOutgoingPayloadBound(attemptKey, 801L, "ep_c1", nowMs = 10_600L)
        DhootaStateRepository.onPayloadTransferUpdatePersisted(801L, NearbyTransferStatus.SUCCESS, nowMs = 11_000L)

        // Before timeout (t=14_000L): no retry yet
        DhootaStateRepository.processAwaitingCustodyRetriesNow(nowMs = 14_000L)
        assertEquals(1, bridge.sent.size)

        // Past timeout (t=17_000L): bounded retry triggers!
        DhootaStateRepository.processAwaitingCustodyRetriesNow(nowMs = 17_000L)
        assertEquals(2, bridge.sent.size)
        assertEquals(attemptKey, bridge.sent.last().first)

        // Receiver already stored it earlier; receiving the duplicate re-emits CUSTODY_ACK without creating a second record
        val receiverCoord = newInMemoryCoordinator()
        val firstAdmit = receiverCoord.admitIncomingMessageTransactionally("vic00001", "car00001", sosMsg, setOf("vic00001"), 11_000L)
        assertTrue(firstAdmit is IncomingAdmissionResult.AdmittedNew)
        val dupAdmit = receiverCoord.admitIncomingMessageTransactionally("vic00001", "car00001", sosMsg, setOf("vic00001"), 17_100L)
        assertTrue(dupAdmit is IncomingAdmissionResult.DuplicateReAck)
        assertEquals(1, receiverCoord.database.messageDao().countAll())
    }

    // 10. Sensitive fields encrypted at rest with fresh random IV per record; zero plaintext PII in SQLite
    @Test
    fun test10_sensitiveFieldsEncryptedAtRestWithFreshIvAndZeroPlaintextInSqlite() = runBlocking {
        val dbName = newFileDbName()
        val cipher = JvmAesGcmCipher()
        val coordinator = openFileCoordinator(dbName, cipher)

        val secretName = "Ananya_Sensitive_98765"
        val secretLat = 28.613939
        val secretLon = 77.209021
        val sos1 = sampleSos(sosId = "sos_enc_1", name = secretName, lat = secretLat, lon = secretLon, sentMs = 10_000L)
        val sos2 = sampleSos(sosId = "sos_enc_2", name = secretName, lat = secretLat, lon = secretLon, sentMs = 10_001L)

        coordinator.admitIncomingMessageTransactionally("vic00001", "car00001", sos1, emptySet(), 10_500L)
        coordinator.admitIncomingMessageTransactionally("vic00001", "car00001", sos2, emptySet(), 10_501L)

        val row1 = coordinator.database.messageDao().getByKey(CanonicalMessageKey.forMessage(sos1))!!
        val row2 = coordinator.database.messageDao().getByKey(CanonicalMessageKey.forMessage(sos2))!!

        // Fresh random 12-byte IV per record -> distinct IVs and distinct ciphertexts for identical sensitive content
        assertEquals(12, row1.payloadIv.size)
        assertEquals(12, row2.payloadIv.size)
        assertFalse(row1.payloadIv.contentEquals(row2.payloadIv))
        assertFalse(row1.encryptedPayloadBlob.contentEquals(row2.encryptedPayloadBlob))

        // Verify decryption round-trip succeeds
        val decrypted = SensitivePayloadCodec.decode(cipher.decrypt(row1.encryptedPayloadBlob, row1.payloadIv))!!
        assertEquals(secretName, decrypted.victimName)
        assertEquals(secretLat, decrypted.lat!!, 0.000001)
        assertEquals(secretLon, decrypted.lon!!, 0.000001)

        // Close Room and inspect raw SQLite file bytes + schema columns directly
        coordinator.database.close()
        val dbFile: File = context.getDatabasePath(dbName)
        val rawText = dbFile.readBytes().toString(Charsets.ISO_8859_1)
        assertFalse("Raw SQLite file must NOT contain plaintext victim name", rawText.contains(secretName))
        assertFalse("Raw SQLite file must NOT contain plaintext latitude", rawText.contains("28.613939"))
        assertFalse("Raw SQLite file must NOT contain plaintext longitude", rawText.contains("77.209021"))

        val sqlite = SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READONLY)
        try {
            val cols = mutableListOf<String>()
            sqlite.rawQuery("PRAGMA table_info(messages)", null).use { c ->
                while (c.moveToNext()) cols += c.getString(1)
            }
            assertFalse(cols.contains("victim_name"))
            assertFalse(cols.contains("name"))
            assertFalse(cols.contains("lat"))
            assertFalse(cols.contains("lon"))
            assertFalse(cols.contains("phone"))
            assertFalse(cols.contains("medical_notes"))
            assertTrue(cols.contains("encrypted_payload_blob"))
            assertTrue(cols.contains("payload_iv"))
        } finally {
            sqlite.close()
        }
    }

    // 11. Key invalidation / unreadable key surfaces error cleanly and NEVER wipes encrypted rows
    @Test
    fun test11_keyInvalidationSurfacesErrorAndPreservesEncryptedRecords() = runBlocking {
        val dbName = newFileDbName()
        val originalCipher = JvmAesGcmCipher(JvmAesGcmCipher.generateRandomKey())
        val firstCoord = openFileCoordinator(dbName, originalCipher)
        val sos = sampleSos(sosId = "sos_key_inv")
        val msgKey = CanonicalMessageKey.forMessage(sos)

        firstCoord.admitIncomingMessageTransactionally("vic00001", "car00001", sos, emptySet(), 10_500L)
        assertEquals(1, firstCoord.database.messageDao().countAll())
        firstCoord.database.close()

        // Simulate KeyPermanentlyInvalidatedException on next process launch
        val invalidatedCipher = object : PayloadCipher {
            override fun encrypt(plaintext: ByteArray): EncryptedPayload =
                throw LocalEncryptionException("Key permanently invalidated; records preserved", keyInvalidated = true)

            override fun decrypt(ciphertext: ByteArray, iv: ByteArray): ByteArray =
                throw LocalEncryptionException("Key permanently invalidated; records preserved", keyInvalidated = true)
        }
        val secondCoord = openFileCoordinator(dbName, invalidatedCipher)
        DhootaStateRepository.resetForTest(userName = "CarrierA", setupCompleted = true, localNodeId = "car00001")
        DhootaStateRepository.attachPersistenceForTest(secondCoord)

        val snapshot = DhootaStateRepository.recoverFromPersistenceNow(nowMs = 12_000L)!!
        assertNotNull(snapshot.storageError)
        assertTrue(snapshot.storageError!!.contains("invalidated", ignoreCase = true))
        assertEquals(snapshot.storageError, DhootaStateRepository.state.value.localStorageError)

        // CRITICAL: encrypted record was NOT deleted or overwritten!
        assertEquals(1, secondCoord.database.messageDao().countAll())
        assertNotNull(secondCoord.database.messageDao().getByKey(msgKey))
    }

    // 12. File-backed database close + reopen: own active SOS and held incoming SOS survive restart
    @Test
    fun test12_fileBackedDatabaseReopenPreservesOwnAndHeldSos() = runBlocking {
        val dbName = newFileDbName()
        val sharedKey = JvmAesGcmCipher.generateRandomKey()

        // Process 1: persist own SOS + incoming held alert
        val coord1 = openFileCoordinator(dbName, JvmAesGcmCipher(sharedKey))
        val bridge1 = RecordingBridge()
        DhootaStateRepository.resetForTest(userName = "Riya", setupCompleted = true, localNodeId = "nod00001")
        DhootaStateRepository.attachPersistenceForTest(coord1)
        DhootaStateRepository.registerBridge(bridge1)
        DhootaStateRepository.activateAndBroadcastOwnSosPersisted(
            fix = LocationFix(13.0827, 80.2707, 12f, 20_000L, true),
            nowMs = 20_000L
        )
        val ownSosId = DhootaStateRepository.state.value.ownSos!!.sosId

        DhootaStateRepository.onPeerConnected("ep_other", "vic00002", "Arjun", nowMs = 20_500L)
        val incoming = sampleSos(sosId = "sos_held_survives", senderId = "vic00002", name = "Arjun", sentMs = 21_000L)
        DhootaStateRepository.onIncomingMessagePersisted("ep_other", incoming, nowMs = 21_000L)
        coord1.database.close()

        // Simulate complete process death & cold restart
        DhootaStateRepository.resetForTest(userName = "Riya", setupCompleted = true, localNodeId = "nod00001")
        val coord2 = openFileCoordinator(dbName, JvmAesGcmCipher(sharedKey))
        DhootaStateRepository.attachPersistenceForTest(coord2)
        val recovered = DhootaStateRepository.recoverFromPersistenceNow(nowMs = 25_000L)!!

        assertNull(recovered.storageError)
        assertNotNull(DhootaStateRepository.state.value.ownSos)
        assertEquals(ownSosId, DhootaStateRepository.state.value.ownSos!!.sosId)
        assertEquals(SosPhase.ACTIVE, DhootaStateRepository.state.value.ownSos!!.phase)
        assertTrue(DhootaStateRepository.state.value.ownSos!!.savedLocally)
        assertEquals(13.0827, DhootaStateRepository.state.value.ownSos!!.locationFix!!.lat, 0.0001)

        val restoredAlert = DhootaStateRepository.state.value.heldAlerts.single()
        assertEquals("sos_held_survives", restoredAlert.sosId)
        assertEquals("Arjun", restoredAlert.victimName)
        assertTrue(restoredAlert.persistedLocally)
    }

    // 13. Abandoned PENDING / TRANSPORT_IN_PROGRESS outbox entries reconciled to RETRY_ELIGIBLE on restart
    @Test
    fun test13_abandonedInProgressOutboxReconciledToRetryEligibleOnRestart() = runBlocking {
        val dbName = newFileDbName()
        val sharedKey = JvmAesGcmCipher.generateRandomKey()

        val coord1 = openFileCoordinator(dbName, JvmAesGcmCipher(sharedKey))
        val sos = sampleSos(sosId = "sos_abandoned_1")
        val msgKey = CanonicalMessageKey.forMessage(sos)
        coord1.persistOwnSosTransactionally(sos, setOf("car00009"), nowMs = 10_000L)
        val transferKey = TransferMessageKey.from(sos, "car00009")

        // Leave outbox entry stuck in TRANSPORT_IN_PROGRESS when process dies
        coord1.database.outboxDao().upsert(
            OutboxEntity(
                transferKey = transferKey.keyString,
                messageKey = msgKey,
                sosId = sos.sosId,
                messageType = MessageType.SOS.name,
                senderId = sos.senderId,
                sentMs = sos.sentMs,
                targetNodeId = "car00009",
                transferState = OutboxDeliveryStates.TRANSPORT_IN_PROGRESS,
                attemptCount = 1,
                nextRetryAtMs = 0L,
                lastAttemptAtMs = 10_200L,
                lastFailureReason = null,
                createdAtMs = 10_000L,
                custodyConfirmedAtMs = null,
                lastReconciledAtMs = 10_200L
            )
        )
        coord1.database.close()

        // Cold restart -> recoverFromDatabase reconciles abandoned entry to RETRY_ELIGIBLE
        val coord2 = openFileCoordinator(dbName, JvmAesGcmCipher(sharedKey))
        val snapshot = coord2.recoverFromDatabase(localNodeId = "vic00001", nowMs = 20_000L)

        val outboxAfter = coord2.database.outboxDao().getByKey(transferKey.keyString)!!
        assertEquals(OutboxDeliveryStates.RETRY_ELIGIBLE, outboxAfter.transferState)
        assertEquals("PROCESS_RESTART_RECOVERY", outboxAfter.lastFailureReason)
        assertEquals(TransferState.RETRY_ELIGIBLE, snapshot.recoveredAttempts[transferKey]?.state)
    }

    // 14. Pending outbound CUSTODY_ACK survives restart and flushes when peer reconnects
    @Test
    fun test14_pendingOutboundCustodyAckSurvivesRestartAndFlushesOnReconnect() = runBlocking {
        val dbName = newFileDbName()
        val sharedKey = JvmAesGcmCipher.generateRandomKey()

        val coord1 = openFileCoordinator(dbName, JvmAesGcmCipher(sharedKey))
        val sos = sampleSos(sosId = "sos_ack_restart")
        val msgKey = CanonicalMessageKey.forMessage(sos)
        // Commit incoming SOS (creates pending outbound CUSTODY_ACK), then process dies before ACK finishes sending!
        val admit = coord1.admitIncomingMessageTransactionally("vic00001", "car00001", sos, emptySet(), 10_000L)
        assertTrue(admit is IncomingAdmissionResult.AdmittedNew)
        coord1.database.close()

        // Restart into fresh repository
        val coord2 = openFileCoordinator(dbName, JvmAesGcmCipher(sharedKey))
        val bridge2 = RecordingBridge()
        DhootaStateRepository.resetForTest(userName = "CarrierA", setupCompleted = true, localNodeId = "car00001")
        DhootaStateRepository.attachPersistenceForTest(coord2)
        DhootaStateRepository.registerBridge(bridge2)
        val recovered = DhootaStateRepository.recoverFromPersistenceNow(nowMs = 15_000L)!!
        assertEquals(1, recovered.pendingOutboundCustodyAcks.size)

        // When vic00001 reconnects, the pending outbound CUSTODY_ACK is flushed immediately!
        DhootaStateRepository.onPeerConnected("ep_vic_new", "vic00001", "Priya", nowMs = 16_000L)
        val flushedAcks = bridge2.sent.filter { it.third.type == MessageType.CUSTODY_ACK }
        assertEquals(1, flushedAcks.size)
        assertEquals("vic00001", flushedAcks.first().second)
        assertEquals(msgKey, flushedAcks.first().third.ackMessageKey)
    }

    // 15. Recovered held alert forwards on peer reconnect after process restart
    @Test
    fun test15_recoveredHeldAlertForwardsOnPeerReconnectAfterRestart() = runBlocking {
        val dbName = newFileDbName()
        val sharedKey = JvmAesGcmCipher.generateRandomKey()

        val coord1 = openFileCoordinator(dbName, JvmAesGcmCipher(sharedKey))
        val sos = sampleSos(sosId = "sos_forward_restart", hops = 0)
        coord1.admitIncomingMessageTransactionally("vic00001", "car00001", sos, emptySet(), 10_000L)
        coord1.database.close()

        val coord2 = openFileCoordinator(dbName, JvmAesGcmCipher(sharedKey))
        val bridge2 = RecordingBridge()
        DhootaStateRepository.resetForTest(userName = "CarrierA", setupCompleted = true, localNodeId = "car00001")
        DhootaStateRepository.attachPersistenceForTest(coord2)
        DhootaStateRepository.registerBridge(bridge2)
        DhootaStateRepository.recoverFromPersistenceNow(nowMs = 15_000L)

        // New downstream carrier connects after restart
        DhootaStateRepository.onPeerConnected("ep_c2", "car00002", "Carrier2", nowMs = 16_000L)

        val forwarded = bridge2.sent.filter { it.second == "car00002" && it.third.type == MessageType.SOS }
        assertEquals(1, forwarded.size)
        assertEquals("sos_forward_restart", forwarded.first().third.sosId)
        assertEquals(1, forwarded.first().third.hops)
    }

    // 16. Cancellation tombstone persists across process restart and blocks resurrection
    @Test
    fun test16_cancellationTombstoneSurvivesRestartAndBlocksResurrection() = runBlocking {
        val dbName = newFileDbName()
        val sharedKey = JvmAesGcmCipher.generateRandomKey()

        val coord1 = openFileCoordinator(dbName, JvmAesGcmCipher(sharedKey))
        val sos = sampleSos(sosId = "sos_cancel_survives")
        coord1.admitIncomingMessageTransactionally("vic00001", "car00001", sos, emptySet(), 10_000L)
        coord1.persistCancelTransactionally(
            sosId = sos.sosId,
            originNodeId = "vic00001",
            cancelMessage = null,
            relayTargets = emptySet(),
            nowMs = 12_000L
        )
        coord1.database.close()

        // Cold restart -> cancelled SOS is NOT restored as active, and re-arrival is rejected!
        val coord2 = openFileCoordinator(dbName, JvmAesGcmCipher(sharedKey))
        val bridge2 = RecordingBridge()
        DhootaStateRepository.resetForTest(userName = "CarrierA", setupCompleted = true, localNodeId = "car00001")
        DhootaStateRepository.attachPersistenceForTest(coord2)
        DhootaStateRepository.registerBridge(bridge2)
        val recovered = DhootaStateRepository.recoverFromPersistenceNow(nowMs = 20_000L)!!

        assertTrue(sos.sosId in recovered.cancelledSosIds)
        assertTrue(DhootaStateRepository.state.value.heldAlerts.isEmpty())

        // Old peer replays the cancelled SOS
        DhootaStateRepository.onIncomingMessagePersisted("ep_old", sos, nowMs = 21_000L)
        assertTrue(DhootaStateRepository.state.value.heldAlerts.isEmpty())
        assertTrue(bridge2.alerted.isEmpty())
        assertTrue(bridge2.sent.none { it.third.type == MessageType.CUSTODY_ACK })
    }

    // 17. Cancellation is idempotent and marks stored message CANCELLED durably
    @Test
    fun test17_cancelIsIdempotentAndDurable() = runBlocking {
        val coordinator = newInMemoryCoordinator()
        val sos = sampleSos(sosId = "sos_cancel_idem")
        coordinator.admitIncomingMessageTransactionally("vic00001", "car00001", sos, emptySet(), 10_000L)

        val cancelMsg = DhootaMessage(
            type = MessageType.CANCEL,
            sosId = sos.sosId,
            senderId = "vic00001",
            name = "Priya",
            sentMs = 12_000L,
            hops = 0
        )
        coordinator.persistCancelTransactionally(sos.sosId, "vic00001", cancelMsg, setOf("car00002"), 12_000L)
        coordinator.persistCancelTransactionally(sos.sosId, "vic00001", cancelMsg, setOf("car00002"), 12_500L)

        assertTrue(coordinator.database.routingStateDao().hasCancelTombstone(sos.sosId))
        val stored = coordinator.database.messageDao().getByKey(CanonicalMessageKey.forMessage(sos))!!
        assertEquals(MessageLifecycleStates.CANCELLED, stored.lifecycleState)
        val cancelOutbox = coordinator.database.outboxDao().getBySosId(sos.sosId)
            .filter { it.messageType == MessageType.CANCEL.name }
        assertEquals(1, cancelOutbox.size)
    }

    // 18. Unknown non-cancelled UPDATE is durably admitted as a new SOS, ACKed, and survives restart
    @Test
    fun test18_unknownNonCancelledUpdateAdmittedAsNewSosAndSurvivesRestart() = runBlocking {
        val dbName = newFileDbName()
        val sharedKey = JvmAesGcmCipher.generateRandomKey()

        val coord1 = openFileCoordinator(dbName, JvmAesGcmCipher(sharedKey))
        val bridge1 = RecordingBridge()
        DhootaStateRepository.resetForTest(userName = "CarrierA", setupCompleted = true, localNodeId = "car00001")
        DhootaStateRepository.attachPersistenceForTest(coord1)
        DhootaStateRepository.registerBridge(bridge1)
        DhootaStateRepository.onPeerConnected("ep_vic", "vic00001", "Priya", nowMs = 10_000L)

        val unknownUpdate = sampleSos(sosId = "sos_unknown_upd", sentMs = 15_000L).copy(type = MessageType.UPDATE)
        DhootaStateRepository.onIncomingMessagePersisted("ep_vic", unknownUpdate, nowMs = 15_100L)

        assertEquals(1, bridge1.alerted.size)
        assertEquals(1, bridge1.sent.count { it.third.type == MessageType.CUSTODY_ACK })
        coord1.database.close()

        val coord2 = openFileCoordinator(dbName, JvmAesGcmCipher(sharedKey))
        DhootaStateRepository.resetForTest(userName = "CarrierA", setupCompleted = true, localNodeId = "car00001")
        DhootaStateRepository.attachPersistenceForTest(coord2)
        DhootaStateRepository.recoverFromPersistenceNow(nowMs = 20_000L)

        assertEquals(1, DhootaStateRepository.state.value.heldAlerts.size)
        assertEquals("sos_unknown_upd", DhootaStateRepository.state.value.heldAlerts.single().sosId)
    }

    // 19. Known-SOS UPDATE commits, emits CUSTODY_ACK, and maintains distinct transfer identity
    @Test
    fun test19_knownSosUpdateCommitsEmitsAckWithDistinctTransferIdentity() = runBlocking {
        val coordinator = newInMemoryCoordinator()
        val bridge = RecordingBridge()
        DhootaStateRepository.resetForTest(userName = "CarrierA", setupCompleted = true, localNodeId = "car00001")
        DhootaStateRepository.attachPersistenceForTest(coordinator)
        DhootaStateRepository.registerBridge(bridge)
        DhootaStateRepository.onPeerConnected("ep_vic", "vic00001", "Priya", nowMs = 10_000L)
        DhootaStateRepository.onPeerConnected("ep_c2", "car00002", "Carrier2", nowMs = 10_000L)

        val initialSos = sampleSos(sosId = "sos_upd_known", lat = 12.90, sentMs = 10_000L)
        val updateMsg = initialSos.copy(type = MessageType.UPDATE, lat = 12.95, sentMs = 20_000L)

        DhootaStateRepository.onIncomingMessagePersisted("ep_vic", initialSos, nowMs = 10_500L)
        DhootaStateRepository.onIncomingMessagePersisted("ep_vic", updateMsg, nowMs = 20_500L)

        val sosKey = CanonicalMessageKey.forMessage(initialSos)
        val updKey = CanonicalMessageKey.forMessage(updateMsg)
        assertNotEquals(sosKey, updKey)
        assertNotNull(coordinator.database.messageDao().getByKey(sosKey))
        assertNotNull(coordinator.database.messageDao().getByKey(updKey))

        val acks = bridge.sent.filter { it.third.type == MessageType.CUSTODY_ACK }
        assertEquals(2, acks.size)
        assertEquals(setOf(sosKey, updKey), acks.mapNotNull { it.third.ackMessageKey }.toSet())
        assertEquals(12.95, DhootaStateRepository.state.value.heldAlerts.single().lat!!, 0.0001)
    }

    // 20. Non-destructive Room MIGRATION_1_2 preserves all v1 rows on disk without data loss
    @Test
    fun test20_migration1To2PreservesAllExistingRecordsNonDestructively() = runBlocking {
        val dbName = newFileDbName()
        val sharedKey = JvmAesGcmCipher.generateRandomKey()
        val cipher = JvmAesGcmCipher(sharedKey)
        val sos = sampleSos(sosId = "sos_v1_migrated", name = "Meera V1", lat = 19.0760, lon = 72.8777)
        val msgKey = CanonicalMessageKey.forMessage(sos)
        val sensitive = SensitivePayloadCodec.fromMessage(sos)
        val enc = cipher.encrypt(SensitivePayloadCodec.encode(sensitive, sos.sosId, sos.senderId, sos.sentMs))
        val integrity = PayloadIntegrity.computeIntegrityHash(sos)

        // Create genuine schema v1 SQLite database on disk (WITHOUT last_reconciled_at_ms column)
        val v1Db = context.openOrCreateDatabase(dbName, Context.MODE_PRIVATE, null)
        try {
            v1Db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS messages (
                    message_key TEXT NOT NULL PRIMARY KEY,
                    sos_id TEXT NOT NULL,
                    message_type TEXT NOT NULL,
                    origin_node_id TEXT NOT NULL,
                    immediate_sender_node_id TEXT,
                    created_at_ms INTEGER NOT NULL,
                    expires_at_ms INTEGER NOT NULL,
                    hop_count INTEGER NOT NULL,
                    max_hop_count INTEGER NOT NULL,
                    encrypted_payload_blob BLOB NOT NULL,
                    payload_iv BLOB NOT NULL,
                    payload_integrity_hash TEXT NOT NULL,
                    received_at_ms INTEGER NOT NULL,
                    lifecycle_state TEXT NOT NULL,
                    is_own_message INTEGER NOT NULL
                )
                """.trimIndent()
            )
            v1Db.execSQL("CREATE INDEX IF NOT EXISTS index_messages_sos_id ON messages (sos_id)")
            v1Db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS outbox_entries (
                    transfer_key TEXT NOT NULL PRIMARY KEY,
                    message_key TEXT NOT NULL,
                    sos_id TEXT NOT NULL,
                    message_type TEXT NOT NULL,
                    sender_id TEXT NOT NULL,
                    sent_ms INTEGER NOT NULL,
                    target_node_id TEXT NOT NULL,
                    transfer_state TEXT NOT NULL,
                    attempt_count INTEGER NOT NULL,
                    next_retry_at_ms INTEGER NOT NULL,
                    last_attempt_at_ms INTEGER NOT NULL,
                    last_failure_reason TEXT,
                    created_at_ms INTEGER NOT NULL,
                    custody_confirmed_at_ms INTEGER
                )
                """.trimIndent()
            )
            v1Db.execSQL("CREATE INDEX IF NOT EXISTS index_outbox_entries_message_key ON outbox_entries (message_key)")
            v1Db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS inbox_entries (
                    message_key TEXT NOT NULL PRIMARY KEY,
                    sos_id TEXT NOT NULL,
                    immediate_sender_node_id TEXT NOT NULL,
                    persisted_at_ms INTEGER NOT NULL,
                    admission_state TEXT NOT NULL,
                    alert_presented INTEGER NOT NULL,
                    ack_state TEXT NOT NULL
                )
                """.trimIndent()
            )
            v1Db.execSQL("CREATE INDEX IF NOT EXISTS index_inbox_entries_sos_id ON inbox_entries (sos_id)")
            v1Db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS custody_acks (
                    ack_id TEXT NOT NULL PRIMARY KEY,
                    acknowledged_message_key TEXT NOT NULL,
                    sos_id TEXT NOT NULL,
                    original_sender_node_id TEXT NOT NULL,
                    acknowledging_node_id TEXT NOT NULL,
                    direction TEXT NOT NULL,
                    target_node_id TEXT NOT NULL,
                    created_at_ms INTEGER NOT NULL,
                    delivery_state TEXT NOT NULL,
                    retry_at_ms INTEGER NOT NULL,
                    attempt_count INTEGER NOT NULL
                )
                """.trimIndent()
            )
            v1Db.execSQL("CREATE INDEX IF NOT EXISTS index_custody_acks_acknowledged_message_key ON custody_acks (acknowledged_message_key)")
            v1Db.execSQL("CREATE INDEX IF NOT EXISTS index_custody_acks_sos_id ON custody_acks (sos_id)")
            v1Db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS transfer_attempts (
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    transfer_key TEXT NOT NULL,
                    message_key TEXT NOT NULL,
                    sos_id TEXT NOT NULL,
                    message_type TEXT NOT NULL,
                    target_node_id TEXT NOT NULL,
                    attempt_number INTEGER NOT NULL,
                    payload_id INTEGER,
                    endpoint_id TEXT,
                    transfer_state TEXT NOT NULL,
                    failure_reason TEXT,
                    created_at_ms INTEGER NOT NULL,
                    updated_at_ms INTEGER NOT NULL,
                    retry_eligible INTEGER NOT NULL
                )
                """.trimIndent()
            )
            v1Db.execSQL("CREATE INDEX IF NOT EXISTS index_transfer_attempts_transfer_key ON transfer_attempts (transfer_key)")
            v1Db.execSQL("CREATE INDEX IF NOT EXISTS index_transfer_attempts_sos_id ON transfer_attempts (sos_id)")
            v1Db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS routing_state (
                    record_key TEXT NOT NULL PRIMARY KEY,
                    kind TEXT NOT NULL,
                    sos_id TEXT NOT NULL,
                    node_id TEXT NOT NULL,
                    detail TEXT NOT NULL,
                    created_at_ms INTEGER NOT NULL,
                    expires_at_ms INTEGER NOT NULL
                )
                """.trimIndent()
            )
            v1Db.execSQL("CREATE INDEX IF NOT EXISTS index_routing_state_kind_sos_id ON routing_state (kind, sos_id)")

            val msgStmt = v1Db.compileStatement(
                "INSERT INTO messages VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)"
            )
            msgStmt.bindString(1, msgKey)
            msgStmt.bindString(2, sos.sosId)
            msgStmt.bindString(3, sos.type.name)
            msgStmt.bindString(4, sos.senderId)
            msgStmt.bindString(5, "vic00001")
            msgStmt.bindLong(6, sos.sentMs)
            msgStmt.bindLong(7, 999_999_999L)
            msgStmt.bindLong(8, 0)
            msgStmt.bindLong(9, 3)
            msgStmt.bindBlob(10, enc.ciphertext)
            msgStmt.bindBlob(11, enc.iv)
            msgStmt.bindString(12, integrity)
            msgStmt.bindLong(13, 11_000L)
            msgStmt.bindString(14, MessageLifecycleStates.ACTIVE_INCOMING)
            msgStmt.bindLong(15, 0)
            msgStmt.executeInsert()

            v1Db.execSQL(
                "INSERT INTO outbox_entries VALUES ('SOS|sos_v1_migrated|vic00001|10000->car00002', ?, 'sos_v1_migrated', 'SOS', 'vic00001', 10000, 'car00002', 'RETRY_ELIGIBLE', 1, 0, 11000, 'LINK_DROP', 11000, NULL)",
                arrayOf(msgKey)
            )
            v1Db.execSQL(
                "INSERT INTO routing_state VALUES ('cancel|sos_old_tombstone', 'CANCEL_TOMBSTONE', 'sos_old_tombstone', 'vic99999', 'cancelled', 1000, 999999999)"
            )
            v1Db.version = 1
        } finally {
            v1Db.close()
        }

        // Open the SAME file via Room v2 with MIGRATION_1_2 (NO destructive fallback!)
        val migratedCoord = openFileCoordinator(dbName, JvmAesGcmCipher(sharedKey))
        val snapshot = migratedCoord.recoverFromDatabase("car00001", nowMs = 50_000L)

        assertNull(snapshot.storageError)
        assertTrue("sos_old_tombstone" in snapshot.cancelledSosIds)
        val restoredAlert = snapshot.heldAlerts[sos.sosId]
        assertNotNull(restoredAlert)
        assertEquals("Meera V1", restoredAlert!!.victimName)
        assertEquals(19.0760, restoredAlert.lat!!, 0.0001)
        val migratedOutbox = migratedCoord.database.outboxDao().getBySosId(sos.sosId).single()
        assertEquals(0L, migratedOutbox.lastReconciledAtMs)
    }

    // 21. Retention cleanup deletes expired completed messages and protects pending/active emergencies
    @Test
    fun test21_retentionCleanupPrunesExpiredAndProtectsPendingActiveEmergencies() = runBlocking {
        val policy = LocalRetentionPolicy(
            messageRetentionMs = 1_000L,
            tombstoneRetentionMs = 2_000L,
            completedAttemptRetentionMs = 1_000L
        )
        val coordinator = newInMemoryCoordinator(policy = policy)

        // 1. Expired incoming message with NO pending outbox -> SHOULD be deleted
        val completedSos = sampleSos(sosId = "sos_expired_done", sentMs = 1_000L)
        coordinator.admitIncomingMessageTransactionally("vic00001", "car00001", completedSos, emptySet(), nowMs = 1_000L)

        // 2. Expired incoming message with PENDING unconfirmed outbox -> MUST be protected!
        val pendingSos = sampleSos(sosId = "sos_expired_pending", sentMs = 1_000L)
        coordinator.admitIncomingMessageTransactionally("vic00001", "car00001", pendingSos, setOf("car00002"), nowMs = 1_000L)

        // 3. Expired cancellation tombstone -> SHOULD be pruned after tombstoneRetentionMs
        coordinator.persistCancelTransactionally("sos_old_cancel", "vic00001", null, emptySet(), nowMs = 1_000L)

        val report = coordinator.runBoundedRetentionCleanup(nowMs = 5_000L)
        assertEquals(1, report.deletedExpiredMessages)
        assertEquals(1, report.protectedPendingCount)
        assertEquals(1, report.prunedTombstones)

        assertNull(coordinator.database.messageDao().getByKey(CanonicalMessageKey.forMessage(completedSos)))
        assertNotNull(coordinator.database.messageDao().getByKey(CanonicalMessageKey.forMessage(pendingSos)))
        assertFalse(coordinator.database.routingStateDao().hasCancelTombstone("sos_old_cancel"))
    }

    // 22. Local retention maxStoredMessages prunes oldest cancelled/completed rows and records RETENTION_PRUNE_DECISION
    @Test
    fun test22_retentionMaxCountPrunesCompletedAndLogsDecision() = runBlocking {
        val policy = LocalRetentionPolicy(
            messageRetentionMs = 100_000L,
            maxStoredMessages = 2
        )
        val coordinator = newInMemoryCoordinator(policy = policy)

        // Store 2 cancelled older records + 1 active emergency
        val old1 = sampleSos(sosId = "sos_old_1", sentMs = 1_000L)
        val old2 = sampleSos(sosId = "sos_old_2", sentMs = 2_000L)
        val active3 = sampleSos(sosId = "sos_active_3", sentMs = 3_000L)

        coordinator.admitIncomingMessageTransactionally("vic00001", "car00001", old1, emptySet(), nowMs = 1_000L)
        coordinator.markAlertLifecycle("sos_old_1", MessageLifecycleStates.CANCELLED)

        coordinator.admitIncomingMessageTransactionally("vic00001", "car00001", old2, emptySet(), nowMs = 2_000L)
        coordinator.markAlertLifecycle("sos_old_2", MessageLifecycleStates.CANCELLED)

        coordinator.admitIncomingMessageTransactionally("vic00001", "car00001", active3, setOf("car00002"), nowMs = 3_000L)

        val report = coordinator.runBoundedRetentionCleanup(nowMs = 4_000L)
        assertEquals(1, report.prunedOverflowMessages)
        assertEquals(2, coordinator.database.messageDao().countAll())
        assertNull(coordinator.database.messageDao().getByKey(CanonicalMessageKey.forMessage(old1)))
        assertNotNull(coordinator.database.messageDao().getByKey(CanonicalMessageKey.forMessage(active3)))

        val decisions = coordinator.database.routingStateDao().getByKind(RoutingStateKinds.RETENTION_PRUNE_DECISION)
        assertEquals(1, decisions.size)
    }

    // 23. maxEncryptedPayloadBytes rejects oversized payload cleanly with zero DB write and zero CUSTODY_ACK
    @Test
    fun test23_maxEncryptedPayloadBytesEnforcedCleanly() = runBlocking {
        val tinyPolicy = LocalRetentionPolicy(maxEncryptedPayloadBytes = 64)
        val coordinator = newInMemoryCoordinator(policy = tinyPolicy)
        val oversizedSos = sampleSos(
            sosId = "sos_too_big",
            name = "A".repeat(200)
        )

        val result = coordinator.admitIncomingMessageTransactionally(
            fromNodeId = "vic00001",
            localNodeId = "car00001",
            message = oversizedSos,
            connectedTargets = emptySet(),
            nowMs = 10_000L
        )

        assertTrue(result is IncomingAdmissionResult.PersistenceFailed)
        assertEquals(0, coordinator.database.messageDao().countAll())
        assertTrue(coordinator.database.custodyAckDao().getAll().isEmpty())
    }

    // 24. Backward-compatible CUSTODY_ACK wire format (zero PII) & PII-safe diagnostics
    @Test
    fun test24_custodyAckWireCompatibilityAndPiiSafeDiagnostics() = runBlocking {
        val ack = DhootaProtocol.createCustodyAck(
            acknowledgedMessageKey = "SOS|sos_wire_1|vic00001|10000",
            sosId = "sos_wire_1",
            originalSenderNodeId = "vic00001",
            acknowledgingNodeId = "car00001",
            nowMs = 12_000L
        )
        val json = DhootaProtocol.encodeToString(ack)
        val decoded = DhootaProtocol.decodeFromString(json)!!

        assertEquals(1, decoded.v)
        assertEquals(MessageType.CUSTODY_ACK, decoded.type)
        assertEquals("sos_wire_1", decoded.sosId)
        assertEquals("car00001", decoded.senderId)
        assertEquals("SOS|sos_wire_1|vic00001|10000", decoded.ackMessageKey)
        assertEquals("vic00001", decoded.originalSenderId)
        assertEquals("", decoded.name)
        assertNull(decoded.lat)
        assertNull(decoded.lon)

        // Regular SOS wire JSON remains backward-compatible (omits optional ack fields)
        val sos = sampleSos(sosId = "sos_wire_1", name = "SecretVictimName", lat = 12.34567, lon = 77.65432)
        val sosJson = DhootaProtocol.encodeToString(sos)
        assertFalse(sosJson.contains("ackMessageKey"))
        assertFalse(sosJson.contains("ackId"))

        // PII-safe diagnostics never include victim name or raw GPS coordinates
        val coordinator = newInMemoryCoordinator()
        val logger = RecordingLogger()
        val bridge = RecordingBridge()
        DhootaStateRepository.resetForTest(
            userName = "CarrierA",
            setupCompleted = true,
            localNodeId = "car00001",
            logger = logger
        )
        DhootaStateRepository.attachPersistenceForTest(coordinator)
        DhootaStateRepository.registerBridge(bridge)
        DhootaStateRepository.onPeerConnected("ep_vic", "vic00001", "SecretVictimName", nowMs = 10_000L)
        DhootaStateRepository.onIncomingMessagePersisted("ep_vic", sos, nowMs = 11_000L)

        assertTrue(logger.events.isNotEmpty())
        for (ev in logger.events) {
            val line = ev.formatLogLine()
            assertFalse("Log line must not contain victim name", line.contains("SecretVictimName"))
            assertFalse("Log line must not contain latitude", line.contains("12.34567"))
            assertFalse("Log line must not contain longitude", line.contains("77.65432"))
        }
    }
}
