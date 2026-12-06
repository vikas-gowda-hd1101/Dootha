package com.example.core

import android.annotation.SuppressLint
import android.content.Context
import com.example.persistence.AndroidKeystoreAesGcmCipher
import com.example.persistence.CanonicalMessageKey
import com.example.persistence.CustodyAckProcessResult
import com.example.persistence.DhootaDatabase
import com.example.persistence.DhootaPersistenceCoordinator
import com.example.persistence.IncomingAdmissionResult
import com.example.persistence.MessageLifecycleStates
import com.example.persistence.OwnSosPersistResult
import com.example.persistence.PendingOutboundCustodyAck
import com.example.persistence.RecoveredPersistenceSnapshot
import com.example.persistence.RetentionCleanupReport
import com.example.routing.AntiSpamDecision
import com.example.routing.BoundedDiagnosticLogBuffer
import com.example.routing.BudgetReservationOutcome
import com.example.routing.CancellationAdmissionResult
import com.example.routing.CancellationLifecycleCoordinator
import com.example.routing.ClockConfidenceEvaluator
import com.example.routing.ControlledReplicationManager
import com.example.routing.DestinationAwareRoutingEngine
import com.example.routing.ExitGatewayTransport
import com.example.routing.FeedbackIngestionResult
import com.example.routing.ForwardingEvaluationContext
import com.example.routing.LifecycleFreshnessState
import com.example.routing.LocationAvailabilityState
import com.example.routing.LocationUpdateCoordinator
import com.example.routing.LocationUpdateDecision
import com.example.routing.LocationUpdateSample
import com.example.routing.NotificationGateInput
import com.example.routing.NotificationGatePolicy
import com.example.routing.PeerRoutingProfile
import com.example.routing.RelayPathTracker
import com.example.routing.RelayTrailVerificationResult
import com.example.routing.ResponderFeedbackManager
import com.example.routing.ResponderFeedbackType
import com.example.routing.ResourceAndSpamGuard
import com.example.routing.UnprovisionedExitGatewayStub
import com.example.security.AndroidKeystoreDeviceKeyBackend
import com.example.security.CanonicalEnvelopeEncoder
import com.example.security.ConnectionDecision
import com.example.security.DestinationPolicies
import com.example.security.DeviceIdentityCrypto
import com.example.security.DeviceIdentityManager
import com.example.security.DhootaMessageSigner
import com.example.security.DhootaPayloadEncryptor
import com.example.security.DhootaProtocolValidator
import com.example.security.IdentityLoadResult
import com.example.security.PayloadDecryptionResult
import com.example.security.PeerKeyVerificationResult
import com.example.security.PeerTrustManager
import com.example.security.PeerTrustState
import com.example.security.ProtocolValidationResult
import com.example.security.ReplayCheckResult
import com.example.security.ReplayProtectionEngine
import com.example.security.SignatureVerificationResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Callback interface registered by CarrierForegroundService to execute transport & alarm actions
 * produced by the pure MeshRouter.
 */
interface DhootaTransportBridge {
    fun sendToNode(attemptKey: TransferMessageKey, targetNodeId: String, message: DhootaMessage)
    fun onIncomingAlert(alert: HeldAlert)
    fun stopAlarmAndCancelNotification(sosId: String)
    fun onVictimSosActivated()
    fun onVictimSosCancelled()
    fun acceptPendingConnection(endpointId: String) {}
    fun rejectPendingConnection(endpointId: String) {}
    fun disconnectEndpoint(endpointId: String) {}
    fun sendRawHandshake(endpointId: String, message: DhootaMessage) {}
}

/**
 * Single process-wide StateFlow repository keeping peers, held alerts, own SOS,
 * tracked transport transfer attempts, durable Room persistence (M2), and radio readiness
 * synchronized across UI and CarrierForegroundService.
 */
object DhootaStateRepository {

    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @SuppressLint("StaticFieldLeak")
    @Volatile
    private var prefsStore: UserPreferencesStore? = null

    @Volatile
    private var persistence: DhootaPersistenceCoordinator? = null

    @Volatile
    private var deviceIdentityManager: DeviceIdentityManager? = null

    @Volatile
    private var peerTrustManager: PeerTrustManager? = null

    @Volatile
    private var replayProtectionEngine: ReplayProtectionEngine? = null

    @Volatile
    private var securityEnforcementEnabled: Boolean = false

    @Volatile
    private var replicationManager: ControlledReplicationManager? = null

    @Volatile
    private var relayPathTracker: RelayPathTracker? = null

    @Volatile
    private var cancellationCoordinator: CancellationLifecycleCoordinator? = null

    @Volatile
    private var notificationGatePolicy: NotificationGatePolicy? = null

    @Volatile
    private var responderFeedbackManager: ResponderFeedbackManager? = null

    @Volatile
    private var resourceAndSpamGuard: ResourceAndSpamGuard? = null

    private var locationUpdateCoordinator: LocationUpdateCoordinator = LocationUpdateCoordinator()
    private val exitGatewayTransport: ExitGatewayTransport = UnprovisionedExitGatewayStub()
    private val diagnosticLogBuffer: BoundedDiagnosticLogBuffer = BoundedDiagnosticLogBuffer()

    @Volatile
    private var bridge: DhootaTransportBridge? = null

    @Volatile
    private var diagnosticLogger: TransportDiagnosticLogger = LogcatTransportDiagnosticLogger

    private var routingState = MeshRoutingState(
        localNodeId = DhootaProtocol.generateNodeId(),
        localDisplayName = ""
    )

    // Pending outbound custody ACKs recovered from Room that must be flushed when their peer connects
    private val pendingOutboundCustodyAcks = LinkedHashMap<String, PendingOutboundCustodyAck>()

    // Live Nearby endpointId <-> ConnectedPeer map
    private val peersByEndpoint = LinkedHashMap<String, ConnectedPeer>()

    @Volatile
    private var lastBudgetExhaustedMessageKey: String? = null

    private val localEmergencyHistoryMap = LinkedHashMap<String, LocalEmergencyHistoryItem>()

    private data class RecentBystanderSignature(
        val signature: String,
        val timestampMs: Long
    )

    private var lastBystanderSubmission: RecentBystanderSignature? = null

    private val _state = MutableStateFlow(
        DhootaAppState(localNodeId = routingState.localNodeId)
    )
    val state: StateFlow<DhootaAppState> = _state.asStateFlow()

    fun init(context: Context) {
        if (prefsStore != null) return
        synchronized(lock) {
            if (prefsStore != null) return
            val appCtx = context.applicationContext
            val store = UserPreferencesStore(appCtx)
            prefsStore = store

            if (persistence == null) {
                runCatching {
                    val db = DhootaDatabase.createPersistent(appCtx)
                    persistence = DhootaPersistenceCoordinator(
                        database = db,
                        cipher = AndroidKeystoreAesGcmCipher()
                    )
                    deviceIdentityManager = DeviceIdentityManager(
                        database = db,
                        backend = AndroidKeystoreDeviceKeyBackend()
                    )
                    peerTrustManager = PeerTrustManager(database = db)
                    replayProtectionEngine = ReplayProtectionEngine(database = db)
                    replicationManager = ControlledReplicationManager(database = db)
                    relayPathTracker = RelayPathTracker(database = db)
                    cancellationCoordinator = CancellationLifecycleCoordinator(database = db)
                    notificationGatePolicy = NotificationGatePolicy(database = db)
                    responderFeedbackManager = ResponderFeedbackManager(database = db)
                    resourceAndSpamGuard = ResourceAndSpamGuard(database = db)
                    securityEnforcementEnabled = true
                }.onFailure { err ->
                    _state.update {
                        it.copy(
                            localStorageError = err.message ?: "Local persistent storage could not be initialized"
                        )
                    }
                }
            }

            scope.launch {
                val fallbackNodeId = store.ensureNodeId()
                val resolvedNodeId = initializeDeviceIdentityInternal() ?: fallbackNodeId
                synchronized(lock) {
                    routingState = routingState.copy(localNodeId = resolvedNodeId)
                    _state.update { it.copy(localNodeId = resolvedNodeId) }
                }
                refreshTrustedPeerCount()
                recoverFromPersistenceNow()
                runRetentionCleanupNow()
                store.prefsFlow.collect { prefs ->
                    synchronized(lock) {
                        val cryptoNodeId = deviceIdentityManager?.currentIdentityOrNull()?.nodeId
                        val effectiveNodeId = cryptoNodeId
                            ?: prefs.localNodeId.ifBlank { routingState.localNodeId }
                        routingState = routingState.copy(
                            localNodeId = effectiveNodeId,
                            localDisplayName = prefs.userName
                        )
                        _state.update { current ->
                            current.copy(
                                prefsLoaded = true,
                                userName = prefs.userName,
                                setupCompleted = prefs.setupCompleted,
                                sideKeyModeEnabled = prefs.sideKeyModeEnabled,
                                localNodeId = effectiveNodeId,
                                carrierOptedIn = prefs.carrierOptedIn,
                                requestedPermissionScopes = prefs.requestedPermissionScopes
                            )
                        }
                    }
                }
            }
        }
    }

    private suspend fun initializeDeviceIdentityInternal(): String? {
        val manager = deviceIdentityManager ?: return null
        return when (val result = manager.initializeIdentity()) {
            is IdentityLoadResult.Ready -> {
                _state.update {
                    it.copy(
                        localNodeId = result.identity.nodeId,
                        deviceFingerprint = result.identity.shortFingerprint,
                        identityError = null
                    )
                }
                result.identity.nodeId
            }
            is IdentityLoadResult.KeyInvalidated -> {
                _state.update {
                    it.copy(
                        identityError = "Device identity key was invalidated (${result.reason}). Signing is disabled to protect identity integrity."
                    )
                }
                result.persistedNodeId.takeIf { it.isNotBlank() }
            }
            is IdentityLoadResult.KeyReplacedMismatch -> {
                _state.update {
                    it.copy(
                        identityError = "Device identity key mismatch detected. Refusing to impersonate previous identity."
                    )
                }
                result.persistedNodeId.takeIf { it.isNotBlank() }
            }
        }
    }

    /** Attaches a test/custom persistence coordinator (e.g. in-memory or file-backed Room in tests). */
    fun attachPersistenceForTest(coordinator: DhootaPersistenceCoordinator?) {
        synchronized(lock) {
            persistence = coordinator
        }
    }

    /** Attaches M3 cryptographic identity, peer trust, and replay protection components for tests. */
    fun attachSecurityForTest(
        identityManager: DeviceIdentityManager?,
        trustManager: PeerTrustManager?,
        replayEngine: ReplayProtectionEngine?,
        enforceSecurity: Boolean = true
    ) {
        synchronized(lock) {
            deviceIdentityManager = identityManager
            peerTrustManager = trustManager
            replayProtectionEngine = replayEngine
            securityEnforcementEnabled = enforceSecurity
            val id = identityManager?.currentIdentityOrNull()
            if (id != null) {
                routingState = routingState.copy(localNodeId = id.nodeId)
                _state.update {
                    it.copy(
                        localNodeId = id.nodeId,
                        deviceFingerprint = id.shortFingerprint,
                        identityError = null
                    )
                }
            }
        }
    }

    /** Attaches M4 controlled routing, lifecycle, notification, feedback, and anti-spam components for tests. */
    fun attachM4RoutingForTest(
        replication: ControlledReplicationManager?,
        relayTracker: RelayPathTracker?,
        cancelCoordinator: CancellationLifecycleCoordinator?,
        notificationGate: NotificationGatePolicy?,
        feedbackManager: ResponderFeedbackManager?,
        spamGuard: ResourceAndSpamGuard?
    ) {
        synchronized(lock) {
            replicationManager = replication
            relayPathTracker = relayTracker
            cancellationCoordinator = cancelCoordinator
            notificationGatePolicy = notificationGate
            responderFeedbackManager = feedbackManager
            resourceAndSpamGuard = spamGuard
        }
    }

    fun getExitGatewayTransport(): ExitGatewayTransport = exitGatewayTransport
    fun getDiagnosticLogSnapshot(): List<String> = diagnosticLogBuffer.snapshot()

    // --- M3 Peer Connection Verification & Trust Controls ---

    suspend fun evaluateConnectionInitiated(
        endpointId: String,
        rawAdvertisedName: String,
        authenticationDigits: String,
        isIncomingConnection: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ): ConnectionDecision {
        val trustMgr = peerTrustManager ?: return ConnectionDecision.AutoAcceptTrusted(
            nodeId = DhootaProtocol.parseAdvertisedName(rawAdvertisedName).nodeId,
            expectedSigningFingerprint = ""
        )
        val parsed = DhootaProtocol.parseAdvertisedName(rawAdvertisedName)
        val decision = trustMgr.evaluateConnectionInitiated(
            endpointId = endpointId,
            advertisedNodeId = parsed.nodeId,
            authenticationDigits = authenticationDigits,
            isIncomingConnection = isIncomingConnection,
            nowMs = nowMs
        )
        _state.update { it.copy(pendingPeerVerifications = trustMgr.getPendingVerifications()) }
        return decision
    }

    fun clearPendingVerificationForEndpoint(endpointId: String) {
        val trustMgr = peerTrustManager ?: return
        trustMgr.clearPendingEndpoint(endpointId)
        _state.update { it.copy(pendingPeerVerifications = trustMgr.getPendingVerifications()) }
    }

    fun confirmPendingPeerVerification(endpointId: String) {
        val trustMgr = peerTrustManager ?: return
        val approved = trustMgr.confirmUserVerification(endpointId) ?: return
        _state.update { it.copy(pendingPeerVerifications = trustMgr.getPendingVerifications()) }
        bridge?.acceptPendingConnection(approved.endpointId)
    }

    fun rejectPendingPeerVerification(endpointId: String, nowMs: Long = System.currentTimeMillis()) {
        val trustMgr = peerTrustManager ?: return
        scope.launch {
            val rejected = trustMgr.rejectUserVerification(endpointId, nowMs)
            _state.update { it.copy(pendingPeerVerifications = trustMgr.getPendingVerifications()) }
            if (rejected != null) {
                bridge?.rejectPendingConnection(rejected.endpointId)
            }
        }
    }

    fun revokeTrustedPeer(nodeId: String, nowMs: Long = System.currentTimeMillis()) {
        val trustMgr = peerTrustManager ?: return
        scope.launch {
            trustMgr.revokePeer(nodeId, nowMs)
            refreshTrustedPeerCount()
            val endpointId = getEndpointIdForNode(nodeId)
            if (endpointId != null) {
                bridge?.disconnectEndpoint(endpointId)
                onPeerDisconnected(endpointId, nowMs)
            }
        }
    }

    fun createOutboundIdentityHandshake(nowMs: Long = System.currentTimeMillis()): DhootaMessage? {
        val idMgr = deviceIdentityManager ?: return null
        if (idMgr.currentIdentityOrNull() == null) return null
        return runCatching { DhootaMessageSigner.createSignedIdentityHandshake(idMgr, nowMs) }.getOrNull()
    }

    private suspend fun refreshTrustedPeerCount() {
        val trustMgr = peerTrustManager ?: return
        val count = runCatching {
            trustMgr.getAllPeers().count { it.trustState == PeerTrustState.TRUSTED_PEER.name }
        }.getOrDefault(0)
        _state.update { it.copy(trustedPeerCount = count) }
    }

    suspend fun recoverFromPersistenceNow(nowMs: Long = System.currentTimeMillis()): RecoveredPersistenceSnapshot? {
        val coordinator = persistence ?: return null
        val localNodeId = synchronized(lock) { routingState.localNodeId }
        // Reconcile any restart-abandoned M4 copy-budget reservations cleanly back into remainingBudget
        replicationManager?.reconcileExpiredReservations(nowMs = nowMs, releaseAllActiveOnRestart = true)
        val snapshot = coordinator.recoverFromDatabase(
            localNodeId = localNodeId,
            nowMs = nowMs,
            localIdentityManager = deviceIdentityManager
        )
        val recoveredTrails = LinkedHashMap<String, List<String>>()
        val tracker = relayPathTracker
        if (tracker != null) {
            for ((sosId, alert) in snapshot.heldAlerts) {
                val trail = tracker.getVerifiedNodeTrail(sosId, alert.originNodeId)
                if (trail.isNotEmpty()) recoveredTrails[sosId] = trail
            }
            snapshot.ownSos?.let { own ->
                val trail = tracker.getVerifiedNodeTrail(own.sosId, localNodeId)
                if (trail.isNotEmpty()) recoveredTrails[own.sosId] = trail
            }
        }
        val enrichedAlerts = snapshot.heldAlerts.mapValues { (sosId, alert) ->
            alert.copy(verifiedRelayTrail = recoveredTrails[sosId].orEmpty())
        }
        val enrichedOwn = snapshot.ownSos?.let { own ->
            own.copy(verifiedRelayTrail = recoveredTrails[own.sosId].orEmpty())
        }
        synchronized(lock) {
            pendingOutboundCustodyAcks.clear()
            for (ack in snapshot.pendingOutboundCustodyAcks) {
                val id = ack.message.ackId ?: continue
                pendingOutboundCustodyAcks[id] = ack
            }
            snapshot.ownSos?.let { own ->
                localEmergencyHistoryMap[own.sosId] = LocalEmergencyHistoryItem(
                    sosId = own.sosId,
                    originType = own.originType,
                    categoryLabel = own.category.label,
                    statusLabel = "Active (recovered after restart)",
                    createdAtMs = own.sentMs ?: nowMs,
                    lastConfirmedEvent = if (own.custodyConfirmedNodeIds.isNotEmpty()) {
                        "Custody confirmed (${own.custodyConfirmedNodeIds.joinToString()})"
                    } else {
                        "Saved on this phone"
                    },
                    lastConfirmedAtMs = own.sentMs,
                    expiredOrCancelled = false
                )
            }
            snapshot.cancelledSosIds.forEach { cancelledId ->
                val existing = localEmergencyHistoryMap[cancelledId]
                if (existing == null) {
                    localEmergencyHistoryMap[cancelledId] = LocalEmergencyHistoryItem(
                        sosId = cancelledId,
                        originType = EmergencyOriginType.SELF_SOS,
                        categoryLabel = EmergencyCategory.MEDICAL.label,
                        statusLabel = "Cancelled (propagates when peers reconnect)",
                        createdAtMs = nowMs,
                        lastConfirmedEvent = "Cancelled tombstone persisted",
                        lastConfirmedAtMs = nowMs,
                        expiredOrCancelled = true
                    )
                }
            }
            routingState = routingState.copy(
                ownSos = enrichedOwn ?: routingState.ownSos,
                heldAlerts = routingState.heldAlerts + enrichedAlerts,
                cancelledSosIds = routingState.cancelledSosIds + snapshot.cancelledSosIds,
                upstreamRoutesBySos = mergeNodeSets(routingState.upstreamRoutesBySos, snapshot.upstreamRoutesBySos),
                completedForwardedNodesBySos = mergeNodeSets(
                    routingState.completedForwardedNodesBySos,
                    snapshot.completedForwardedNodesBySos
                ),
                custodyConfirmedNodesBySos = mergeNodeSets(
                    routingState.custodyConfirmedNodesBySos,
                    snapshot.custodyConfirmedNodesBySos
                ),
                seenFeedback = routingState.seenFeedback + snapshot.seenFeedback,
                transferAttempts = snapshot.recoveredAttempts + routingState.transferAttempts
            )
            enrichedOwn?.let { recoveredOwn ->
                locationUpdateCoordinator.initSosSequence(recoveredOwn.sosId, recoveredOwn.eventSeq)
            }
            _state.update { current ->
                current.copy(
                    localStorageError = snapshot.storageError,
                    pendingOutboxCount = snapshot.pendingOutboxCount,
                    pendingCustodyAckCount = snapshot.pendingCustodyAckCount,
                    verifiedRelayTrailsBySos = recoveredTrails
                )
            }
            syncStateLocked()
        }
        return snapshot
    }

    suspend fun runRetentionCleanupNow(nowMs: Long = System.currentTimeMillis()): RetentionCleanupReport? {
        val coordinator = persistence ?: return null
        val report = coordinator.runBoundedRetentionCleanup(nowMs)
        refreshStorageCountsAsync()
        return report
    }

    fun registerBridge(transportBridge: DhootaTransportBridge?) {
        bridge = transportBridge
    }

    fun setDiagnosticLogger(logger: TransportDiagnosticLogger) {
        diagnosticLogger = logger
    }

    fun getTransferAttempt(key: TransferMessageKey): TransferAttemptRecord? = synchronized(lock) {
        routingState.transferAttempts[key]
    }

    fun getTransferState(key: TransferMessageKey): TransferState = synchronized(lock) {
        routingState.transferStateOf(key)
    }

    fun getAllTransferAttempts(): Map<TransferMessageKey, TransferAttemptRecord> = synchronized(lock) {
        routingState.transferAttempts
    }

    fun completeSetup(name: String) {
        val clean = name.trim()
        if (clean.isEmpty()) return
        synchronized(lock) {
            routingState = routingState.copy(localDisplayName = clean)
            _state.update {
                it.copy(
                    prefsLoaded = true,
                    userName = clean,
                    setupCompleted = true
                )
            }
        }
        prefsStore?.let { store ->
            scope.launch { store.saveUserName(clean, markSetupDone = true) }
        }
    }

    fun updateUserName(name: String) {
        val clean = name.trim()
        if (clean.isEmpty()) return
        synchronized(lock) {
            routingState = routingState.copy(localDisplayName = clean)
            _state.update { it.copy(userName = clean) }
        }
        prefsStore?.let { store ->
            scope.launch { store.saveUserName(clean, markSetupDone = false) }
        }
    }

    fun setSideKeyMode(enabled: Boolean) {
        _state.update { it.copy(sideKeyModeEnabled = enabled) }
        prefsStore?.let { store ->
            scope.launch { store.setSideKeyMode(enabled) }
        }
    }

    fun updateRadioReadiness(readiness: RadioReadiness) {
        synchronized(lock) {
            _state.update { it.copy(radioReadiness = readiness) }
            syncStateLocked()
        }
    }

    fun updateCarryingState(enabled: Boolean, statusText: String? = null) {
        synchronized(lock) {
            _state.update { current ->
                current.copy(
                    carryingEnabled = enabled,
                    nearbyStatusText = statusText ?: current.nearbyStatusText
                )
            }
            syncStateLocked()
        }
    }

    fun setCarrierOptedIn(optedIn: Boolean) {
        synchronized(lock) {
            _state.update { it.copy(carrierOptedIn = optedIn) }
            syncStateLocked()
        }
        prefsStore?.let { store ->
            scope.launch { store.setCarrierOptedIn(optedIn) }
        }
    }

    fun setCarrierServiceRunning(running: Boolean) {
        synchronized(lock) {
            _state.update { it.copy(carrierServiceRunning = running) }
            syncStateLocked()
        }
    }

    fun pauseCarrierWithoutDeletingPendingCustody() {
        setCarrierOptedIn(false)
        updateCarryingState(
            enabled = false,
            statusText = "Carrier paused — pending alerts kept safely on device"
        )
    }

    fun markPermissionScopeRequested(scopeKey: String) {
        _state.update { it.copy(requestedPermissionScopes = it.requestedPermissionScopes + scopeKey) }
        prefsStore?.let { store ->
            scope.launch { store.markPermissionScopeRequested(scopeKey) }
        }
    }

    fun updateNearbyStatus(statusText: String) {
        _state.update { it.copy(nearbyStatusText = statusText) }
    }

    fun recordLaunchDebug(info: LaunchDebugInfo) {
        _state.update { it.copy(lastLaunchDebug = info) }
    }

    fun getEndpointIdForNode(nodeId: String): String? = synchronized(lock) {
        peersByEndpoint.values.firstOrNull { it.nodeId == nodeId }?.endpointId
    }

    fun getPeerByEndpoint(endpointId: String): ConnectedPeer? = synchronized(lock) {
        peersByEndpoint[endpointId]
    }

    fun getConnectedNodeIds(): Set<String> = synchronized(lock) {
        peersByEndpoint.values.map { it.nodeId }.toSet()
    }

    fun onPeerConnected(endpointId: String, nodeId: String, displayName: String, nowMs: Long = System.currentTimeMillis()) {
        val result: RoutingResult
        val pendingAcksForPeer = mutableListOf<RouterAction>()
        val extraEvents = mutableListOf<TransportDiagnosticEvent>()
        synchronized(lock) {
            // Remove any stale endpoint entry for the same nodeId on reconnect
            val staleEndpoints = peersByEndpoint.filterValues { it.nodeId == nodeId }.keys.toList()
            staleEndpoints.forEach { peersByEndpoint.remove(it) }

            peersByEndpoint[endpointId] = ConnectedPeer(
                endpointId = endpointId,
                nodeId = nodeId,
                displayName = displayName,
                connectedAtMs = nowMs
            )
            val m4Active = replicationManager != null
            result = MeshRouter.onPeerConnected(
                state = routingState,
                peerNodeId = nodeId,
                nowMs = nowMs,
                allowThirdPartyRelay = !m4Active
            )
            // When M4 routing is absent (M1/M2/M3 unit tests), MeshRouter handles third-party relays synchronously above;
            // when M4 routing is active, flushM4ThirdPartyAndFeedbackForPeer evaluates DestinationAwareRoutingEngine + copy budgets.
            routingState = result.state

            // Flush any recovered pending outbound CUSTODY_ACKs waiting for this peer
            val dueAcks = pendingOutboundCustodyAcks.values.filter { it.targetNodeId == nodeId }
            for (ack in dueAcks) {
                val ackRes = MeshRouter.reserveCustodyAckSend(
                    state = routingState,
                    targetNodeId = nodeId,
                    ackMessage = ack.message,
                    nowMs = nowMs
                )
                routingState = ackRes.state
                pendingAcksForPeer += ackRes.actions
                extraEvents += ackRes.diagnosticEvents
            }

            syncStateLocked()
        }
        val allActions = result.actions + pendingAcksForPeer
        persistScheduledActionsAsync(allActions, nowMs)
        emitDiagnostics(result.diagnosticEvents + extraEvents)
        dispatchActions(allActions, nowMs)
        if (replicationManager != null || responderFeedbackManager != null) {
            launchPersistenceGuarded {
                flushM4ThirdPartyAndFeedbackForPeer(nodeId, nowMs)
            }
        }
    }

    fun onPeerDisconnected(endpointId: String, nowMs: Long = System.currentTimeMillis()) {
        val result: RoutingResult
        val impactedRecords: List<TransferAttemptRecord>
        synchronized(lock) {
            val removedPeer = peersByEndpoint.remove(endpointId)
            val beforeStates = routingState.transferAttempts.mapValues { it.value.state }
            result = MeshRouter.onPeerDisconnected(
                state = routingState,
                disconnectedNodeId = removedPeer?.nodeId,
                endpointId = endpointId,
                nowMs = nowMs
            )
            routingState = result.state
            impactedRecords = routingState.transferAttempts.values.filter { rec ->
                beforeStates[rec.key] != rec.state
            }
            syncStateLocked()
        }
        impactedRecords.forEach { persistAttemptAsync(it, nowMs) }
        emitDiagnostics(result.diagnosticEvents)
    }

    fun clearAllPeers(nowMs: Long = System.currentTimeMillis()) {
        val allEvents = mutableListOf<TransportDiagnosticEvent>()
        synchronized(lock) {
            val snapshot = peersByEndpoint.entries.toList()
            peersByEndpoint.clear()
            for ((ep, peer) in snapshot) {
                val res = MeshRouter.onPeerDisconnected(routingState, peer.nodeId, ep, nowMs)
                routingState = res.state
                allEvents += res.diagnosticEvents
            }
            syncStateLocked()
        }
        emitDiagnostics(allEvents)
    }

    // --- Transport delivery accounting callbacks (M1) ---

    fun onOutgoingPayloadBound(
        attemptKey: TransferMessageKey,
        payloadId: Long,
        endpointId: String,
        nowMs: Long = System.currentTimeMillis()
    ) {
        val result: RoutingResult
        val updatedRecord: TransferAttemptRecord?
        synchronized(lock) {
            result = MeshRouter.onTargetPayloadBound(routingState, attemptKey, payloadId, endpointId, nowMs)
            routingState = result.state
            updatedRecord = routingState.transferAttempts[attemptKey]
            syncStateLocked()
        }
        persistAttemptAsync(updatedRecord, nowMs)
        emitDiagnostics(result.diagnosticEvents)
    }

    fun onSendPayloadAccepted(
        attemptKey: TransferMessageKey,
        payloadId: Long,
        endpointId: String,
        nowMs: Long = System.currentTimeMillis()
    ) {
        val result: RoutingResult
        val updatedRecord: TransferAttemptRecord?
        synchronized(lock) {
            result = MeshRouter.onSendPayloadAccepted(routingState, attemptKey, payloadId, endpointId, nowMs)
            routingState = result.state
            updatedRecord = routingState.transferAttempts[attemptKey]
            syncStateLocked()
        }
        persistAttemptAsync(updatedRecord, nowMs)
        emitDiagnostics(result.diagnosticEvents)
    }

    fun onMissingEndpointMapping(
        attemptKey: TransferMessageKey,
        nowMs: Long = System.currentTimeMillis()
    ) {
        val result: RoutingResult
        val updatedRecord: TransferAttemptRecord?
        synchronized(lock) {
            result = MeshRouter.onMissingEndpointMapping(routingState, attemptKey, nowMs)
            routingState = result.state
            updatedRecord = routingState.transferAttempts[attemptKey]
            syncStateLocked()
        }
        persistAttemptAsync(updatedRecord, nowMs)
        emitDiagnostics(result.diagnosticEvents)
    }

    fun onSendPayloadTaskFailed(
        attemptKey: TransferMessageKey,
        reason: String,
        nowMs: Long = System.currentTimeMillis()
    ) {
        val result: RoutingResult
        val updatedRecord: TransferAttemptRecord?
        synchronized(lock) {
            result = MeshRouter.onSendPayloadTaskFailed(routingState, attemptKey, reason, nowMs)
            routingState = result.state
            updatedRecord = routingState.transferAttempts[attemptKey]
            syncStateLocked()
        }
        persistAttemptAsync(updatedRecord, nowMs)
        emitDiagnostics(result.diagnosticEvents)
    }

    fun onPayloadTransferUpdate(
        payloadId: Long,
        status: NearbyTransferStatus,
        nowMs: Long = System.currentTimeMillis()
    ) {
        val result: RoutingResult
        val updatedRecord: TransferAttemptRecord?
        synchronized(lock) {
            val mappedKey = routingState.outgoingPayloadToKey[payloadId]
            result = MeshRouter.onPayloadTransferUpdate(routingState, payloadId, status, nowMs)
            routingState = result.state
            updatedRecord = mappedKey?.let { routingState.transferAttempts[it] }
            if (status == NearbyTransferStatus.SUCCESS && updatedRecord?.key?.messageType == MessageType.CUSTODY_ACK) {
                updatedRecord.message.ackId?.let { pendingOutboundCustodyAcks.remove(it) }
            }
            syncStateLocked()
        }
        persistAttemptAsync(updatedRecord, nowMs)
        if ((status == NearbyTransferStatus.FAILURE || status == NearbyTransferStatus.CANCELED) && updatedRecord != null) {
            replicationManager?.let { repMgr ->
                scope.launch {
                    repMgr.releaseReservationOnFailureOrExpiry(updatedRecord.key.keyString, nowMs)
                }
            }
        }
        emitDiagnostics(result.diagnosticEvents)
    }

    suspend fun onPayloadTransferUpdatePersisted(
        payloadId: Long,
        status: NearbyTransferStatus,
        nowMs: Long = System.currentTimeMillis()
    ) {
        val result: RoutingResult
        val updatedRecord: TransferAttemptRecord?
        synchronized(lock) {
            val mappedKey = routingState.outgoingPayloadToKey[payloadId]
            result = MeshRouter.onPayloadTransferUpdate(routingState, payloadId, status, nowMs)
            routingState = result.state
            updatedRecord = mappedKey?.let { routingState.transferAttempts[it] }
            if (status == NearbyTransferStatus.SUCCESS && updatedRecord?.key?.messageType == MessageType.CUSTODY_ACK) {
                updatedRecord.message.ackId?.let { pendingOutboundCustodyAcks.remove(it) }
            }
            syncStateLocked()
        }
        if ((status == NearbyTransferStatus.FAILURE || status == NearbyTransferStatus.CANCELED) && updatedRecord != null) {
            replicationManager?.releaseReservationOnFailureOrExpiry(updatedRecord.key.keyString, nowMs)
        }
        persistence?.let { coordinator ->
            if (updatedRecord != null) {
                coordinator.syncTransferAttempt(updatedRecord, nowMs)
                refreshStorageCountsNow(coordinator)
            }
        }
        emitDiagnostics(result.diagnosticEvents)
    }

    fun processDueRetries(nowMs: Long = System.currentTimeMillis()) {
        val result: RoutingResult
        synchronized(lock) {
            val connectedNodes = peersByEndpoint.values.map { it.nodeId }.toSet()
            result = MeshRouter.collectDueRetries(routingState, connectedNodes, nowMs)
            routingState = result.state
            syncStateLocked()
        }
        persistScheduledActionsAsync(result.actions, nowMs)
        emitDiagnostics(result.diagnosticEvents)
        dispatchActions(result.actions, nowMs)

        if (persistence != null) {
            scope.launch { processAwaitingCustodyRetriesNow(nowMs) }
        }
    }

    /**
     * Checks persisted OutboxEntity rows stuck in TRANSPORT_COMPLETED_AWAITING_CUSTODY
     * past custodyAckTimeoutMs and triggers bounded retry so receiver re-ACKs without
     * creating a second incident.
     */
    suspend fun processAwaitingCustodyRetriesNow(nowMs: Long = System.currentTimeMillis()) {
        val coordinator = persistence ?: return
        val connectedNodes = getConnectedNodeIds()
        if (connectedNodes.isEmpty()) return

        val dueAwaiting = coordinator.collectAwaitingCustodyRetryTargets(connectedNodes, nowMs)
        if (dueAwaiting.isEmpty()) return

        val events = mutableListOf<TransportDiagnosticEvent>()
        val actions: List<RouterAction>
        synchronized(lock) {
            for (outbox in dueAwaiting) {
                val reqRes = MeshRouter.requeueAwaitingCustodyAttempt(routingState, outbox.transferKey, nowMs)
                routingState = reqRes.state
                events += reqRes.diagnosticEvents
            }
            val retryRes = MeshRouter.collectDueRetries(routingState, connectedNodes, nowMs)
            routingState = retryRes.state
            actions = retryRes.actions
            events += retryRes.diagnosticEvents
            syncStateLocked()
        }
        for (action in actions.filterIsInstance<RouterAction.SendToNode>()) {
            val rec = synchronized(lock) { routingState.transferAttempts[action.attemptKey] }
            if (rec != null) {
                coordinator.syncTransferAttempt(rec, nowMs)
            }
        }
        emitDiagnostics(events)
        dispatchActions(actions, nowMs)
    }

    fun hasRetryEligibleForConnectedPeers(): Boolean = synchronized(lock) {
        val connectedNodes = peersByEndpoint.values.map { it.nodeId }.toSet()
        routingState.transferAttempts.values.any { record ->
            record.isRetryEligible &&
                record.key.targetNodeId in connectedNodes &&
                record.consecutiveFailures <= TransportRetryPolicy.MAX_AUTO_RETRIES_PER_CONNECTION
        } || routingState.ownSos?.awaitingCustodyNodeIds?.any { it in connectedNodes } == true
    }

    // --- Incoming message & SOS lifecycle ---

    fun onIncomingMessage(fromEndpointId: String, message: DhootaMessage, nowMs: Long = System.currentTimeMillis()) {
        if (persistence != null) {
            scope.launch {
                onIncomingMessagePersisted(fromEndpointId, message, nowMs)
            }
            return
        }
        val result: RoutingResult
        synchronized(lock) {
            val fromNodeId = peersByEndpoint[fromEndpointId]?.nodeId ?: message.senderId
            val connectedNodes = peersByEndpoint.values.map { it.nodeId }.toSet()
            result = MeshRouter.onIncomingMessage(
                state = routingState,
                fromNodeId = fromNodeId,
                message = message,
                connectedNodeIds = connectedNodes,
                nowMs = nowMs
            )
            routingState = result.state
            syncStateLocked()
        }
        emitDiagnostics(result.diagnosticEvents)
        dispatchActions(result.actions, nowMs)
    }

    /**
     * Transactional M2 incoming message admission:
     * - For SOS / UPDATE: commits MessageEntity + InboxEntity + RoutingStateEntity + CustodyAckEntity
     *   + forwarding OutboxEntity rows inside Room `withTransaction` FIRST.
     * - Emits CUSTODY_ACK ONLY AFTER the transaction commits.
     * - On persistence failure or integrity conflict, emits ZERO CUSTODY_ACK.
     * - On CUSTODY_ACK: validates matching outbox + expected target node before marking custody confirmed.
     */
    suspend fun onIncomingMessagePersisted(
        fromEndpointId: String,
        message: DhootaMessage,
        nowMs: Long = System.currentTimeMillis(),
        simulatePersistenceFailure: Boolean = false
    ) {
        val coordinator = persistence
        if (coordinator == null) {
            onIncomingMessage(fromEndpointId, message, nowMs)
            return
        }

        val (fromNodeId, localNodeId, connectedNodes, isOwnOrCancelled) = synchronized(lock) {
            val fNode = peersByEndpoint[fromEndpointId]?.nodeId ?: message.senderId
            val lNode = routingState.localNodeId
            val peers = peersByEndpoint.values.map { it.nodeId }.toSet()
            val skip = (message.type == MessageType.SOS || message.type == MessageType.UPDATE) &&
                (routingState.ownSos?.sosId == message.sosId || message.senderId == lNode)
            Quadruple(fNode, lNode, peers, skip)
        }
        if (isOwnOrCancelled) return

        // --- M3 Fail-Closed Security Gate (runs BEFORE any Room write or MeshRouter mutation) ---
        var decryptedPayload: com.example.security.ProtectedEmergencyPayload? = null
        if (securityEnforcementEnabled) {
            val validation = DhootaProtocolValidator.validateMessage(
                msg = message,
                nowMs = nowMs,
                requireSignedV2 = true
            )
            if (validation is ProtocolValidationResult.Rejected) {
                emitSecurityDiagnostic(
                    event = "M3_PROTOCOL_REJECTED",
                    sosId = message.sosId,
                    peerNodeId = fromNodeId,
                    endpointId = fromEndpointId,
                    type = message.type,
                    reason = validation.code,
                    nowMs = nowMs
                )
                return
            }

            // Handle signed IDENTITY_HANDSHAKE immediately for peer key continuity & pinning
            if (message.type == MessageType.IDENTITY_HANDSHAKE) {
                val trustMgr = peerTrustManager ?: return
                val signBytes = message.originPublicKey?.let { DeviceIdentityCrypto.decodeBase64(it) }
                val encBytes = message.encryptionPublicKey?.let { DeviceIdentityCrypto.decodeBase64(it) }
                if (signBytes == null || encBytes == null) {
                    bridge?.disconnectEndpoint(fromEndpointId)
                    return
                }
                when (
                    val verifyRes = trustMgr.verifyAndPinPeerIdentity(
                        endpointId = fromEndpointId,
                        claimedNodeId = message.senderId,
                        signingPublicKeyBytes = signBytes,
                        encryptionPublicKeyBytes = encBytes,
                        nowMs = nowMs
                    )
                ) {
                    is PeerKeyVerificationResult.Verified -> {
                        synchronized(lock) {
                            val existing = peersByEndpoint[fromEndpointId]
                            if (existing != null) {
                                peersByEndpoint[fromEndpointId] = existing.copy(
                                    nodeId = verifyRes.peer.nodeId,
                                    authenticated = true
                                )
                            }
                            syncStateLocked()
                        }
                        refreshTrustedPeerCount()
                        if (replicationManager != null || responderFeedbackManager != null) {
                            flushM4ThirdPartyAndFeedbackForPeer(verifyRes.peer.nodeId, nowMs)
                        }
                    }
                    is PeerKeyVerificationResult.KeyMismatchRejected,
                    is PeerKeyVerificationResult.RevokedRejected,
                    is PeerKeyVerificationResult.UnapprovedPeerRejected,
                    is PeerKeyVerificationResult.InvalidIdentityProof -> {
                        emitSecurityDiagnostic(
                            event = "M3_PEER_IDENTITY_REJECTED",
                            sosId = message.sosId,
                            peerNodeId = fromNodeId,
                            endpointId = fromEndpointId,
                            type = message.type,
                            reason = verifyRes.javaClass.simpleName,
                            nowMs = nowMs
                        )
                        bridge?.disconnectEndpoint(fromEndpointId)
                    }
                }
                return
            }

            // Reject revoked or rejected immediate peers and enforce pinned key continuity
            val trustMgr = peerTrustManager
            if (trustMgr != null) {
                val trustState = trustMgr.getPeerTrustState(fromNodeId)
                if (trustState == PeerTrustState.REVOKED_PEER || trustState == PeerTrustState.REJECTED_PEER) {
                    emitSecurityDiagnostic(
                        event = "M3_REVOKED_PEER_MESSAGE_REJECTED",
                        sosId = message.sosId,
                        peerNodeId = fromNodeId,
                        endpointId = fromEndpointId,
                        type = message.type,
                        reason = trustState.name,
                        nowMs = nowMs
                    )
                    bridge?.disconnectEndpoint(fromEndpointId)
                    return
                }
                val pinnedPeer = trustMgr.getTrustedPeer(fromNodeId)
                if (pinnedPeer != null && message.senderId == fromNodeId) {
                    val pinnedBytes = DeviceIdentityCrypto.decodeBase64(pinnedPeer.signingPublicKeyBase64)
                    val presentedBytes = message.originPublicKey?.let { DeviceIdentityCrypto.decodeBase64(it) }
                    if (pinnedBytes != null && presentedBytes != null &&
                        !DeviceIdentityCrypto.constantTimeEquals(pinnedBytes, presentedBytes)
                    ) {
                        emitSecurityDiagnostic(
                            event = "M3_KEY_CONTINUITY_VIOLATION",
                            sosId = message.sosId,
                            peerNodeId = fromNodeId,
                            endpointId = fromEndpointId,
                            type = message.type,
                            reason = "SIGNING_KEY_MISMATCH",
                            nowMs = nowMs
                        )
                        bridge?.disconnectEndpoint(fromEndpointId)
                        return
                    }
                }
            }

            // Persistent replay, monotonic sequence, expiry, and cross-SOS cancellation guard
            val replayEngine = replayProtectionEngine
            if (replayEngine != null) {
                when (val replayResult = replayEngine.evaluateAndRecord(message, nowMs)) {
                    ReplayCheckResult.Accepted -> Unit
                    is ReplayCheckResult.DuplicateCustodyAckIdempotent -> return
                    is ReplayCheckResult.DuplicateMessageRejected,
                    is ReplayCheckResult.ExpiredMessageRejected,
                    is ReplayCheckResult.FutureTimestampRejected,
                    is ReplayCheckResult.StaleSequenceRejected,
                    is ReplayCheckResult.CancelledSosResurrectionRejected,
                    is ReplayCheckResult.CrossOriginMutationRejected -> {
                        emitSecurityDiagnostic(
                            event = "M3_REPLAY_OR_ORDER_REJECTED",
                            sosId = message.sosId,
                            peerNodeId = fromNodeId,
                            endpointId = fromEndpointId,
                            type = message.type,
                            reason = replayResult.javaClass.simpleName,
                            nowMs = nowMs
                        )
                        return
                    }
                }
            }

            // E2EE payload decryption attempt (fail-closed on AuthenticationFailed; carrier-safe if not recipient)
            if (DestinationPolicies.requiresEndToEndEncryption(message.destinationPolicy) &&
                (message.type == MessageType.SOS || message.type == MessageType.UPDATE)
            ) {
                val idMgr = deviceIdentityManager
                if (idMgr != null && idMgr.currentIdentityOrNull() != null) {
                    when (val dec = DhootaPayloadEncryptor.decryptForLocalDevice(message, idMgr)) {
                        is PayloadDecryptionResult.Decrypted -> {
                            decryptedPayload = dec.payload
                        }
                        PayloadDecryptionResult.NotAuthorizedRecipient -> {
                            // Ordinary carrier keeps redacted fields and forwards the intact signed envelope
                            decryptedPayload = null
                        }
                        is PayloadDecryptionResult.AuthenticationFailed -> {
                            emitSecurityDiagnostic(
                                event = "M3_E2EE_DECRYPT_FAILED",
                                sosId = message.sosId,
                                peerNodeId = fromNodeId,
                                endpointId = fromEndpointId,
                                type = message.type,
                                reason = "AEAD_AUTH_FAILED",
                                nowMs = nowMs
                            )
                            return
                        }
                    }
                }
            }

            // M4 relay attestation chain verification (fail-closed on forged attestation)
            if (!message.relayAttestation.isNullOrBlank()) {
                val tracker = relayPathTracker
                if (tracker != null) {
                    val trailResult = tracker.recordVerifiedAttestationChain(message, localNodeId)
                    if (trailResult is RelayTrailVerificationResult.Rejected) {
                        emitSecurityDiagnostic(
                            event = "M4_FORGED_RELAY_ATTESTATION_REJECTED",
                            sosId = message.sosId,
                            peerNodeId = fromNodeId,
                            endpointId = fromEndpointId,
                            type = message.type,
                            reason = "INVALID_RELAY_ATTESTATION",
                            nowMs = nowMs
                        )
                        return
                    }
                }
            }
        }

        // M4 bounded wire, attestation, and rate-limit guards
        val spamGuard = resourceAndSpamGuard
        if (spamGuard != null) {
            val encodedSize = DhootaProtocol.encode(message).size
            val boundsCheck = spamGuard.checkWireAndAttestationBounds(encodedSize, message.relayAttestation)
            if (boundsCheck is AntiSpamDecision.Rejected) {
                emitSecurityDiagnostic(
                    event = "M4_RESOURCE_LIMIT_REJECTED",
                    sosId = message.sosId,
                    peerNodeId = fromNodeId,
                    endpointId = fromEndpointId,
                    type = message.type,
                    reason = boundsCheck.code,
                    nowMs = nowMs
                )
                return
            }
            if (replicationManager != null && (message.type == MessageType.SOS || message.type == MessageType.UPDATE)) {
                val originRate = spamGuard.checkAndRecordOriginEventRate(message.senderId, message.sosId, nowMs)
                if (originRate is AntiSpamDecision.Rejected) {
                    emitSecurityDiagnostic(
                        event = "M4_RATE_LIMIT_REJECTED",
                        sosId = message.sosId,
                        peerNodeId = fromNodeId,
                        endpointId = fromEndpointId,
                        type = message.type,
                        reason = originRate.code,
                        nowMs = nowMs
                    )
                    return
                }
                val peerRate = spamGuard.checkAndRecordPeerTransferRate(fromNodeId, message.sosId, nowMs)
                if (peerRate is AntiSpamDecision.Rejected) {
                    emitSecurityDiagnostic(
                        event = "M4_RATE_LIMIT_REJECTED",
                        sosId = message.sosId,
                        peerNodeId = fromNodeId,
                        endpointId = fromEndpointId,
                        type = message.type,
                        reason = peerRate.code,
                        nowMs = nowMs
                    )
                    return
                }
            }
        }

        when (message.type) {
            MessageType.SOS, MessageType.UPDATE -> {
                val admission = coordinator.admitIncomingMessageTransactionally(
                    fromNodeId = fromNodeId,
                    localNodeId = localNodeId,
                    message = message,
                    connectedTargets = connectedNodes,
                    nowMs = nowMs,
                    simulateTransactionFailure = simulatePersistenceFailure
                )
                when (admission) {
                    IncomingAdmissionResult.RejectedCancelled -> return
                    is IncomingAdmissionResult.IntegrityConflict -> {
                        emitDiagnostics(
                            listOf(
                                TransportDiagnosticEvent(
                                    event = "INTEGRITY_CONFLICT_REJECTED",
                                    timestampMs = nowMs,
                                    messageKey = admission.messageKey,
                                    sosId = message.sosId,
                                    targetNodeId = fromNodeId,
                                    endpointId = fromEndpointId,
                                    messageType = message.type,
                                    attemptNumber = 0,
                                    transferStatus = TransferState.TRANSPORT_FAILED,
                                    failureReason = "PAYLOAD_HASH_MISMATCH"
                                )
                            )
                        )
                        return
                    }
                    is IncomingAdmissionResult.PersistenceFailed -> {
                        _state.update { it.copy(localStorageError = admission.errorMessage) }
                        emitDiagnostics(
                            listOf(
                                TransportDiagnosticEvent(
                                    event = "PERSISTENCE_FAILED_NO_CUSTODY_ACK",
                                    timestampMs = nowMs,
                                    messageKey = "${message.type.name}|${message.sosId}|${message.senderId}|${message.sentMs}",
                                    sosId = message.sosId,
                                    targetNodeId = fromNodeId,
                                    endpointId = fromEndpointId,
                                    messageType = message.type,
                                    attemptNumber = 0,
                                    transferStatus = TransferState.TRANSPORT_FAILED,
                                    failureReason = "PERSISTENCE_COMMIT_FAILED"
                                )
                            )
                        )
                        return
                    }
                    is IncomingAdmissionResult.DuplicateReAck -> {
                        val ackMsgWithDigest = admission.custodyAckMessage.copy(
                            payloadDigest = message.payloadDigest
                        )
                        val ackRes: RoutingResult
                        synchronized(lock) {
                            ackRes = MeshRouter.reserveCustodyAckSend(
                                state = routingState,
                                targetNodeId = fromNodeId,
                                ackMessage = ackMsgWithDigest,
                                nowMs = nowMs
                            )
                            routingState = ackRes.state
                            ackMsgWithDigest.ackId?.let { id ->
                                pendingOutboundCustodyAcks[id] = PendingOutboundCustodyAck(
                                    targetNodeId = fromNodeId,
                                    message = ackMsgWithDigest
                                )
                            }
                            syncStateLocked()
                        }
                        persistScheduledActionsNow(coordinator, ackRes.actions, nowMs)
                        refreshStorageCountsNow(coordinator)
                        emitDiagnostics(ackRes.diagnosticEvents)
                        dispatchActions(ackRes.actions, nowMs)
                    }
                    is IncomingAdmissionResult.AdmittedNew -> {
                        val ackMsgWithDigest = admission.custodyAckMessage.copy(
                            payloadDigest = message.payloadDigest
                        )
                        // Initialize persistent M4 copy budget once per canonical message
                        replicationManager?.initializeBudgetIfAbsent(
                            messageKey = admission.messageKey,
                            sosId = message.sosId,
                            nowMs = nowMs
                        )
                        val freshness = message.expiresAtMs?.let { exp ->
                            ClockConfidenceEvaluator.evaluate(
                                originSentMs = message.sentMs,
                                originExpiresAtMs = exp,
                                nowWallMs = nowMs,
                                localReceiveWallMs = nowMs
                            ).freshnessState
                        } ?: LifecycleFreshnessState.FRESH_CONFIRMED
                        val verifiedTrail = relayPathTracker?.getVerifiedNodeTrail(message.sosId, message.senderId)
                            .orEmpty()
                        val relayEligibleTargets = if (replicationManager != null) {
                            if (_state.value.carryingEnabled) {
                                evaluateM4RelayTargetsForMessage(
                                    message = message,
                                    canonicalMessageKey = admission.messageKey,
                                    candidateNodes = connectedNodes,
                                    freshness = freshness,
                                    isCancelled = false,
                                    nowMs = nowMs
                                )
                            } else {
                                emptySet()
                            }
                        } else {
                            connectedNodes
                        }
                        if (replicationManager != null) {
                            spamGuard?.enforceSafeStorageCap(nowMs)
                        }
                        val allowUrgentPopup = notificationGatePolicy?.let { gate ->
                            gate.evaluateAndRecord(
                                NotificationGateInput(
                                    sosId = message.sosId,
                                    originNodeId = message.senderId,
                                    messageId = message.messageId ?: admission.messageKey,
                                    destinationPolicy = message.destinationPolicy
                                        ?: DestinationPolicies.LOCAL_EMERGENCY_BROADCAST,
                                    originVerified = !securityEnforcementEnabled || message.originSignature != null,
                                    freshnessState = freshness,
                                    isCancelled = false,
                                    localIsAuthorizedRecipient = decryptedPayload != null,
                                    localIsAuthorizedCommunityHelper = false,
                                    localHasVerifiedHealthcareCredential = false,
                                    userAlertsConsented = true,
                                    nowMs = nowMs
                                )
                            ).playAlarmAndFullScreen
                        } ?: true

                        val routerRes: RoutingResult
                        val ackRes: RoutingResult
                        val carryEnabledNow = _state.value.carryingEnabled || replicationManager == null
                        synchronized(lock) {
                            routerRes = MeshRouter.onIncomingMessage(
                                state = routingState,
                                fromNodeId = fromNodeId,
                                message = message,
                                connectedNodeIds = relayEligibleTargets,
                                nowMs = nowMs,
                                allowThirdPartyRelay = carryEnabledNow
                            )
                            var working = routerRes.state
                            val isBystanderWire = message.name.startsWith("Bystander:")
                            val baseAlert = working.heldAlerts[message.sosId]
                            val enrichedAlert = baseAlert?.copy(
                                victimName = decryptedPayload?.victimName ?: baseAlert.victimName,
                                lat = decryptedPayload?.lat ?: baseAlert.lat,
                                lon = decryptedPayload?.lon ?: baseAlert.lon,
                                accM = decryptedPayload?.accM ?: baseAlert.accM,
                                fixTimeMs = decryptedPayload?.fixTimeMs ?: baseAlert.fixTimeMs,
                                live = decryptedPayload?.live ?: baseAlert.live,
                                payloadEncryptedForOthers = if (decryptedPayload != null) false else baseAlert.payloadEncryptedForOthers,
                                messageKey = admission.messageKey,
                                persistedLocally = true,
                                custodyAckSent = true,
                                queuedForwardTargets = admission.forwardTargets.size,
                                freshnessState = freshness.name,
                                expiresAtMs = message.expiresAtMs,
                                verifiedRelayTrail = verifiedTrail,
                                destinationPolicy = message.destinationPolicy.orEmpty(),
                                isBystanderReport = isBystanderWire,
                                unverifiedReporterSupply = isBystanderWire
                            )
                            if (enrichedAlert != null) {
                                working = working.copy(
                                    heldAlerts = working.heldAlerts + (message.sosId to enrichedAlert)
                                )
                            }
                            ackRes = MeshRouter.reserveCustodyAckSend(
                                state = working,
                                targetNodeId = fromNodeId,
                                ackMessage = ackMsgWithDigest,
                                nowMs = nowMs
                            )
                            routingState = ackRes.state
                            ackMsgWithDigest.ackId?.let { id ->
                                pendingOutboundCustodyAcks[id] = PendingOutboundCustodyAck(
                                    targetNodeId = fromNodeId,
                                    message = ackMsgWithDigest
                                )
                            }
                            _state.update { it.copy(localStorageError = null) }
                            syncStateLocked()
                        }
                        val gatedRouterActions = if (allowUrgentPopup) {
                            routerRes.actions
                        } else {
                            routerRes.actions.filterNot { it is RouterAction.TriggerIncomingAlert }
                        }
                        val approvedActions = reserveM4BudgetForActions(
                            actions = gatedRouterActions,
                            canonicalMessageKey = admission.messageKey,
                            nowMs = nowMs
                        ) + ackRes.actions
                        persistScheduledActionsNow(coordinator, approvedActions, nowMs)
                        refreshStorageCountsNow(coordinator)
                        emitDiagnostics(routerRes.diagnosticEvents + ackRes.diagnosticEvents)
                        dispatchActions(approvedActions, nowMs)
                    }
                    is IncomingAdmissionResult.AdmittedUpdate -> {
                        val ackMsgWithDigest = admission.custodyAckMessage.copy(
                            payloadDigest = message.payloadDigest
                        )
                        val freshness = message.expiresAtMs?.let { exp ->
                            ClockConfidenceEvaluator.evaluate(
                                originSentMs = message.sentMs,
                                originExpiresAtMs = exp,
                                nowWallMs = nowMs,
                                localReceiveWallMs = nowMs
                            ).freshnessState
                        } ?: LifecycleFreshnessState.FRESH_CONFIRMED
                        val verifiedTrail = relayPathTracker?.getVerifiedNodeTrail(message.sosId, message.senderId)
                            .orEmpty()
                        val relayEligibleTargets = if (replicationManager != null) {
                            if (_state.value.carryingEnabled) {
                                evaluateM4RelayTargetsForMessage(
                                    message = message,
                                    canonicalMessageKey = admission.messageKey,
                                    candidateNodes = connectedNodes,
                                    freshness = freshness,
                                    isCancelled = false,
                                    nowMs = nowMs
                                )
                            } else {
                                emptySet()
                            }
                        } else {
                            connectedNodes
                        }
                        val routerRes: RoutingResult
                        val ackRes: RoutingResult
                        val carryEnabledNow = _state.value.carryingEnabled || replicationManager == null
                        synchronized(lock) {
                            routerRes = MeshRouter.onIncomingMessage(
                                state = routingState,
                                fromNodeId = fromNodeId,
                                message = message,
                                connectedNodeIds = relayEligibleTargets,
                                nowMs = nowMs,
                                allowThirdPartyRelay = carryEnabledNow
                            )
                            var working = routerRes.state
                            val baseAlert = working.heldAlerts[message.sosId]
                            val enrichedAlert = baseAlert?.copy(
                                victimName = decryptedPayload?.victimName ?: baseAlert.victimName,
                                lat = decryptedPayload?.lat ?: baseAlert.lat,
                                lon = decryptedPayload?.lon ?: baseAlert.lon,
                                accM = decryptedPayload?.accM ?: baseAlert.accM,
                                fixTimeMs = decryptedPayload?.fixTimeMs ?: baseAlert.fixTimeMs,
                                live = decryptedPayload?.live ?: baseAlert.live,
                                payloadEncryptedForOthers = if (decryptedPayload != null) false else baseAlert.payloadEncryptedForOthers,
                                messageKey = admission.messageKey,
                                persistedLocally = true,
                                custodyAckSent = true,
                                queuedForwardTargets = admission.forwardTargets.size,
                                freshnessState = freshness.name,
                                expiresAtMs = message.expiresAtMs,
                                verifiedRelayTrail = verifiedTrail,
                                destinationPolicy = message.destinationPolicy ?: baseAlert.destinationPolicy,
                                eventSeq = maxOf(message.eventSeq, baseAlert.eventSeq),
                                messageId = message.messageId ?: baseAlert.messageId,
                                wireEnvelope = message.takeIf { it.v >= SECURITY_PROTOCOL_VERSION } ?: baseAlert.wireEnvelope
                            )
                            if (enrichedAlert != null) {
                                working = working.copy(
                                    heldAlerts = working.heldAlerts + (message.sosId to enrichedAlert)
                                )
                            }
                            ackRes = MeshRouter.reserveCustodyAckSend(
                                state = working,
                                targetNodeId = fromNodeId,
                                ackMessage = ackMsgWithDigest,
                                nowMs = nowMs
                            )
                            routingState = ackRes.state
                            ackMsgWithDigest.ackId?.let { id ->
                                pendingOutboundCustodyAcks[id] = PendingOutboundCustodyAck(
                                    targetNodeId = fromNodeId,
                                    message = ackMsgWithDigest
                                )
                            }
                            _state.update { it.copy(localStorageError = null) }
                            syncStateLocked()
                        }
                        val approvedActions = reserveM4BudgetForActions(
                            actions = routerRes.actions,
                            canonicalMessageKey = admission.messageKey,
                            nowMs = nowMs
                        ) + ackRes.actions
                        persistScheduledActionsNow(coordinator, approvedActions, nowMs)
                        refreshStorageCountsNow(coordinator)
                        emitDiagnostics(routerRes.diagnosticEvents + ackRes.diagnosticEvents)
                        dispatchActions(approvedActions, nowMs)
                    }
                }
            }

            MessageType.CUSTODY_ACK -> {
                val ackResult = coordinator.processIncomingCustodyAckTransactionally(
                    fromNodeId = fromNodeId,
                    ackMessage = message,
                    nowMs = nowMs
                )
                when (ackResult) {
                    is CustodyAckProcessResult.Confirmed -> {
                        val transferKey = "${message.ackMessageKey}->$fromNodeId"
                        replicationManager?.commitHandoffAfterCustodyAck(transferKey, nowMs)
                        relayPathTracker?.recordCustodyConfirmedHop(
                            sosId = message.sosId,
                            messageId = message.ackMessageKey ?: message.sosId,
                            fromNodeId = localNodeId,
                            toNodeId = fromNodeId,
                            hopNumber = (message.hops + 1).coerceAtMost(MAX_RELAY_HOPS),
                            nowMs = nowMs
                        )
                        val updatedTrail = relayPathTracker?.getVerifiedNodeTrail(message.sosId, localNodeId).orEmpty()
                        val isAuthorizedPeer = peerTrustManager?.getTrustedPeer(fromNodeId)?.isAuthorizedRecipient == true
                        val routerRes: RoutingResult
                        synchronized(lock) {
                            routerRes = MeshRouter.handleIncomingCustodyAck(
                                state = routingState,
                                fromNodeId = fromNodeId,
                                message = message,
                                nowMs = nowMs
                            )
                            var working = routerRes.state
                            val curOwn = working.ownSos
                            if (curOwn != null && curOwn.sosId == message.sosId) {
                                val nextAuthSet = if (isAuthorizedPeer) {
                                    curOwn.authorizedRecipientNodeIds + fromNodeId
                                } else {
                                    curOwn.authorizedRecipientNodeIds
                                }
                                val nextTrail = if (updatedTrail.isNotEmpty()) updatedTrail else curOwn.verifiedRelayTrail
                                val nextConfirmedLabel = if (isAuthorizedPeer) {
                                    "Authorized recipient $fromNodeId confirmed custody"
                                } else {
                                    "Trusted peer $fromNodeId confirmed durable storage"
                                }
                                working = working.copy(
                                    ownSos = curOwn.copy(
                                        verifiedRelayTrail = nextTrail,
                                        forwardedPeerCount = maxOf(curOwn.forwardedPeerCount, nextTrail.size),
                                        authorizedRecipientNodeIds = nextAuthSet,
                                        lastConfirmedEvent = nextConfirmedLabel,
                                        lastConfirmedAtMs = nowMs
                                    )
                                )
                                localEmergencyHistoryMap[curOwn.sosId]?.let { hist ->
                                    localEmergencyHistoryMap[curOwn.sosId] = hist.copy(
                                        statusLabel = "Custody confirmed ($fromNodeId)",
                                        lastConfirmedEvent = nextConfirmedLabel,
                                        lastConfirmedAtMs = nowMs
                                    )
                                }
                            }
                            routingState = working
                            syncStateLocked()
                        }
                        refreshStorageCountsNow(coordinator)
                        emitDiagnostics(routerRes.diagnosticEvents)
                    }
                    is CustodyAckProcessResult.Rejected -> {
                        emitDiagnostics(
                            listOf(
                                TransportDiagnosticEvent(
                                    event = "CUSTODY_ACK_REJECTED",
                                    timestampMs = nowMs,
                                    messageKey = message.ackMessageKey ?: "unknown",
                                    sosId = message.sosId,
                                    targetNodeId = fromNodeId,
                                    endpointId = fromEndpointId,
                                    messageType = MessageType.CUSTODY_ACK,
                                    attemptNumber = 0,
                                    transferStatus = TransferState.TRANSPORT_FAILED,
                                    failureReason = ackResult.reason
                                )
                            )
                        )
                    }
                }
            }

            MessageType.CANCEL -> {
                val cancelCoord = cancellationCoordinator
                if (cancelCoord != null && securityEnforcementEnabled) {
                    when (val cancelCheck = cancelCoord.admitAuthenticatedCancel(message, nowMs, requireSignedV2 = true)) {
                        is CancellationAdmissionResult.Rejected -> {
                            emitSecurityDiagnostic(
                                event = "M4_CANCEL_REJECTED",
                                sosId = message.sosId,
                                peerNodeId = fromNodeId,
                                endpointId = fromEndpointId,
                                type = MessageType.CANCEL,
                                reason = cancelCheck.code,
                                nowMs = nowMs
                            )
                            return
                        }
                        is CancellationAdmissionResult.AcceptedAndCancelled -> Unit
                    }
                }
                val routerRes: RoutingResult
                synchronized(lock) {
                    routerRes = MeshRouter.onIncomingMessage(
                        state = routingState,
                        fromNodeId = fromNodeId,
                        message = message,
                        connectedNodeIds = connectedNodes,
                        nowMs = nowMs
                    )
                    routingState = routerRes.state
                    syncStateLocked()
                }
                val relayTargets = routerRes.actions
                    .filterIsInstance<RouterAction.SendToNode>()
                    .map { it.targetNodeId }
                    .toSet()
                val relayCancelMsg = routerRes.actions
                    .filterIsInstance<RouterAction.SendToNode>()
                    .firstOrNull()?.message
                coordinator.persistCancelTransactionally(
                    sosId = message.sosId,
                    originNodeId = message.senderId,
                    cancelMessage = relayCancelMsg,
                    relayTargets = relayTargets,
                    nowMs = nowMs
                )
                refreshStorageCountsNow(coordinator)
                emitDiagnostics(routerRes.diagnosticEvents)
                dispatchActions(routerRes.actions, nowMs)
            }

            MessageType.RECEIPT, MessageType.GOING -> {
                if (message.type == MessageType.GOING) {
                    val fbMgr = responderFeedbackManager
                    if (fbMgr != null) {
                        val fbResult = fbMgr.ingestIncomingFeedback(
                            msg = message,
                            localNodeId = localNodeId,
                            expectedOriginNodeId = synchronized(lock) {
                                routingState.ownSos?.takeIf { it.sosId == message.sosId }?.let { localNodeId }
                                    ?: routingState.heldAlerts[message.sosId]?.originNodeId
                            },
                            nowMs = nowMs,
                            requireSignedV2 = securityEnforcementEnabled
                        )
                        if (fbResult is FeedbackIngestionResult.Persisted && fbResult.deliveredToOrigin) {
                            val fbType = runCatching {
                                ResponderFeedbackType.valueOf(
                                    message.feedbackType ?: ResponderFeedbackType.ASSISTANCE_ACCEPTED.name
                                )
                            }.getOrDefault(ResponderFeedbackType.ASSISTANCE_ACCEPTED)
                            val note = ResponderFeedbackManager.truthfulStatusText(fbType, message.name)
                            synchronized(lock) {
                                val own = routingState.ownSos
                                if (own != null && own.sosId == message.sosId && note !in own.responderFeedbackNotes) {
                                    routingState = routingState.copy(
                                        ownSos = own.copy(responderFeedbackNotes = own.responderFeedbackNotes + note)
                                    )
                                }
                            }
                        }
                    }
                }
                val routerRes: RoutingResult
                synchronized(lock) {
                    routerRes = MeshRouter.onIncomingMessage(
                        state = routingState,
                        fromNodeId = fromNodeId,
                        message = message,
                        connectedNodeIds = connectedNodes,
                        nowMs = nowMs
                    )
                    routingState = routerRes.state
                    syncStateLocked()
                }
                coordinator.recordSeenFeedback(FeedbackKey(message.type, message.sosId, message.senderId), nowMs)
                emitDiagnostics(routerRes.diagnosticEvents)
                dispatchActions(routerRes.actions, nowMs)
            }

            MessageType.IDENTITY_HANDSHAKE -> Unit
        }
    }

    fun beginSosCountdown(): Boolean {
        synchronized(lock) {
            val current = routingState.ownSos
            if (current != null && (current.phase == SosPhase.ACTIVE || current.phase == SosPhase.COUNTDOWN)) {
                return false
            }
            val newSos = ActiveSosState(
                sosId = DhootaProtocol.generateSosId(),
                phase = SosPhase.COUNTDOWN,
                countdownSeconds = 5
            )
            routingState = routingState.copy(ownSos = newSos)
            syncStateLocked()
            return true
        }
    }

    fun updateCountdownSeconds(secondsLeft: Int) {
        synchronized(lock) {
            val current = routingState.ownSos ?: return
            if (current.phase != SosPhase.COUNTDOWN) return
            routingState = routingState.copy(ownSos = current.copy(countdownSeconds = secondsLeft.coerceAtLeast(0)))
            syncStateLocked()
        }
    }

    fun abortCountdown() {
        synchronized(lock) {
            val current = routingState.ownSos ?: return
            if (current.phase == SosPhase.COUNTDOWN) {
                routingState = routingState.copy(ownSos = null)
                syncStateLocked()
            }
        }
    }

    fun activateAndBroadcastOwnSos(
        fix: LocationFix?,
        nowMs: Long = System.currentTimeMillis(),
        category: EmergencyCategory = EmergencyCategory.MEDICAL,
        userProvidedLocationNote: String = "",
        locationUnavailableReason: String? = null
    ) {
        val result: RoutingResult
        val ownMessage: DhootaMessage
        val connectedNodes: Set<String>
        synchronized(lock) {
            val sosId = routingState.ownSos?.sosId ?: DhootaProtocol.generateSosId(nowMs)
            locationUpdateCoordinator.initSosSequence(sosId, 1L)
            connectedNodes = peersByEndpoint.values.map { it.nodeId }.toSet()
            ownMessage = buildOwnMessageWithSecurity(
                type = MessageType.SOS,
                sosId = sosId,
                fix = fix,
                eventSeq = 1L,
                nowMs = nowMs
            )
            result = MeshRouter.startOwnSosBroadcast(
                state = routingState,
                sosId = sosId,
                fix = fix,
                connectedNodeIds = connectedNodes,
                nowMs = nowMs,
                preparedMessage = ownMessage
            )
            val baseOwn = result.state.ownSos?.copy(
                originType = EmergencyOriginType.SELF_SOS,
                category = category,
                userProvidedLocationNote = userProvidedLocationNote.trim(),
                locationUnavailableReason = locationUnavailableReason,
                lastConfirmedEvent = "SOS created locally (Guest/Offline ready)",
                lastConfirmedAtMs = nowMs,
                expiresAtMs = ownMessage.expiresAtMs ?: (nowMs + DEFAULT_MESSAGE_TTL_MS)
            )
            routingState = result.state.copy(ownSos = baseOwn)
            localEmergencyHistoryMap[sosId] = LocalEmergencyHistoryItem(
                sosId = sosId,
                originType = EmergencyOriginType.SELF_SOS,
                categoryLabel = category.label,
                statusLabel = "Active (saved on this phone)",
                createdAtMs = nowMs,
                lastConfirmedEvent = "SOS created locally",
                lastConfirmedAtMs = nowMs,
                expiredOrCancelled = false,
                userProvidedLocationNote = userProvidedLocationNote.trim()
            )
            _state.update { it.copy(lastBystanderDuplicateBlocked = false) }
            syncStateLocked()
        }
        val repMgr = replicationManager
        if (repMgr != null) {
            launchPersistenceGuarded {
                repMgr.initializeBudgetIfAbsent(CanonicalMessageKey.forMessage(ownMessage), ownMessage.sosId, nowMs = nowMs)
            }
        }
        persistence?.let { coordinator ->
            launchPersistenceGuarded {
                persistOwnSosInternal(coordinator, ownMessage, connectedNodes, result.actions, nowMs)
            }
        }
        emitDiagnostics(result.diagnosticEvents)
        dispatchActions(result.actions, nowMs)
        bridge?.onVictimSosActivated()
    }

    /**
     * Submits a Bystander-reported emergency (M5-D) without representing the reporter as the victim
     * or a verified healthcare responder, and guards against accidental duplicate submissions.
     */
    fun submitBystanderReport(
        category: EmergencyCategory,
        affectedIdentity: AffectedPersonIdentity,
        affectedCount: AffectedCountRange,
        notes: String = "",
        userProvidedLocationNote: String = "",
        fix: LocationFix? = null,
        locationUnavailableReason: String? = null,
        allowDuplicateOverride: Boolean = false,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        val cleanNotes = notes.trim()
        val cleanLocNote = userProvidedLocationNote.trim()
        val dedupSig = "${category.name}|${affectedIdentity.name}|${affectedCount.name}|$cleanNotes|$cleanLocNote"
        val result: RoutingResult
        val ownMessage: DhootaMessage
        val connectedNodes: Set<String>
        synchronized(lock) {
            val prev = lastBystanderSubmission
            if (!allowDuplicateOverride && prev != null && prev.signature == dedupSig && (nowMs - prev.timestampMs) < 60_000L) {
                _state.update { it.copy(lastBystanderDuplicateBlocked = true) }
                return false
            }
            val sosId = DhootaProtocol.generateSosId(nowMs)
            locationUpdateCoordinator.initSosSequence(sosId, 1L)
            connectedNodes = peersByEndpoint.values.map { it.nodeId }.toSet()
            val privacySafeSummary = buildString {
                append("Bystander: ${category.label} (${affectedCount.label}, ${affectedIdentity.label})")
                if (cleanNotes.isNotBlank()) {
                    append(" — ")
                    append(cleanNotes.take(60))
                }
            }.take(MAX_DISPLAY_NAME_LENGTH)
            ownMessage = buildOwnMessageWithSecurity(
                type = MessageType.SOS,
                sosId = sosId,
                fix = fix,
                eventSeq = 1L,
                nowMs = nowMs,
                overrideDisplayName = privacySafeSummary
            )
            result = MeshRouter.startOwnSosBroadcast(
                state = routingState,
                sosId = sosId,
                fix = fix,
                connectedNodeIds = connectedNodes,
                nowMs = nowMs,
                preparedMessage = ownMessage
            )
            val baseOwn = result.state.ownSos?.copy(
                originType = EmergencyOriginType.BYSTANDER_REPORT,
                category = category,
                affectedPersonIdentity = affectedIdentity,
                affectedCountRange = affectedCount,
                reporterDescription = cleanNotes,
                userProvidedLocationNote = cleanLocNote,
                locationUnavailableReason = locationUnavailableReason,
                lastConfirmedEvent = "Bystander report saved locally (unverified reporter)",
                lastConfirmedAtMs = nowMs,
                expiresAtMs = ownMessage.expiresAtMs ?: (nowMs + DEFAULT_MESSAGE_TTL_MS)
            )
            routingState = result.state.copy(ownSos = baseOwn)
            lastBystanderSubmission = RecentBystanderSignature(dedupSig, nowMs)
            localEmergencyHistoryMap[sosId] = LocalEmergencyHistoryItem(
                sosId = sosId,
                originType = EmergencyOriginType.BYSTANDER_REPORT,
                categoryLabel = category.label,
                statusLabel = "Active bystander report",
                createdAtMs = nowMs,
                lastConfirmedEvent = "Saved locally (unverified reporter)",
                lastConfirmedAtMs = nowMs,
                expiredOrCancelled = false,
                userProvidedLocationNote = cleanLocNote
            )
            _state.update { it.copy(lastBystanderDuplicateBlocked = false) }
            syncStateLocked()
        }
        val repMgr = replicationManager
        if (repMgr != null) {
            launchPersistenceGuarded {
                repMgr.initializeBudgetIfAbsent(CanonicalMessageKey.forMessage(ownMessage), ownMessage.sosId, nowMs = nowMs)
            }
        }
        persistence?.let { coordinator ->
            launchPersistenceGuarded {
                persistOwnSosInternal(coordinator, ownMessage, connectedNodes, result.actions, nowMs)
            }
        }
        emitDiagnostics(result.diagnosticEvents)
        dispatchActions(result.actions, nowMs)
        bridge?.onVictimSosActivated()
        return true
    }

    fun clearBystanderDuplicateWarning() {
        _state.update { it.copy(lastBystanderDuplicateBlocked = false) }
    }

    suspend fun activateAndBroadcastOwnSosPersisted(
        fix: LocationFix?,
        nowMs: Long = System.currentTimeMillis(),
        category: EmergencyCategory = EmergencyCategory.MEDICAL,
        userProvidedLocationNote: String = "",
        locationUnavailableReason: String? = null
    ) {
        val result: RoutingResult
        val ownMessage: DhootaMessage
        val connectedNodes: Set<String>
        synchronized(lock) {
            val sosId = routingState.ownSos?.sosId ?: DhootaProtocol.generateSosId(nowMs)
            locationUpdateCoordinator.initSosSequence(sosId, 1L)
            connectedNodes = peersByEndpoint.values.map { it.nodeId }.toSet()
            ownMessage = buildOwnMessageWithSecurity(
                type = MessageType.SOS,
                sosId = sosId,
                fix = fix,
                eventSeq = 1L,
                nowMs = nowMs
            )
            result = MeshRouter.startOwnSosBroadcast(
                state = routingState,
                sosId = sosId,
                fix = fix,
                connectedNodeIds = connectedNodes,
                nowMs = nowMs,
                preparedMessage = ownMessage
            )
            val baseOwn = result.state.ownSos?.copy(
                originType = EmergencyOriginType.SELF_SOS,
                category = category,
                userProvidedLocationNote = userProvidedLocationNote.trim(),
                locationUnavailableReason = locationUnavailableReason,
                lastConfirmedEvent = "SOS created locally (Guest/Offline ready)",
                lastConfirmedAtMs = nowMs,
                expiresAtMs = ownMessage.expiresAtMs ?: (nowMs + DEFAULT_MESSAGE_TTL_MS)
            )
            routingState = result.state.copy(ownSos = baseOwn)
            localEmergencyHistoryMap[sosId] = LocalEmergencyHistoryItem(
                sosId = sosId,
                originType = EmergencyOriginType.SELF_SOS,
                categoryLabel = category.label,
                statusLabel = "Active (saved on this phone)",
                createdAtMs = nowMs,
                lastConfirmedEvent = "SOS created locally",
                lastConfirmedAtMs = nowMs,
                expiredOrCancelled = false,
                userProvidedLocationNote = userProvidedLocationNote.trim()
            )
            syncStateLocked()
        }
        replicationManager?.initializeBudgetIfAbsent(
            CanonicalMessageKey.forMessage(ownMessage),
            ownMessage.sosId,
            nowMs = nowMs
        )
        persistence?.let { coordinator ->
            persistOwnSosInternal(coordinator, ownMessage, connectedNodes, result.actions, nowMs)
        }
        emitDiagnostics(result.diagnosticEvents)
        dispatchActions(result.actions, nowMs)
        bridge?.onVictimSosActivated()
    }

    private suspend fun persistOwnSosInternal(
        coordinator: DhootaPersistenceCoordinator,
        ownMessage: DhootaMessage,
        connectedNodes: Set<String>,
        actions: List<RouterAction>,
        nowMs: Long
    ) {
        when (val persisted = coordinator.persistOwnSosTransactionally(ownMessage, connectedNodes, nowMs)) {
            is OwnSosPersistResult.Success -> {
                synchronized(lock) {
                    val currentOwn = routingState.ownSos
                    if (currentOwn != null && currentOwn.sosId == ownMessage.sosId) {
                        routingState = routingState.copy(
                            ownSos = currentOwn.copy(
                                savedLocally = true,
                                lastConfirmedEvent = currentOwn.lastConfirmedEvent ?: "SOS saved locally",
                                lastConfirmedAtMs = currentOwn.lastConfirmedAtMs ?: nowMs
                            )
                        )
                    }
                    _state.update { it.copy(localStorageError = null) }
                    syncStateLocked()
                }
                persistScheduledActionsNow(coordinator, actions, nowMs)
                refreshStorageCountsNow(coordinator)
            }
            is OwnSosPersistResult.Failed -> {
                _state.update { it.copy(localStorageError = persisted.errorMessage) }
            }
        }
    }

    fun broadcastOwnSosLocationUpdate(fix: LocationFix, nowMs: Long = System.currentTimeMillis()) {
        val currentSosId = synchronized(lock) { routingState.ownSos?.sosId } ?: return
        val decision = locationUpdateCoordinator.evaluateOutgoingUpdate(
            sosId = currentSosId,
            sample = LocationUpdateSample(
                lat = fix.lat,
                lon = fix.lon,
                accM = fix.accM,
                fixTimeMs = fix.fixTimeMs,
                live = fix.live,
                availabilityState = if (fix.live) {
                    LocationAvailabilityState.LIVE_FIX
                } else {
                    LocationAvailabilityState.LAST_KNOWN_FIX
                }
            ),
            nowMs = nowMs
        )
        if (decision !is LocationUpdateDecision.Emit) {
            diagnosticLogBuffer.record("LOCATION_UPDATE_SKIPPED sosId=$currentSosId decision=${decision.javaClass.simpleName}")
            return
        }
        val result: RoutingResult
        val updateMsg: DhootaMessage?
        val connectedNodes: Set<String>
        synchronized(lock) {
            connectedNodes = peersByEndpoint.values.map { it.nodeId }.toSet()
            val own = routingState.ownSos
            val prepared = if (own != null && own.phase == SosPhase.ACTIVE) {
                buildOwnMessageWithSecurity(
                    type = MessageType.UPDATE,
                    sosId = own.sosId,
                    fix = fix,
                    eventSeq = decision.eventSeq,
                    nowMs = nowMs
                )
            } else {
                null
            }
            result = MeshRouter.sendOwnSosUpdate(
                state = routingState,
                fix = fix,
                connectedNodeIds = connectedNodes,
                nowMs = nowMs,
                preparedMessage = prepared
            )
            routingState = result.state
            updateMsg = prepared
            syncStateLocked()
        }
        if (updateMsg != null) {
            val repMgr = replicationManager
            if (repMgr != null) {
                launchPersistenceGuarded {
                    repMgr.initializeBudgetIfAbsent(CanonicalMessageKey.forMessage(updateMsg), updateMsg.sosId, nowMs = nowMs)
                }
            }
            persistence?.let { coordinator ->
                launchPersistenceGuarded {
                    persistOwnSosInternal(coordinator, updateMsg, connectedNodes, result.actions, nowMs)
                }
            }
        }
        emitDiagnostics(result.diagnosticEvents)
        dispatchActions(result.actions, nowMs)
    }

    fun cancelOwnSos(nowMs: Long = System.currentTimeMillis()) {
        val result: RoutingResult
        val cancelledSosId: String?
        val localNodeId: String
        val connectedNodes: Set<String>
        var cancelMsg: DhootaMessage? = null
        synchronized(lock) {
            cancelledSosId = routingState.ownSos?.sosId
            localNodeId = routingState.localNodeId
            connectedNodes = peersByEndpoint.values.map { it.nodeId }.toSet()
            if (cancelledSosId != null && routingState.ownSos?.phase == SosPhase.ACTIVE) {
                val cancelSeq = locationUpdateCoordinator.nextSequence(cancelledSosId)
                cancelMsg = buildOwnMessageWithSecurity(
                    type = MessageType.CANCEL,
                    sosId = cancelledSosId,
                    fix = null,
                    eventSeq = cancelSeq,
                    nowMs = nowMs
                )
            }
            result = MeshRouter.cancelOwnSos(
                state = routingState,
                connectedNodeIds = connectedNodes,
                nowMs = nowMs,
                preparedMessage = cancelMsg
            )
            routingState = result.state
            if (cancelledSosId != null) {
                localEmergencyHistoryMap[cancelledSosId]?.let { hist ->
                    localEmergencyHistoryMap[cancelledSosId] = hist.copy(
                        statusLabel = "Cancelled locally (queued to propagate on reconnect)",
                        lastConfirmedEvent = "Cancelled by user",
                        lastConfirmedAtMs = nowMs,
                        expiredOrCancelled = true
                    )
                }
            }
            syncStateLocked()
        }
        if (cancelledSosId != null) {
            persistence?.let { coordinator ->
                launchPersistenceGuarded {
                    coordinator.persistCancelTransactionally(
                        sosId = cancelledSosId,
                        originNodeId = localNodeId,
                        cancelMessage = cancelMsg,
                        relayTargets = connectedNodes,
                        nowMs = nowMs
                    )
                    refreshStorageCountsNow(coordinator)
                }
            }
        }
        emitDiagnostics(result.diagnosticEvents)
        dispatchActions(result.actions, nowMs)
        bridge?.onVictimSosCancelled()
    }

    suspend fun cancelOwnSosPersisted(nowMs: Long = System.currentTimeMillis()) {
        val result: RoutingResult
        val cancelledSosId: String?
        val localNodeId: String
        val connectedNodes: Set<String>
        var cancelMsg: DhootaMessage? = null
        synchronized(lock) {
            cancelledSosId = routingState.ownSos?.sosId
            localNodeId = routingState.localNodeId
            connectedNodes = peersByEndpoint.values.map { it.nodeId }.toSet()
            if (cancelledSosId != null && routingState.ownSos?.phase == SosPhase.ACTIVE) {
                val cancelSeq = locationUpdateCoordinator.nextSequence(cancelledSosId)
                cancelMsg = buildOwnMessageWithSecurity(
                    type = MessageType.CANCEL,
                    sosId = cancelledSosId,
                    fix = null,
                    eventSeq = cancelSeq,
                    nowMs = nowMs
                )
            }
            result = MeshRouter.cancelOwnSos(
                state = routingState,
                connectedNodeIds = connectedNodes,
                nowMs = nowMs,
                preparedMessage = cancelMsg
            )
            routingState = result.state
            if (cancelledSosId != null) {
                localEmergencyHistoryMap[cancelledSosId]?.let { hist ->
                    localEmergencyHistoryMap[cancelledSosId] = hist.copy(
                        statusLabel = "Cancelled locally (queued to propagate on reconnect)",
                        lastConfirmedEvent = "Cancelled by user",
                        lastConfirmedAtMs = nowMs,
                        expiredOrCancelled = true
                    )
                }
            }
            syncStateLocked()
        }
        if (cancelledSosId != null) {
            persistence?.let { coordinator ->
                coordinator.persistCancelTransactionally(
                    sosId = cancelledSosId,
                    originNodeId = localNodeId,
                    cancelMessage = cancelMsg,
                    relayTargets = connectedNodes,
                    nowMs = nowMs
                )
                refreshStorageCountsNow(coordinator)
            }
        }
        emitDiagnostics(result.diagnosticEvents)
        dispatchActions(result.actions, nowMs)
        bridge?.onVictimSosCancelled()
    }

    fun markCarrierGoing(sosId: String, nowMs: Long = System.currentTimeMillis()) {
        val result: RoutingResult
        val alertOrigin: String?
        val responderName: String
        synchronized(lock) {
            alertOrigin = routingState.heldAlerts[sosId]?.originNodeId
            responderName = routingState.localDisplayName
            val connectedNodes = peersByEndpoint.values.map { it.nodeId }.toSet()
            result = MeshRouter.markCarrierGoing(
                state = routingState,
                sosId = sosId,
                connectedNodeIds = connectedNodes,
                nowMs = nowMs
            )
            routingState = result.state
            syncStateLocked()
        }
        persistence?.let { coordinator ->
            scope.launch { coordinator.markAlertLifecycle(sosId, MessageLifecycleStates.RESPONDING) }
        }
        val fbMgr = responderFeedbackManager
        val idMgr = deviceIdentityManager
        if (fbMgr != null && idMgr != null && idMgr.currentIdentityOrNull() != null && !alertOrigin.isNullOrBlank()) {
            scope.launch {
                runCatching {
                    fbMgr.createAndPersistFeedback(
                        sosId = sosId,
                        originNodeId = alertOrigin,
                        feedbackType = ResponderFeedbackType.ASSISTANCE_ACCEPTED,
                        responderDisplayName = responderName,
                        identityManager = idMgr,
                        nowMs = nowMs
                    )
                }
            }
        }
        emitDiagnostics(result.diagnosticEvents)
        dispatchActions(result.actions, nowMs)
    }

    fun dismissCarrierAlert(sosId: String) {
        val result: RoutingResult
        synchronized(lock) {
            result = MeshRouter.dismissCarrierAlert(routingState, sosId)
            routingState = result.state
            if (_state.value.activeAlertSosId == sosId) {
                _state.update { it.copy(activeAlertSosId = null) }
            }
            syncStateLocked()
        }
        persistence?.let { coordinator ->
            launchPersistenceGuarded { coordinator.markAlertLifecycle(sosId, MessageLifecycleStates.DISMISSED_SILENT_RELAY) }
        }
        emitDiagnostics(result.diagnosticEvents)
        dispatchActions(result.actions)
    }

    fun setActiveAlertSosId(sosId: String?) {
        _state.update { it.copy(activeAlertSosId = sosId) }
    }

    /** Test-only reset helper for deterministic Robolectric/unit tests. */
    fun resetForTest(
        userName: String = "",
        setupCompleted: Boolean = false,
        sideKeyModeEnabled: Boolean = false,
        localNodeId: String = "test0001",
        logger: TransportDiagnosticLogger = NoOpTransportDiagnosticLogger
    ) {
        scope.coroutineContext.cancelChildren()
        synchronized(lock) {
            prefsStore = null
            persistence = null
            deviceIdentityManager = null
            peerTrustManager = null
            replayProtectionEngine = null
            replicationManager = null
            relayPathTracker = null
            cancellationCoordinator = null
            notificationGatePolicy = null
            responderFeedbackManager = null
            resourceAndSpamGuard = null
            locationUpdateCoordinator = LocationUpdateCoordinator()
            securityEnforcementEnabled = false
            bridge = null
            diagnosticLogger = logger
            peersByEndpoint.clear()
            pendingOutboundCustodyAcks.clear()
            lastBystanderSubmission = null
            lastBudgetExhaustedMessageKey = null
            localEmergencyHistoryMap.clear()
            routingState = MeshRoutingState(
                localNodeId = localNodeId,
                localDisplayName = userName
            )
            _state.value = DhootaAppState(
                prefsLoaded = true,
                userName = userName,
                setupCompleted = setupCompleted,
                sideKeyModeEnabled = sideKeyModeEnabled,
                localNodeId = localNodeId
            )
        }
    }

    private inline fun launchPersistenceGuarded(crossinline block: suspend () -> Unit) {
        scope.launch {
            try {
                block()
            } catch (ce: CancellationException) {
                throw ce
            } catch (ise: IllegalStateException) {
                if (persistence != null && ise.message?.contains("closed", ignoreCase = true) != true) {
                    throw ise
                }
            }
        }
    }

    private fun persistAttemptAsync(record: TransferAttemptRecord?, nowMs: Long) {
        val coordinator = persistence ?: return
        if (record == null) return
        launchPersistenceGuarded {
            coordinator.syncTransferAttempt(record, nowMs)
            refreshStorageCountsNow(coordinator)
        }
    }

    private fun persistScheduledActionsAsync(actions: List<RouterAction>, nowMs: Long) {
        val coordinator = persistence ?: return
        val sendActions = actions.filterIsInstance<RouterAction.SendToNode>()
        if (sendActions.isEmpty()) return
        launchPersistenceGuarded {
            persistScheduledActionsNow(coordinator, sendActions, nowMs)
            refreshStorageCountsNow(coordinator)
        }
    }

    private suspend fun persistScheduledActionsNow(
        coordinator: DhootaPersistenceCoordinator,
        actions: List<RouterAction>,
        nowMs: Long
    ) {
        for (action in actions.filterIsInstance<RouterAction.SendToNode>()) {
            val rec = synchronized(lock) { routingState.transferAttempts[action.attemptKey] }
            if (rec != null) {
                coordinator.syncTransferAttempt(rec, nowMs)
            }
        }
    }

    private fun refreshStorageCountsAsync() {
        val coordinator = persistence ?: return
        launchPersistenceGuarded { refreshStorageCountsNow(coordinator) }
    }

    private suspend fun refreshStorageCountsNow(coordinator: DhootaPersistenceCoordinator) {
        val (outboxCount, ackCount) = coordinator.getStorageCounts()
        _state.update {
            it.copy(
                pendingOutboxCount = outboxCount,
                pendingCustodyAckCount = ackCount
            )
        }
    }

    private fun mergeNodeSets(
        a: Map<String, Set<String>>,
        b: Map<String, Set<String>>
    ): Map<String, Set<String>> {
        val merged = LinkedHashMap<String, Set<String>>(a)
        for ((k, v) in b) {
            merged[k] = merged[k].orEmpty() + v
        }
        return merged
    }

    private data class Quadruple<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

    private fun syncStateLocked() {
        val nowMs = System.currentTimeMillis()
        val peersList = peersByEndpoint.values.toList()
        val alertsList = routingState.heldAlerts.values.sortedByDescending { it.receivedAtMs }
        val currentSnapshot = _state.value
        val own = routingState.ownSos
        val blocked = computeBlockedReasonsLocked(own, peersList, currentSnapshot, nowMs)
        val enrichedOwn = own?.copy(blockedReasons = blocked)
        val queueItems = buildCarrierQueueItemsLocked()
        val carrierBlocked = computeBlockedReasonsLocked(null, peersList, currentSnapshot, nowMs)
        val historyList = localEmergencyHistoryMap.values.sortedByDescending { it.createdAtMs }
        _state.update { current ->
            current.copy(
                connectedPeers = peersList,
                heldAlerts = alertsList,
                ownSos = enrichedOwn,
                carrierQueueItems = queueItems,
                myLocalEmergencyHistory = historyList,
                carrierBlockedReasons = carrierBlocked
            )
        }
    }

    private fun buildCarrierQueueItemsLocked(): List<CarrierQueueItemSummary> {
        return routingState.transferAttempts.values
            .filter {
                it.key.messageType == MessageType.SOS ||
                    it.key.messageType == MessageType.UPDATE ||
                    it.key.messageType == MessageType.CANCEL
            }
            .map { rec ->
                val isCustodyConfirmed = rec.key.targetNodeId in routingState.custodyConfirmedNodesBySos[rec.key.sosId].orEmpty()
                val bucket = when {
                    isCustodyConfirmed && rec.state == TransferState.TRANSPORT_COMPLETED ->
                        CarrierQueueBucket.DURABLY_HANDED_OFF
                    rec.state == TransferState.TRANSPORT_IN_PROGRESS ||
                        (rec.state == TransferState.TRANSPORT_COMPLETED && !isCustodyConfirmed) ->
                        CarrierQueueBucket.FORWARDING
                    rec.state == TransferState.TRANSPORT_FAILED ||
                        (rec.state == TransferState.RETRY_ELIGIBLE && !rec.lastFailureReason.isNullOrBlank()) ->
                        CarrierQueueBucket.FAILED
                    else -> CarrierQueueBucket.WAITING
                }
                CarrierQueueItemSummary(
                    transferKey = rec.key.keyString,
                    sosId = rec.key.sosId,
                    targetNodeId = rec.key.targetNodeId,
                    bucket = bucket,
                    rawState = rec.state.name,
                    attemptCount = rec.attemptNumber,
                    failureReason = rec.lastFailureReason,
                    updatedAtMs = rec.updatedAtMs
                )
            }
            .sortedByDescending { it.updatedAtMs }
    }

    private fun computeBlockedReasonsLocked(
        ownSos: ActiveSosState?,
        peers: List<ConnectedPeer>,
        appSnapshot: DhootaAppState,
        nowMs: Long
    ): List<BlockedDeliveryReason> {
        val reasons = mutableListOf<BlockedDeliveryReason>()
        val readiness = appSnapshot.radioReadiness
        if (!readiness.hasNearbyPermissions) {
            reasons += BlockedDeliveryReason(
                code = "PERMISSION_DENIED",
                title = "Required permission denied",
                detail = "Grant Nearby Bluetooth and Wi-Fi permissions to exchange SOS packets."
            )
        }
        if (!readiness.bluetoothOn && !readiness.wifiOn) {
            reasons += BlockedDeliveryReason(
                code = "RADIOS_UNAVAILABLE",
                title = "Bluetooth or Wi-Fi unavailable",
                detail = "Turn on Bluetooth or Wi-Fi so this device can find nearby peers."
            )
        }
        if (peers.isEmpty()) {
            reasons += BlockedDeliveryReason(
                code = "NO_ELIGIBLE_PEERS",
                title = "No eligible nearby peers",
                detail = "No trusted nearby DHOOTA device is connected yet. SOS remains saved on this device."
            )
        }
        val hasUntrustedOrPending = appSnapshot.pendingPeerVerifications.isNotEmpty() ||
            (securityEnforcementEnabled && peers.any { !it.authenticated })
        if (hasUntrustedOrPending) {
            reasons += BlockedDeliveryReason(
                code = "PEER_NOT_TRUSTED",
                title = "Peer not trusted",
                detail = "A nearby peer has not completed code verification / key authentication yet."
            )
        }
        if (ownSos != null && ownSos.awaitingCustodyNodeIds.isNotEmpty()) {
            reasons += BlockedDeliveryReason(
                code = "AWAITING_CUSTODY_ACK",
                title = "Waiting for a durable custody acknowledgement",
                detail = "Transport transfer finished, awaiting database commit confirmation from ${ownSos.awaitingCustodyNodeIds.joinToString(", ")}."
            )
        }
        val env = ownSos?.signedWireEnvelope
        if (env != null && DestinationPolicies.requiresEndToEndEncryption(env.destinationPolicy) &&
            env.wrappedKeys.isNullOrBlank()
        ) {
            reasons += BlockedDeliveryReason(
                code = "DESTINATION_KEY_NOT_PROVISIONED",
                title = "Destination key not provisioned",
                detail = "No authorized responder encryption key is provisioned on this device."
            )
        }
        if (lastBudgetExhaustedMessageKey != null) {
            reasons += BlockedDeliveryReason(
                code = "BUDGET_EXHAUSTED",
                title = "Forwarding budget exhausted",
                detail = "Replication spray limit reached; remaining copies held for an authorized destination."
            )
        }
        if (ownSos?.expiresAtMs != null && nowMs >= ownSos.expiresAtMs) {
            reasons += BlockedDeliveryReason(
                code = "MESSAGE_EXPIRED",
                title = "Message expired",
                detail = "Emergency lifetime elapsed."
            )
        }
        return reasons
    }

    private fun emitDiagnostics(events: List<TransportDiagnosticEvent>) {
        val logger = diagnosticLogger
        for (event in events) {
            logger.log(event)
        }
    }

    private fun emitSecurityDiagnostic(
        event: String,
        sosId: String,
        peerNodeId: String,
        endpointId: String,
        type: MessageType,
        reason: String,
        nowMs: Long
    ) {
        emitDiagnostics(
            listOf(
                TransportDiagnosticEvent(
                    event = event,
                    timestampMs = nowMs,
                    messageKey = "${type.name}|$sosId",
                    sosId = sosId,
                    targetNodeId = peerNodeId,
                    endpointId = endpointId,
                    messageType = type,
                    attemptNumber = 0,
                    transferStatus = TransferState.TRANSPORT_FAILED,
                    failureReason = reason
                )
            )
        )
    }

    private fun buildOwnMessageWithSecurity(
        type: MessageType,
        sosId: String,
        fix: LocationFix?,
        eventSeq: Long,
        nowMs: Long,
        overrideDisplayName: String? = null
    ): DhootaMessage {
        val safeName = when {
            type == MessageType.CANCEL -> ""
            overrideDisplayName != null -> overrideDisplayName
            else -> routingState.localDisplayName.ifBlank { "Guest SOS" }
        }
        val raw = DhootaMessage(
            type = type,
            sosId = sosId,
            senderId = routingState.localNodeId,
            name = safeName,
            lat = if (type == MessageType.CANCEL) null else fix?.lat,
            lon = if (type == MessageType.CANCEL) null else fix?.lon,
            accM = if (type == MessageType.CANCEL) null else fix?.accM,
            fixTimeMs = if (type == MessageType.CANCEL) null else fix?.fixTimeMs,
            live = if (type == MessageType.CANCEL) false else (fix?.live ?: false),
            sentMs = nowMs,
            hops = 0,
            eventSeq = eventSeq
        )
        return prepareOutboundMessageForSecurity(raw, nowMs)
    }

    private suspend fun evaluateM4RelayTargetsForMessage(
        message: DhootaMessage,
        canonicalMessageKey: String,
        candidateNodes: Set<String>,
        freshness: LifecycleFreshnessState,
        isCancelled: Boolean,
        nowMs: Long
    ): Set<String> {
        val repMgr = replicationManager ?: return candidateNodes
        val budget = repMgr.initializeBudgetIfAbsent(canonicalMessageKey, message.sosId, nowMs = nowMs)
        val eligible = LinkedHashSet<String>()
        for (targetNodeId in candidateNodes) {
            val peerSnap = synchronized(lock) { peersByEndpoint.values.firstOrNull { it.nodeId == targetNodeId } }
                ?: continue
            val trustEntity = peerTrustManager?.getTrustedPeer(targetNodeId)
            val trustState = peerTrustManager?.getPeerTrustState(targetNodeId)
                ?: if (securityEnforcementEnabled) PeerTrustState.UNKNOWN_PEER else PeerTrustState.TRUSTED_PEER
            val isAuthenticated = if (securityEnforcementEnabled) {
                peerSnap.authenticated || trustState == PeerTrustState.TRUSTED_PEER
            } else {
                true
            }
            val alreadyCustody = synchronized(lock) {
                targetNodeId in routingState.custodyConfirmedNodesBySos[message.sosId].orEmpty()
            }
            val inFlight = synchronized(lock) {
                routingState.hasInFlightSosForward(message.sosId, targetNodeId)
            }
            val isUpstream = synchronized(lock) {
                targetNodeId in routingState.upstreamRoutesBySos[message.sosId].orEmpty()
            }
            val decision = DestinationAwareRoutingEngine.evaluateForwarding(
                ForwardingEvaluationContext(
                    localNodeId = synchronized(lock) { routingState.localNodeId },
                    message = message,
                    peer = PeerRoutingProfile(
                        nodeId = targetNodeId,
                        isConnected = true,
                        isAuthenticatedDevice = isAuthenticated,
                        trustState = trustState,
                        carrierEnabled = true,
                        isAuthorizedEncryptionRecipient = trustEntity?.isAuthorizedRecipient == true
                    ),
                    remainingCopyBudget = budget.remainingBudget,
                    strategy = repMgr.config.strategy,
                    alreadyCustodyConfirmed = alreadyCustody,
                    alreadyInFlight = inFlight,
                    isUpstreamOrOrigin = isUpstream,
                    isCancelled = isCancelled,
                    freshnessState = freshness
                )
            )
            if (decision.allowForward) {
                eligible.add(targetNodeId)
            } else {
                if (decision.reason == com.example.routing.RoutingDecisionReason.BUDGET_EXHAUSTED) {
                    lastBudgetExhaustedMessageKey = canonicalMessageKey
                }
                diagnosticLogBuffer.record("M4_FORWARD_SKIP target=$targetNodeId reason=${decision.reason.name}")
            }
        }
        return eligible
    }

    private suspend fun reserveM4BudgetForActions(
        actions: List<RouterAction>,
        canonicalMessageKey: String,
        nowMs: Long
    ): List<RouterAction> {
        val repMgr = replicationManager ?: return actions
        val kept = mutableListOf<RouterAction>()
        for (action in actions) {
            if (action !is RouterAction.SendToNode ||
                (action.message.type != MessageType.SOS && action.message.type != MessageType.UPDATE)
            ) {
                kept += action
                continue
            }
            val trustEntity = peerTrustManager?.getTrustedPeer(action.targetNodeId)
            val outcome = repMgr.reserveCopiesForHandoff(
                messageKey = canonicalMessageKey,
                sosId = action.message.sosId,
                targetNodeId = action.targetNodeId,
                transferKey = action.attemptKey.keyString,
                isAuthorizedDestination = trustEntity?.isAuthorizedRecipient == true,
                nowMs = nowMs
            )
            if (outcome is BudgetReservationOutcome.Reserved) {
                kept += action
            } else {
                synchronized(lock) {
                    val existing = routingState.transferAttempts[action.attemptKey]
                    if (existing != null && existing.state == TransferState.PENDING) {
                        routingState = routingState.copy(
                            transferAttempts = routingState.transferAttempts - action.attemptKey
                        )
                        syncStateLocked()
                    }
                }
            }
        }
        return kept
    }

    private suspend fun flushM4ThirdPartyAndFeedbackForPeer(peerNodeId: String, nowMs: Long) {
        val repMgr = replicationManager
        val coordinator = persistence
        val localId = synchronized(lock) { routingState.localNodeId }
        if (peerNodeId == localId) return

        val actionsToDispatch = mutableListOf<RouterAction>()
        val eventsToEmit = mutableListOf<TransportDiagnosticEvent>()

        // 1. Third-party held alert store-and-forward (only when carrying is explicitly enabled)
        if (repMgr != null && _state.value.carryingEnabled) {
            val alertsSnapshot = synchronized(lock) { routingState.heldAlerts.values.toList() }
            for (alert in alertsSnapshot) {
                if (alert.isDebugPreview) continue
                val isCancelled = synchronized(lock) { alert.sosId in routingState.cancelledSosIds }
                if (isCancelled) continue
                val freshness = if (alert.expiresAtMs != null) {
                    ClockConfidenceEvaluator.evaluate(
                        originSentMs = alert.sentMs,
                        originExpiresAtMs = alert.expiresAtMs,
                        nowWallMs = nowMs,
                        localReceiveWallMs = alert.receivedAtMs
                    ).freshnessState
                } else {
                    runCatching { LifecycleFreshnessState.valueOf(alert.freshnessState) }
                        .getOrDefault(LifecycleFreshnessState.FRESH_CONFIRMED)
                }
                val forwardMsg = alert.toForwardMessage((alert.hops + 1).coerceAtMost(MAX_RELAY_HOPS))
                val msgKey = alert.messageKey.ifBlank { CanonicalMessageKey.forMessage(forwardMsg) }
                val allowedTargets = evaluateM4RelayTargetsForMessage(
                    message = forwardMsg,
                    canonicalMessageKey = msgKey,
                    candidateNodes = setOf(peerNodeId),
                    freshness = freshness,
                    isCancelled = false,
                    nowMs = nowMs
                )
                if (peerNodeId !in allowedTargets) continue

                var scheduledAction: RouterAction.SendToNode? = null
                synchronized(lock) {
                    val outcome = TransportAttemptStateMachine.reservePendingAttempt(
                        attempts = routingState.transferAttempts,
                        message = forwardMsg,
                        targetNodeId = peerNodeId,
                        nowMs = nowMs
                    )
                    routingState = routingState.copy(transferAttempts = outcome.attempts)
                    eventsToEmit += outcome.events
                    if (outcome.allowed) {
                        scheduledAction = RouterAction.SendToNode(
                            targetNodeId = peerNodeId,
                            message = forwardMsg,
                            attemptKey = outcome.record.key,
                            attemptNumber = outcome.record.attemptNumber
                        )
                    }
                    syncStateLocked()
                }
                val candidateAction = scheduledAction ?: continue
                val approved = reserveM4BudgetForActions(listOf(candidateAction), msgKey, nowMs)
                actionsToDispatch += approved
            }
        }

        // 2. Responder feedback store-carry-forward return path toward origin
        val fbMgr = responderFeedbackManager
        if (fbMgr != null) {
            val trustState = peerTrustManager?.getPeerTrustState(peerNodeId)
                ?: if (securityEnforcementEnabled) PeerTrustState.UNKNOWN_PEER else PeerTrustState.TRUSTED_PEER
            val peerAuth = synchronized(lock) {
                peersByEndpoint.values.firstOrNull { it.nodeId == peerNodeId }?.authenticated == true
            }
            if (!securityEnforcementEnabled || (peerAuth && trustState == PeerTrustState.TRUSTED_PEER)) {
                val pendingFeedback = fbMgr.getPendingFeedbackForRelay(nowMs)
                for (fb in pendingFeedback) {
                    if (fb.responderNodeId == peerNodeId) continue
                    val decoded = DhootaProtocol.decode(fb.signedEnvelopeJson.toByteArray(Charsets.UTF_8)) ?: continue
                    if (decoded.hops >= MAX_RELAY_HOPS) continue
                    val relayFb = decoded.copy(hops = decoded.hops + 1)
                    var fbAction: RouterAction.SendToNode? = null
                    synchronized(lock) {
                        val outcome = TransportAttemptStateMachine.reservePendingAttempt(
                            attempts = routingState.transferAttempts,
                            message = relayFb,
                            targetNodeId = peerNodeId,
                            nowMs = nowMs
                        )
                        routingState = routingState.copy(transferAttempts = outcome.attempts)
                        eventsToEmit += outcome.events
                        if (outcome.allowed) {
                            fbAction = RouterAction.SendToNode(
                                targetNodeId = peerNodeId,
                                message = relayFb,
                                attemptKey = outcome.record.key,
                                attemptNumber = outcome.record.attemptNumber
                            )
                        }
                        syncStateLocked()
                    }
                    fbAction?.let {
                        actionsToDispatch += it
                        fbMgr.markFeedbackRelayedAwaitingCustody(fb.feedbackId, nowMs)
                    }
                }
            }
        }

        if (actionsToDispatch.isNotEmpty() && coordinator != null) {
            persistScheduledActionsNow(coordinator, actionsToDispatch, nowMs)
            refreshStorageCountsNow(coordinator)
        }
        emitDiagnostics(eventsToEmit)
        dispatchActions(actionsToDispatch, nowMs)
    }

    private fun prepareOutboundMessageForSecurity(msg: DhootaMessage, nowMs: Long): DhootaMessage {
        if (!securityEnforcementEnabled) return msg
        val idMgr = deviceIdentityManager ?: return msg
        val localId = idMgr.currentIdentityOrNull() ?: return msg
        return runCatching {
            when {
                msg.type == MessageType.CUSTODY_ACK && msg.v < SECURITY_PROTOCOL_VERSION -> {
                    val ackMsgKey = msg.ackMessageKey ?: return msg
                    val origSender = msg.originalSenderId ?: return msg
                    DhootaMessageSigner.createSignedCustodyAck(
                        acknowledgedMessageKey = ackMsgKey,
                        sosId = msg.sosId,
                        originalSenderNodeId = origSender,
                        originalPayloadDigest = msg.payloadDigest ?: CanonicalEnvelopeEncoder.computePayloadDigest(msg),
                        identityManager = idMgr,
                        nowMs = msg.sentMs
                    )
                }
                msg.v < SECURITY_PROTOCOL_VERSION && msg.senderId == localId.nodeId -> {
                    DhootaMessageSigner.signOriginMessage(msg, idMgr)
                }
                msg.senderId != localId.nodeId && msg.v >= SECURITY_PROTOCOL_VERSION -> {
                    // Preserve immutable origin signature while attaching optional per-hop relay attestation
                    DhootaMessageSigner.forwardWithRelayAttestation(msg, msg.hops, idMgr, nowMs)
                }
                else -> msg
            }
        }.getOrDefault(msg)
    }

    private fun dispatchActions(actions: List<RouterAction>, nowMs: Long = System.currentTimeMillis()) {
        val activeBridge = bridge
        for (action in actions) {
            when (action) {
                is RouterAction.SendToNode -> {
                    if (activeBridge != null) {
                        val wireMsg = prepareOutboundMessageForSecurity(action.message, nowMs)
                        activeBridge.sendToNode(action.attemptKey, action.targetNodeId, wireMsg)
                    } else {
                        // Never silently leave an attempt stuck in PENDING when transport bridge is absent
                        onSendPayloadTaskFailed(
                            attemptKey = action.attemptKey,
                            reason = "TRANSPORT_BRIDGE_UNAVAILABLE",
                            nowMs = nowMs
                        )
                    }
                }
                is RouterAction.TriggerIncomingAlert -> {
                    _state.update { it.copy(activeAlertSosId = action.alert.sosId) }
                    activeBridge?.onIncomingAlert(action.alert)
                }
                is RouterAction.StopAlarmAndCancelNotification -> {
                    activeBridge?.stopAlarmAndCancelNotification(action.sosId)
                }
                is RouterAction.CloseAlertScreen -> {
                    _state.update { current ->
                        if (current.activeAlertSosId == action.sosId) {
                            current.copy(activeAlertSosId = null)
                        } else {
                            current
                        }
                    }
                }
            }
        }
    }
}
