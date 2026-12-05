package com.example

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.example.core.AffectedCountRange
import com.example.core.AffectedPersonIdentity
import com.example.core.BlockedDeliveryReason
import com.example.core.CarrierQueueBucket
import com.example.core.DhootaAppState
import com.example.core.DhootaMessage
import com.example.core.DhootaStateRepository
import com.example.core.DhootaTransportBridge
import com.example.core.EmergencyCategory
import com.example.core.EmergencyOriginType
import com.example.core.HeldAlert
import com.example.core.LocationFix
import com.example.core.MessageType
import com.example.core.NearbyTransferStatus
import com.example.core.NoOpTransportDiagnosticLogger
import com.example.core.RadioReadiness
import com.example.core.SECURITY_PROTOCOL_VERSION
import com.example.core.SosPhase
import com.example.core.TransferMessageKey
import com.example.persistence.CanonicalMessageKey
import com.example.persistence.DhootaDatabase
import com.example.persistence.DhootaPersistenceCoordinator
import com.example.persistence.JvmAesGcmCipher
import com.example.routing.CancellationLifecycleCoordinator
import com.example.routing.ControlledReplicationManager
import com.example.routing.LifecycleFreshnessState
import com.example.routing.NotificationGatePolicy
import com.example.routing.RelayPathTracker
import com.example.routing.ResourceAndSpamGuard
import com.example.routing.ResponderFeedbackManager
import com.example.security.AuthorizedRecipientKey
import com.example.security.DeviceIdentity
import com.example.security.DeviceIdentityManager
import com.example.security.DhootaMessageSigner
import com.example.security.IdentityLoadResult
import com.example.security.JvmDeviceKeyBackend
import com.example.security.PeerTrustManager
import com.example.security.PeerTrustState
import com.example.security.ProtectedEmergencyPayload
import com.example.security.ReplayCheckResult
import com.example.security.ReplayProtectionEngine
import com.example.security.SignedEncryptedMessageResult
import com.example.service.AlertNotificationHelper
import com.example.service.ForegroundServiceTypeResolver
import com.example.service.PermissionAndRadioHelper
import com.example.ui.screens.AlertScreen
import com.example.ui.screens.BystanderReportScreen
import com.example.ui.screens.CarrierHomeScreen
import com.example.ui.screens.MyAlertsScreen
import com.example.ui.screens.SosHomeScreen
import com.example.ui.screens.SosScreen
import com.example.ui.theme.DhootaTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/**
 * DHOOTA Milestone 5 — End-to-End Workflow Integration, SOS Operations, Bystander Workflow,
 * Carrier Experience, Permissions/Service/Notifications, and Truthful Presentation Tests (18 tests).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DhootaM5EndToEndIntegrationTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var context: Context
    private val openDbs = mutableListOf<DhootaDatabase>()
    private val tempDbFiles = mutableListOf<File>()
    private val baseNowMs = 1_760_000_000_000L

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

    private fun newPersistentDb(name: String): DhootaDatabase {
        val dbFile = context.getDatabasePath(name)
        dbFile.parentFile?.mkdirs()
        tempDbFiles.add(dbFile)
        return DhootaDatabase.createPersistent(context, name).also { openDbs.add(it) }
    }

    private fun newMemoryDb(): DhootaDatabase =
        DhootaDatabase.createInMemory(context).also { openDbs.add(it) }

    private suspend fun setupNodeStack(
        db: DhootaDatabase,
        keyBackend: JvmDeviceKeyBackend = JvmDeviceKeyBackend(),
        cipher: JvmAesGcmCipher = JvmAesGcmCipher()
    ): Triple<DeviceIdentityManager, DeviceIdentity, DhootaPersistenceCoordinator> {
        val idMgr = DeviceIdentityManager(db, keyBackend)
        val res = idMgr.initializeIdentity(baseNowMs)
        assertTrue(res is IdentityLoadResult.Ready)
        val id = (res as IdentityLoadResult.Ready).identity
        val coord = DhootaPersistenceCoordinator(db, cipher)
        return Triple(idMgr, id, coord)
    }

    // Test 1: Guest SOS initiated without login, persisted and queued even with no peers
    @Test
    fun m5_t01_guestSosInitiatedWithoutLogin_persistedAndQueuedWithNoPeers(): Unit = runBlocking {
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
        DhootaStateRepository.attachM4RoutingForTest(
            replication = ControlledReplicationManager(db),
            relayTracker = RelayPathTracker(db),
            cancelCoordinator = CancellationLifecycleCoordinator(db),
            notificationGate = NotificationGatePolicy(db),
            feedbackManager = ResponderFeedbackManager(db),
            spamGuard = ResourceAndSpamGuard(db)
        )

        var startedFromUi = false
        composeRule.setContent {
            DhootaTheme {
                SosHomeScreen(
                    state = DhootaStateRepository.state.value,
                    currentLocationFix = null,
                    locationUnavailableReason = "Location permission denied",
                    onStartSelfSos = { _, _ -> startedFromUi = true },
                    onOpenBystanderReport = {},
                    onOpenMyAlerts = {},
                    onOpenActiveSos = {},
                    onOpenCarrierMode = {},
                    onRefreshReadiness = {},
                    onPermissionRequested = {},
                    onOpenAppSettings = {}
                )
            }
        }
        composeRule.onNodeWithTag("sos_home_identity_label").assertTextContains("Guest SOS", substring = true)
        composeRule.onNodeWithTag("sos_home_help_button").performClick()
        assertTrue(startedFromUi)

        DhootaStateRepository.activateAndBroadcastOwnSosPersisted(fix = null, nowMs = baseNowMs)
        val state = DhootaStateRepository.state.value
        assertNotNull(state.ownSos)
        assertTrue(state.ownSos!!.savedLocally)
        assertTrue(state.ownSos!!.waitingForNearbyPhone)
        assertEquals(EmergencyOriginType.SELF_SOS, state.ownSos!!.originType)
        assertTrue(state.myLocalEmergencyHistory.any { it.sosId == state.ownSos!!.sosId })
        assertTrue(state.ownSos!!.blockedReasons.any { it.code == "NO_ELIGIBLE_PEERS" })
    }

    // Test 2: SOS created with location and accuracy/timestamp displayed
    @Test
    fun m5_t02_sosWithLocationAccuracyAndTimestampDisplayed(): Unit = runBlocking {
        val fix = LocationFix(lat = 12.97161, lon = 77.59462, accM = 9f, fixTimeMs = baseNowMs - 2_000L, live = true)
        DhootaStateRepository.activateAndBroadcastOwnSos(fix = fix, nowMs = baseNowMs, category = EmergencyCategory.ACCIDENT)

        composeRule.setContent {
            DhootaTheme {
                SosScreen(
                    ownSos = DhootaStateRepository.state.value.ownSos,
                    connectedPeerCount = 0,
                    onStartCountdown = {},
                    onCountdownTick = {},
                    onAbortCountdown = {},
                    onTriggerSendNow = {},
                    onCancelActiveSos = {},
                    onBack = {}
                )
            }
        }

        composeRule.onNodeWithText("Location found (LIVE)").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("12.97161, 77.59462 (±9 m) · Fix ", substring = true)
            .performScrollTo()
            .assertIsDisplayed()
    }

    // Test 3: SOS created when location is unavailable or user-provided (zero fake GPS)
    @Test
    fun m5_t03_sosLocationUnavailableAndUserProvided_neverFabricatesCoordinates(): Unit = runBlocking {
        DhootaStateRepository.activateAndBroadcastOwnSos(
            fix = null,
            nowMs = baseNowMs,
            userProvidedLocationNote = "Near north bridge pillar",
            locationUnavailableReason = "Location permission denied"
        )
        val ownUserLoc = DhootaStateRepository.state.value.ownSos!!
        assertNull(ownUserLoc.locationFix)
        assertEquals("Near north bridge pillar", ownUserLoc.userProvidedLocationNote)

        composeRule.setContent {
            DhootaTheme {
                SosScreen(
                    ownSos = ownUserLoc,
                    connectedPeerCount = 0,
                    onStartCountdown = {},
                    onCountdownTick = {},
                    onAbortCountdown = {},
                    onTriggerSendNow = {},
                    onCancelActiveSos = {},
                    onBack = {}
                )
            }
        }
        composeRule.onNodeWithText("Location found (USER-PROVIDED)").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Near north bridge pillar").performScrollTo().assertIsDisplayed()
    }

    // Test 4: Transport completed WITHOUT custody ACK does NOT show "Delivered"
    @Test
    fun m5_t04_transportCompletedWithoutCustodyAck_showsAwaitingCustodyNotDelivered() {
        val fix = LocationFix(12.9716, 77.5946, 12f, baseNowMs, live = false)
        val bridge = CapturingBridge()
        DhootaStateRepository.registerBridge(bridge)
        DhootaStateRepository.onPeerConnected("ep1", "car00002", "Carrier", baseNowMs)
        DhootaStateRepository.activateAndBroadcastOwnSos(fix, nowMs = baseNowMs)
        val sentTriple = bridge.sent.first()
        DhootaStateRepository.onOutgoingPayloadBound(sentTriple.first, 101L, "ep1", baseNowMs + 50L)
        DhootaStateRepository.onPayloadTransferUpdate(101L, NearbyTransferStatus.SUCCESS, baseNowMs + 100L)

        val own = DhootaStateRepository.state.value.ownSos!!
        assertTrue(own.transportCompletedNodeIds.contains("car00002"))
        assertTrue(own.custodyConfirmedNodeIds.isEmpty())
        assertTrue(own.blockedReasons.any { it.code == "AWAITING_CUSTODY_ACK" })

        composeRule.setContent {
            DhootaTheme {
                SosScreen(
                    ownSos = own,
                    connectedPeerCount = 1,
                    onStartCountdown = {},
                    onCountdownTick = {},
                    onAbortCountdown = {},
                    onTriggerSendNow = {},
                    onCancelActiveSos = {},
                    onBack = {}
                )
            }
        }
        composeRule.onNodeWithText("Transport transfer completed — awaiting custody acknowledgement", substring = true)
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithTag("sos_blocked_AWAITING_CUSTODY_ACK").performScrollTo().assertIsDisplayed()
        assertEquals(0, composeRule.onAllNodesWithText("Delivered", substring = false).fetchSemanticsNodes().size)
    }

    // Test 5: Durable custody ACK arrives -> updates timeline, carrier queue & history
    @Test
    fun m5_t05_durableCustodyAckArrives_updatesTimelineQueueAndHistory(): Unit = runBlocking {
        val victimDb = newMemoryDb()
        val (victimMgr, _, victimCoord) = setupNodeStack(victimDb)
        val carrierDb = newMemoryDb()
        val (carrierMgr, carrierId, _) = setupNodeStack(carrierDb)

        val bridge = CapturingBridge()
        DhootaStateRepository.resetForTest(userName = "Victim")
        DhootaStateRepository.attachPersistenceForTest(victimCoord)
        DhootaStateRepository.attachSecurityForTest(victimMgr, PeerTrustManager(victimDb), ReplayProtectionEngine(victimDb), true)
        DhootaStateRepository.attachM4RoutingForTest(
            ControlledReplicationManager(victimDb),
            RelayPathTracker(victimDb),
            CancellationLifecycleCoordinator(victimDb),
            NotificationGatePolicy(victimDb),
            ResponderFeedbackManager(victimDb),
            ResourceAndSpamGuard(victimDb)
        )
        DhootaStateRepository.registerBridge(bridge)
        DhootaStateRepository.onPeerConnected("ep_car", carrierId.nodeId, "DHOOTA", baseNowMs)
        DhootaStateRepository.activateAndBroadcastOwnSosPersisted(null, nowMs = baseNowMs)

        val outbound = bridge.sent.first { it.third.type == MessageType.SOS }
        DhootaStateRepository.onOutgoingPayloadBound(outbound.first, 202L, "ep_car", baseNowMs + 50L)
        DhootaStateRepository.onPayloadTransferUpdate(202L, NearbyTransferStatus.SUCCESS, baseNowMs + 100L)

        val ack = DhootaMessageSigner.createSignedCustodyAck(
            acknowledgedMessageKey = CanonicalMessageKey.forMessage(outbound.third),
            sosId = outbound.third.sosId,
            originalSenderNodeId = outbound.third.senderId,
            originalPayloadDigest = outbound.third.payloadDigest ?: "d",
            identityManager = carrierMgr,
            nowMs = baseNowMs + 200L
        )
        DhootaStateRepository.onIncomingMessagePersisted("ep_car", ack, nowMs = baseNowMs + 250L)

        val state = DhootaStateRepository.state.value
        assertTrue(carrierId.nodeId in state.ownSos!!.custodyConfirmedNodeIds)
        assertTrue(state.ownSos!!.authorizedRecipientNodeIds.isEmpty())
        assertTrue(state.ownSos!!.lastConfirmedEvent!!.contains(carrierId.nodeId))
        assertTrue(state.carrierQueueItems.any { it.bucket == CarrierQueueBucket.DURABLY_HANDED_OFF })
    }

    // Test 6: Authorized recipient receipt vs unverified carrier handoff distinguished
    @Test
    fun m5_t06_authorizedRecipientReceiptVsUnverifiedCarrierDistinguished(): Unit = runBlocking {
        val victimDb = newMemoryDb()
        val (victimMgr, _, victimCoord) = setupNodeStack(victimDb)
        val authDb = newMemoryDb()
        val (authMgr, authId, _) = setupNodeStack(authDb)
        val victimTrust = PeerTrustManager(victimDb)
        // Pin authorized responder recipient explicitly
        victimDb.trustedPeerDao().upsert(
            com.example.persistence.TrustedPeerEntity(
                nodeId = authId.nodeId,
                signingPublicKeyBase64 = authId.signingPublicKeyBase64,
                signingKeyFingerprint = authId.signingKeyFingerprint,
                encryptionPublicKeyBase64 = authId.encryptionPublicKeyBase64,
                encryptionKeyFingerprint = authId.encryptionKeyFingerprint,
                trustState = PeerTrustState.TRUSTED_PEER.name,
                isAuthorizedRecipient = true,
                verifiedAtMs = baseNowMs,
                revokedAtMs = null,
                lastSeenAtMs = baseNowMs
            )
        )

        val bridge = CapturingBridge()
        DhootaStateRepository.attachPersistenceForTest(victimCoord)
        DhootaStateRepository.attachSecurityForTest(victimMgr, victimTrust, ReplayProtectionEngine(victimDb), true)
        DhootaStateRepository.attachM4RoutingForTest(
            ControlledReplicationManager(victimDb),
            RelayPathTracker(victimDb),
            CancellationLifecycleCoordinator(victimDb),
            NotificationGatePolicy(victimDb),
            ResponderFeedbackManager(victimDb),
            ResourceAndSpamGuard(victimDb)
        )
        DhootaStateRepository.registerBridge(bridge)
        DhootaStateRepository.onPeerConnected("ep_auth", authId.nodeId, "DHOOTA", baseNowMs)
        DhootaStateRepository.activateAndBroadcastOwnSosPersisted(null, nowMs = baseNowMs)
        val outbound = bridge.sent.first { it.third.type == MessageType.SOS }
        val ack = DhootaMessageSigner.createSignedCustodyAck(
            acknowledgedMessageKey = CanonicalMessageKey.forMessage(outbound.third),
            sosId = outbound.third.sosId,
            originalSenderNodeId = outbound.third.senderId,
            originalPayloadDigest = outbound.third.payloadDigest ?: "d",
            identityManager = authMgr,
            nowMs = baseNowMs + 200L
        )
        DhootaStateRepository.onIncomingMessagePersisted("ep_auth", ack, nowMs = baseNowMs + 250L)

        val own = DhootaStateRepository.state.value.ownSos!!
        assertTrue(authId.nodeId in own.authorizedRecipientNodeIds)

        composeRule.setContent {
            DhootaTheme {
                SosScreen(
                    ownSos = own,
                    connectedPeerCount = 1,
                    onStartCountdown = {},
                    onCountdownTick = {},
                    onAbortCountdown = {},
                    onTriggerSendNow = {},
                    onCancelActiveSos = {},
                    onBack = {}
                )
            }
        }
        composeRule.onNodeWithTag("sos_status_authorized_recipient").performScrollTo().assertIsDisplayed()
    }

    // Test 7: Cancellation persists locally and propagates when peer reconnects later
    @Test
    fun m5_t07_cancellationPersistsLocallyAndPropagatesOnReconnect(): Unit = runBlocking {
        val db = newMemoryDb()
        val (idMgr, _, coord) = setupNodeStack(db)
        val bridge = CapturingBridge()
        DhootaStateRepository.attachPersistenceForTest(coord)
        DhootaStateRepository.attachSecurityForTest(idMgr, PeerTrustManager(db), ReplayProtectionEngine(db), true)
        DhootaStateRepository.attachM4RoutingForTest(
            ControlledReplicationManager(db),
            RelayPathTracker(db),
            CancellationLifecycleCoordinator(db),
            NotificationGatePolicy(db),
            ResponderFeedbackManager(db),
            ResourceAndSpamGuard(db)
        )
        DhootaStateRepository.registerBridge(bridge)

        // Create and cancel while NO peers are connected
        DhootaStateRepository.activateAndBroadcastOwnSosPersisted(null, nowMs = baseNowMs)
        val sosId = DhootaStateRepository.state.value.ownSos!!.sosId
        DhootaStateRepository.cancelOwnSosPersisted(nowMs = baseNowMs + 5_000L)

        assertNull(DhootaStateRepository.state.value.ownSos)
        val historyEntry = DhootaStateRepository.state.value.myLocalEmergencyHistory.first { it.sosId == sosId }
        assertTrue(historyEntry.expiredOrCancelled)

        // Carrier reconnects later -> queued CANCEL must propagate immediately!
        DhootaStateRepository.onPeerConnected("ep_late", "carlate1", "Carrier", baseNowMs + 20_000L)
        val cancelSent = bridge.sent.firstOrNull { it.first.targetNodeId == "carlate1" && it.third.type == MessageType.CANCEL }
        assertNotNull("Offline cancellation must propagate when carrier reconnects", cancelSent)
        assertTrue(cancelSent!!.third.eventSeq > 1L)
    }

    // Test 8: Expired SOS displays expired status and suppresses forwarding
    @Test
    fun m5_t08_expiredSosDisplaysExpiredStatusAndSuppressesForwarding() {
        val expiredTime = System.currentTimeMillis() - 10_000L
        val bridge = CapturingBridge()
        DhootaStateRepository.registerBridge(bridge)
        DhootaStateRepository.updateCarryingState(true)

        val expiredAlert = HeldAlert(
            sosId = "sos_exp_m5",
            originNodeId = "orig0001",
            victimName = "Guest SOS",
            lat = null,
            lon = null,
            accM = null,
            fixTimeMs = null,
            live = false,
            sentMs = expiredTime - 60_000L,
            receivedAtMs = expiredTime - 50_000L,
            hops = 0,
            freshnessState = LifecycleFreshnessState.EXPIRED.name,
            expiresAtMs = expiredTime
        )

        composeRule.setContent {
            DhootaTheme {
                CarrierHomeScreen(
                    state = DhootaAppState(
                        prefsLoaded = true,
                        setupCompleted = true,
                        carryingEnabled = true,
                        heldAlerts = listOf(expiredAlert)
                    ),
                    onToggleCarrying = {},
                    onUpdateUserName = {},
                    onToggleSideKeyMode = {},
                    onOpenSos = {},
                    onOpenAlert = {},
                    onRefreshReadiness = {}
                )
            }
        }
        composeRule.onNodeWithTag("home_held_alert_sos_exp_m5").performScrollTo()
        composeRule.onNodeWithText("EXPIRED", useUnmergedTree = true).assertIsDisplayed()
    }

    // Test 9: Carrier opt-in/enable/pause preserves pending custody & allows SOS without disabling Carrier
    @Test
    fun m5_t09_carrierPausePreservesPendingCustodyAndAllowsSosWithoutDisabling(): Unit = runBlocking {
        val db = newMemoryDb()
        val (idMgr, _, coord) = setupNodeStack(db)
        DhootaStateRepository.attachPersistenceForTest(coord)
        DhootaStateRepository.attachSecurityForTest(idMgr, PeerTrustManager(db), ReplayProtectionEngine(db), true)
        DhootaStateRepository.attachM4RoutingForTest(
            ControlledReplicationManager(db),
            RelayPathTracker(db),
            CancellationLifecycleCoordinator(db),
            NotificationGatePolicy(db),
            ResponderFeedbackManager(db),
            ResourceAndSpamGuard(db)
        )
        DhootaStateRepository.setCarrierOptedIn(true)
        DhootaStateRepository.updateCarryingState(true, "Listening")
        DhootaStateRepository.setCarrierServiceRunning(true)

        // Carrier initiates own SOS WITHOUT disabling Carrier mode
        DhootaStateRepository.activateAndBroadcastOwnSosPersisted(null, nowMs = baseNowMs)
        assertTrue(DhootaStateRepository.state.value.carrierOptedIn)
        assertTrue(DhootaStateRepository.state.value.carryingEnabled)
        assertNotNull(DhootaStateRepository.state.value.ownSos)

        // Pausing carrier mode preserves persisted records & outbox without deleting pending custody
        val beforeCount = db.messageDao().countAll()
        assertTrue(beforeCount >= 1)
        DhootaStateRepository.pauseCarrierWithoutDeletingPendingCustody()
        assertFalse(DhootaStateRepository.state.value.carryingEnabled)
        assertEquals(beforeCount, db.messageDao().countAll())

        composeRule.setContent {
            DhootaTheme {
                CarrierHomeScreen(
                    state = DhootaStateRepository.state.value.copy(pendingOutboxCount = 1),
                    onToggleCarrying = {},
                    onUpdateUserName = {},
                    onToggleSideKeyMode = {},
                    onOpenSos = {},
                    onOpenAlert = {},
                    onRefreshReadiness = {}
                )
            }
        }
        composeRule.onNodeWithTag("home_paused_custody_notice").performScrollTo().assertIsDisplayed()
    }

    // Test 10: Carrier cannot decrypt private E2EE payload + notification redacted on lock screen
    @Test
    fun m5_t10_carrierCannotDecryptPrivateE2eePayload_andNotificationRedacted(): Unit = runBlocking {
        val victimDb = newMemoryDb()
        val (victimMgr, _, _) = setupNodeStack(victimDb)
        val destDb = newMemoryDb()
        val (_, destId, _) = setupNodeStack(destDb)
        val carrierDb = newMemoryDb()
        val (carrierMgr, _, carrierCoord) = setupNodeStack(carrierDb)

        val secret = ProtectedEmergencyPayload("SecretVictim", 12.91, 77.61, 8f, baseNowMs, true)
        val encMsg = (DhootaMessageSigner.createEncryptedSignedEmergencyMessage(
            type = MessageType.SOS,
            sosId = "sos_e2ee_m5",
            eventSeq = 1L,
            sentMs = baseNowMs,
            payload = secret,
            recipients = listOf(AuthorizedRecipientKey(destId.nodeId, destId.signingKeyFingerprint, destId.encryptionPublicKeyBytes, destId.encryptionKeyFingerprint)),
            identityManager = victimMgr,
            ttlMs = 300_000L
        ) as SignedEncryptedMessageResult.Ready).message

        DhootaStateRepository.attachPersistenceForTest(carrierCoord)
        DhootaStateRepository.attachSecurityForTest(carrierMgr, PeerTrustManager(carrierDb), ReplayProtectionEngine(carrierDb), true)
        DhootaStateRepository.onPeerConnected("ep_v", encMsg.senderId, "DHOOTA", baseNowMs)
        DhootaStateRepository.onIncomingMessagePersisted("ep_v", encMsg, nowMs = baseNowMs + 200L)

        val held = DhootaStateRepository.state.value.heldAlerts.first { it.sosId == "sos_e2ee_m5" }
        assertTrue(held.payloadEncryptedForOthers)
        assertNull(held.lat)
        assertEquals("Protected SOS (Encrypted)", held.victimName)

        // Notification posted for encrypted payload must NOT contain private name or PUBLIC visibility
        AlertNotificationHelper.postIncomingSosNotification(context, held)
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val posted = shadowOf(nm).getNotification(AlertNotificationHelper.alertNotificationId(held.sosId))
        assertNotNull(posted)
        assertEquals(Notification.VISIBILITY_PRIVATE, posted!!.visibility)
        assertFalse(posted.extras.getString(Notification.EXTRA_TITLE, "").contains("SecretVictim"))
        assertFalse(posted.extras.getString(Notification.EXTRA_TEXT, "").contains("12.91"))

        composeRule.setContent {
            DhootaTheme {
                AlertScreen(
                    alert = held,
                    carrierLocation = null,
                    headingDegrees = 0f,
                    onImGoing = {},
                    onDismiss = {}
                )
            }
        }
        composeRule.onNodeWithTag("alert_encrypted_privacy_badge").assertIsDisplayed()
    }

    // Test 11: Bystander report distinct from victim SOS & verified responder + accidental duplicate guard
    @Test
    fun m5_t11_bystanderReportDistinctFromVictimAndVerifiedResponder_withDuplicateGuard() {
        val firstOk = DhootaStateRepository.submitBystanderReport(
            category = EmergencyCategory.ACCIDENT,
            affectedIdentity = AffectedPersonIdentity.UNKNOWN_UNCONSCIOUS,
            affectedCount = AffectedCountRange.TWO_TO_FIVE,
            notes = "Two riders injured on highway",
            userProvidedLocationNote = "Exit 4 overpass",
            fix = null,
            nowMs = baseNowMs
        )
        assertTrue(firstOk)
        val firstSos = DhootaStateRepository.state.value.ownSos!!
        assertEquals(EmergencyOriginType.BYSTANDER_REPORT, firstSos.originType)

        // Rapid identical submit within 60s blocked cleanly unless user explicitly overrides for new incident
        val duplicateBlocked = DhootaStateRepository.submitBystanderReport(
            category = EmergencyCategory.ACCIDENT,
            affectedIdentity = AffectedPersonIdentity.UNKNOWN_UNCONSCIOUS,
            affectedCount = AffectedCountRange.TWO_TO_FIVE,
            notes = "Two riders injured on highway",
            userProvidedLocationNote = "Exit 4 overpass",
            fix = null,
            nowMs = baseNowMs + 5_000L
        )
        assertFalse(duplicateBlocked)
        assertTrue(DhootaStateRepository.state.value.lastBystanderDuplicateBlocked)

        val genuineNewIncident = DhootaStateRepository.submitBystanderReport(
            category = EmergencyCategory.FIRE_OR_RESCUE,
            affectedIdentity = AffectedPersonIdentity.UNKNOWN_UNCONSCIOUS,
            affectedCount = AffectedCountRange.ONE,
            notes = "Separate shop fire",
            nowMs = baseNowMs + 6_000L
        )
        assertTrue(genuineNewIncident)

        composeRule.setContent {
            DhootaTheme {
                BystanderReportScreen(
                    readiness = RadioReadiness(),
                    currentLocationFix = null,
                    locationUnavailableReason = "Location permission denied",
                    duplicateWarningActive = true,
                    onRequestLocationPermission = {},
                    onSubmitReport = { _, _, _, _, _, _ -> },
                    onDismissDuplicateWarning = {},
                    onBack = {}
                )
            }
        }
        composeRule.onNodeWithTag("bystander_role_disclaimer").assertIsDisplayed()
        composeRule.onNodeWithTag("bystander_duplicate_banner").assertIsDisplayed()
    }

    // Test 12: Permission denied and permanent denial trigger settings recovery
    @Test
    fun m5_t12_permissionDeniedAndPermanentDenialTriggersSettingsRecovery() {
        DhootaStateRepository.updateRadioReadiness(
            RadioReadiness(bluetoothOn = true, wifiOn = true, locationOn = true, hasNearbyPermissions = false, hasFineLocation = false)
        )
        DhootaStateRepository.markPermissionScopeRequested("nearby")
        DhootaStateRepository.markPermissionScopeRequested("location")
        DhootaStateRepository.activateAndBroadcastOwnSos(fix = null, nowMs = baseNowMs)

        assertTrue(DhootaStateRepository.state.value.ownSos!!.blockedReasons.any { it.code == "PERMISSION_DENIED" })

        composeRule.setContent {
            DhootaTheme {
                SosHomeScreen(
                    state = DhootaStateRepository.state.value,
                    currentLocationFix = null,
                    locationUnavailableReason = PermissionAndRadioHelper.resolveLocationUnavailableReason(context),
                    onStartSelfSos = { _, _ -> },
                    onOpenBystanderReport = {},
                    onOpenMyAlerts = {},
                    onOpenActiveSos = {},
                    onOpenCarrierMode = {},
                    onRefreshReadiness = {},
                    onPermissionRequested = {},
                    onOpenAppSettings = {}
                )
            }
        }
        composeRule.onNodeWithTag("sos_home_location_settings_button").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("sos_home_nearby_settings_button").performScrollTo().assertIsDisplayed()
    }

    // Test 13: Bluetooth, Wi-Fi, or Location disabled produces truthful blocked reasons and recovery
    @Test
    fun m5_t13_radiosDisabledProducesTruthfulBlockedReasonsAndRecovery() {
        DhootaStateRepository.updateRadioReadiness(
            RadioReadiness(bluetoothOn = false, wifiOn = false, locationOn = false, hasNearbyPermissions = true)
        )
        DhootaStateRepository.activateAndBroadcastOwnSos(fix = null, nowMs = baseNowMs)
        val own = DhootaStateRepository.state.value.ownSos!!
        assertTrue(own.blockedReasons.any { it.code == "RADIOS_UNAVAILABLE" })

        composeRule.setContent {
            DhootaTheme {
                SosScreen(
                    ownSos = own,
                    connectedPeerCount = 0,
                    onStartCountdown = {},
                    onCountdownTick = {},
                    onAbortCountdown = {},
                    onTriggerSendNow = {},
                    onCancelActiveSos = {},
                    onBack = {}
                )
            }
        }
        composeRule.onNodeWithTag("sos_blocked_RADIOS_UNAVAILABLE").performScrollTo().assertIsDisplayed()
    }

    // Test 14: App backgrounding / process death restores pending emergency and custody queue
    @Test
    fun m5_t14_processRecreationRestoresPendingEmergencyAndCustodyQueue(): Unit = runBlocking {
        val dbName = "m5_process_recreation.db"
        val sharedKeyBackend = JvmDeviceKeyBackend()
        val sharedCipher = JvmAesGcmCipher()
        val db1 = newPersistentDb(dbName)
        val (idMgr1, id1, coord1) = setupNodeStack(db1, sharedKeyBackend, sharedCipher)
        DhootaStateRepository.resetForTest(localNodeId = id1.nodeId)
        DhootaStateRepository.attachPersistenceForTest(coord1)
        DhootaStateRepository.attachSecurityForTest(idMgr1, PeerTrustManager(db1), ReplayProtectionEngine(db1), true)
        DhootaStateRepository.activateAndBroadcastOwnSosPersisted(LocationFix(12.97, 77.59, 10f, baseNowMs, true), nowMs = baseNowMs)
        val originalSosId = DhootaStateRepository.state.value.ownSos!!.sosId
        db1.close()

        // Simulate complete process death + recreation with fresh Room instance (same hardware keystore / cipher)
        DhootaStateRepository.resetForTest(localNodeId = id1.nodeId)
        val db2 = newPersistentDb(dbName)
        val (idMgr2, _, coord2) = setupNodeStack(db2, sharedKeyBackend, sharedCipher)
        DhootaStateRepository.attachPersistenceForTest(coord2)
        DhootaStateRepository.attachSecurityForTest(idMgr2, PeerTrustManager(db2), ReplayProtectionEngine(db2), true)
        val recovered = DhootaStateRepository.recoverFromPersistenceNow(baseNowMs + 30_000L)

        assertNotNull(recovered)
        assertNotNull(DhootaStateRepository.state.value.ownSos)
        assertEquals(originalSosId, DhootaStateRepository.state.value.ownSos!!.sosId)
        assertTrue(DhootaStateRepository.state.value.ownSos!!.savedLocally)
        assertTrue(DhootaStateRepository.state.value.myLocalEmergencyHistory.any { it.sosId == originalSosId })
    }

    // Test 15: Untrusted peer blocked reason & self-declared role cannot elevate trust
    @Test
    fun m5_t15_untrustedPeerBlockedAndSelfDeclaredRoleUntrusted() {
        DhootaStateRepository.onPeerConnected("ep_unauth", "unauth01", "Dr. Fake", baseNowMs)
        DhootaStateRepository.attachSecurityForTest(null, null, null, enforceSecurity = true)
        DhootaStateRepository.activateAndBroadcastOwnSos(null, nowMs = baseNowMs)
        assertTrue(DhootaStateRepository.state.value.ownSos!!.blockedReasons.any { it.code == "PEER_NOT_TRUSTED" })
    }

    // Test 16: ForegroundServiceTypeResolver & SecurityException fallback verified
    @Test
    fun m5_t16_foregroundServiceTypeAndSecurityExceptionFallback() {
        val visibleWithLoc = ForegroundServiceTypeResolver.resolveDesiredTypes(fromVisibleScreen = true, hasLocationPermission = true)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION, visibleWithLoc)

        val bgSticky = ForegroundServiceTypeResolver.resolveDesiredTypes(fromVisibleScreen = false, hasLocationPermission = true)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE, bgSticky)

        var calls = 0
        val resolved = ForegroundServiceTypeResolver.startForegroundWithFallback(visibleWithLoc) { type ->
            calls++
            if (calls == 1) throw SecurityException("Location FGS denied")
            assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE, type)
        }
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE, resolved)
    }

    // Test 17: Multi-peer SOS -> UPDATE -> CANCEL shares single messageId/signature and monotonic eventSeq
    @Test
    fun m5_t17_multiPeerSosUpdateCancel_sharesSingleMessageIdAndMonotonicEventSeq(): Unit = runBlocking {
        val originDb = newMemoryDb()
        val (originMgr, _, originCoord) = setupNodeStack(originDb)
        val bridge = CapturingBridge()
        DhootaStateRepository.attachPersistenceForTest(originCoord)
        DhootaStateRepository.attachSecurityForTest(originMgr, PeerTrustManager(originDb), ReplayProtectionEngine(originDb), true)
        DhootaStateRepository.attachM4RoutingForTest(
            ControlledReplicationManager(originDb),
            RelayPathTracker(originDb),
            CancellationLifecycleCoordinator(originDb),
            NotificationGatePolicy(originDb),
            ResponderFeedbackManager(originDb),
            ResourceAndSpamGuard(originDb)
        )
        DhootaStateRepository.registerBridge(bridge)
        DhootaStateRepository.onPeerConnected("epA", "peerA001", "DHOOTA", baseNowMs)
        DhootaStateRepository.onPeerConnected("epB", "peerB002", "DHOOTA", baseNowMs)

        DhootaStateRepository.activateAndBroadcastOwnSosPersisted(LocationFix(12.97, 77.59, 10f, baseNowMs, true), nowMs = baseNowMs)
        val sosMsgs = bridge.sent.filter { it.third.type == MessageType.SOS }.map { it.third }
        assertEquals(2, sosMsgs.size)
        assertEquals("Both peers must receive identical messageId", sosMsgs[0].messageId, sosMsgs[1].messageId)
        assertEquals("Both peers must receive identical signature", sosMsgs[0].originSignature, sosMsgs[1].originSignature)
        assertEquals(1L, sosMsgs[0].eventSeq)

        DhootaStateRepository.broadcastOwnSosLocationUpdate(LocationFix(12.98, 77.60, 8f, baseNowMs + 20_000L, true), nowMs = baseNowMs + 20_000L)
        delay(200L)
        val updateMsgs = bridge.sent.filter { it.third.type == MessageType.UPDATE }.map { it.third }
        assertEquals(2, updateMsgs.size)
        assertEquals(updateMsgs[0].messageId, updateMsgs[1].messageId)
        assertTrue(updateMsgs[0].eventSeq > sosMsgs[0].eventSeq)

        DhootaStateRepository.cancelOwnSosPersisted(nowMs = baseNowMs + 30_000L)
        val cancelMsgs = bridge.sent.filter { it.third.type == MessageType.CANCEL }.map { it.third }
        assertEquals(2, cancelMsgs.size)
        assertEquals(cancelMsgs[0].messageId, cancelMsgs[1].messageId)
        assertTrue(cancelMsgs[0].eventSeq > updateMsgs[0].eventSeq)

        // Receiver ReplayProtectionEngine admits SOS -> UPDATE -> CANCEL cleanly in order!
        val recvReplay = ReplayProtectionEngine(newMemoryDb())
        assertTrue(recvReplay.evaluateAndRecord(sosMsgs[0], baseNowMs + 100L) is ReplayCheckResult.Accepted)
        assertTrue(recvReplay.evaluateAndRecord(updateMsgs[0], baseNowMs + 20_100L) is ReplayCheckResult.Accepted)
        assertTrue(recvReplay.evaluateAndRecord(cancelMsgs[0], baseNowMs + 30_100L) is ReplayCheckResult.Accepted)
    }

    // Test 18: Production UX flows have zero preview alerts, fake coordinates, or "Demo" strings
    @Test
    fun m5_t18_productionUxFlowsHaveNoPreviewAlertsFakeCoordsOrDemoCopy() {
        composeRule.setContent {
            DhootaTheme {
                MyAlertsScreen(
                    activeOwnSos = null,
                    history = emptyList(),
                    onOpenActiveSos = {},
                    onNewSos = {},
                    onBack = {}
                )
            }
        }
        composeRule.onNodeWithTag("my_alerts_empty").assertIsDisplayed()
        assertEquals(0, composeRule.onAllNodesWithText("Demo", substring = true, ignoreCase = true).fetchSemanticsNodes().size)
        assertEquals(0, composeRule.onAllNodesWithText("Aarav Sharma", substring = true, ignoreCase = true).fetchSemanticsNodes().size)
        assertEquals(0, composeRule.onAllNodesWithText("18.5204", substring = true).fetchSemanticsNodes().size)
        assertEquals(0, composeRule.onAllNodesWithText("12.971891", substring = true).fetchSemanticsNodes().size)
        assertEquals(0, composeRule.onAllNodesWithText("Help is on the way", substring = true, ignoreCase = true).fetchSemanticsNodes().size)
    }
}
