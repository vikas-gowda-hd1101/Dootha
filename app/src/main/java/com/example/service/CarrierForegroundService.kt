package com.example.service

import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.location.LocationManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import androidx.core.content.ContextCompat
import com.example.core.DHOOTA_SERVICE_ID
import com.example.core.DhootaMessage
import com.example.core.DhootaProtocol
import com.example.core.DhootaStateRepository
import com.example.core.DhootaTransportBridge
import com.example.core.HeldAlert
import com.example.core.MAX_WIRE_MESSAGE_BYTES
import com.example.core.NearbyStatusFormatter
import com.example.core.NearbyTransferStatus
import com.example.core.SosPhase
import com.example.core.TransferMessageKey
import com.example.core.TransportRetryPolicy
import com.example.security.ConnectionDecision
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.AdvertisingOptions
import com.google.android.gms.nearby.connection.ConnectionInfo
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback
import com.google.android.gms.nearby.connection.ConnectionResolution
import com.google.android.gms.nearby.connection.ConnectionsClient
import com.google.android.gms.nearby.connection.ConnectionsStatusCodes
import com.google.android.gms.nearby.connection.DiscoveredEndpointInfo
import com.google.android.gms.nearby.connection.DiscoveryOptions
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback
import com.google.android.gms.nearby.connection.Payload
import com.google.android.gms.nearby.connection.PayloadCallback
import com.google.android.gms.nearby.connection.PayloadTransferUpdate
import com.google.android.gms.nearby.connection.Strategy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

class CarrierForegroundService : Service(), DhootaTransportBridge {

    companion object {
        const val ACTION_START_CARRYING = "org.dhoota.sos.ACTION_START_CARRYING"
        const val ACTION_START_SOS_TRANSPORT = "org.dhoota.sos.ACTION_START_SOS_TRANSPORT"
        const val ACTION_STOP_CARRYING = "org.dhoota.sos.ACTION_STOP_CARRYING"
        const val ACTION_REFRESH_NAME = "org.dhoota.sos.ACTION_REFRESH_NAME"
        const val EXTRA_FROM_VISIBLE_SCREEN = "org.dhoota.sos.EXTRA_FROM_VISIBLE_SCREEN"
        private const val MAX_TRACKED_ENDPOINTS = 256

        /**
         * Safely starts CarrierForegroundService for explicit Carrier participation.
         */
        fun start(context: Context, fromVisibleScreen: Boolean): Boolean =
            startInternal(context, ACTION_START_CARRYING, fromVisibleScreen)

        /**
         * Starts foreground transport specifically for an active Guest/User SOS without forcing
         * third-party carrier participation to be opted-in.
         */
        fun startForSos(context: Context, fromVisibleScreen: Boolean): Boolean =
            startInternal(context, ACTION_START_SOS_TRANSPORT, fromVisibleScreen)

        private fun startInternal(context: Context, actionName: String, fromVisibleScreen: Boolean): Boolean {
            if (!PermissionAndRadioHelper.hasNearbyPermissions(context)) {
                DhootaStateRepository.updateCarryingState(
                    enabled = false,
                    statusText = "Grant Nearby permissions to start transport"
                )
                return false
            }
            val intent = Intent(context, CarrierForegroundService::class.java).apply {
                action = actionName
                putExtra(EXTRA_FROM_VISIBLE_SCREEN, fromVisibleScreen)
            }
            return try {
                ContextCompat.startForegroundService(context, intent)
                true
            } catch (se: SecurityException) {
                DhootaStateRepository.updateCarryingState(
                    enabled = false,
                    statusText = "Permission required before starting nearby service"
                )
                false
            } catch (ise: IllegalStateException) {
                DhootaStateRepository.updateCarryingState(
                    enabled = false,
                    statusText = "Open DHOOTA on screen to start nearby service"
                )
                false
            } catch (t: Throwable) {
                DhootaStateRepository.updateCarryingState(
                    enabled = false,
                    statusText = "Could not start nearby service: ${t.message ?: "unknown error"}"
                )
                false
            }
        }

        fun stop(context: Context) {
            runCatching {
                val intent = Intent(context, CarrierForegroundService::class.java).apply {
                    action = ACTION_STOP_CARRYING
                }
                context.stopService(intent)
            }
            DhootaStateRepository.setCarrierServiceRunning(false)
            DhootaStateRepository.updateCarryingState(enabled = false, statusText = "Carrier paused — pending alerts kept safely on device")
            DhootaStateRepository.clearAllPeers()
        }

        fun notifyNameChanged(context: Context) {
            if (!DhootaStateRepository.state.value.carryingEnabled) return
            val intent = Intent(context, CarrierForegroundService::class.java).apply {
                action = ACTION_REFRESH_NAME
                putExtra(EXTRA_FROM_VISIBLE_SCREEN, true)
            }
            runCatching { ContextCompat.startForegroundService(context, intent) }
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var connectionsClient: ConnectionsClient
    private lateinit var alarmController: AlarmFeedbackController

    // Endpoint tracking for tie-break and reconnect
    private val discoveredEndpoints = ConcurrentHashMap<String, String>() // endpointId -> advertisedName
    private val pendingInitiations = ConcurrentHashMap<String, String>() // endpointId -> advertisedName
    private val fallbackConnectJobs = ConcurrentHashMap<String, Job>()
    private val reconnectJobs = ConcurrentHashMap<String, Job>()

    private var isAdvertising = false
    private var isDiscovering = false
    private var sosUpdateJob: Job? = null
    private var radioRestartJob: Job? = null
    private var stateObserverJob: Job? = null
    private var retryJob: Job? = null
    private val recentIncomingPayloadIds = java.util.Collections.newSetFromMap(ConcurrentHashMap<Long, Boolean>())

    private val radioStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val readiness = PermissionAndRadioHelper.checkRadioReadiness(context)
            DhootaStateRepository.updateRadioReadiness(readiness)
            val stateSnap = DhootaStateRepository.state.value
            if (!readiness.bluetoothOn && !readiness.wifiOn) {
                DhootaStateRepository.updateNearbyStatus("Bluetooth and Wi-Fi are turned off")
            } else if (stateSnap.carrierServiceRunning || stateSnap.carryingEnabled) {
                scheduleNearbyRestart(delayMs = 1_200L)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        DhootaStateRepository.init(applicationContext)
        connectionsClient = Nearby.getConnectionsClient(this)
        alarmController = AlarmFeedbackController(applicationContext)
        DhootaStateRepository.registerBridge(this)

        val filter = IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(WifiManager.WIFI_STATE_CHANGED_ACTION)
            addAction(LocationManager.PROVIDERS_CHANGED_ACTION)
            addAction(LocationManager.MODE_CHANGED_ACTION)
        }
        ContextCompat.registerReceiver(
            this,
            radioStateReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        stateObserverJob = serviceScope.launch {
            DhootaStateRepository.state.collect { appState ->
                if (appState.carrierServiceRunning || appState.carryingEnabled) {
                    updateForegroundNotification(
                        peerCount = appState.connectedPeers.size,
                        heldAlertCount = appState.heldAlerts.size,
                        statusLine = appState.nearbyStatusText,
                        carryingEnabled = appState.carryingEnabled,
                        sosActive = appState.ownSos?.phase == SosPhase.ACTIVE
                    )
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_CARRYING) {
            stopNearbyAndSelf()
            return START_NOT_STICKY
        }

        if (!PermissionAndRadioHelper.hasNearbyPermissions(this)) {
            DhootaStateRepository.updateCarryingState(
                enabled = false,
                statusText = "Grant Nearby permissions to start carrying"
            )
            stopSelf()
            return START_NOT_STICKY
        }

        // Only add FOREGROUND_SERVICE_TYPE_LOCATION when explicitly started from a visible screen!
        // Sticky/background restarts (intent == null or extra false) always start as connectedDevice only.
        val fromVisibleScreen = intent?.getBooleanExtra(EXTRA_FROM_VISIBLE_SCREEN, false) == true
        val hasLocation = PermissionAndRadioHelper.hasAnyLocationPermission(this)
        val desiredTypes = ForegroundServiceTypeResolver.resolveDesiredTypes(
            fromVisibleScreen = fromVisibleScreen,
            hasLocationPermission = hasLocation
        )

        val currentState = DhootaStateRepository.state.value
        val initialCarryingEnabled = when (intent?.action) {
            ACTION_START_SOS_TRANSPORT -> currentState.carrierOptedIn
            ACTION_REFRESH_NAME -> currentState.carrierOptedIn || currentState.carryingEnabled
            else -> true
        }
        val notification = AlertNotificationHelper.buildCarrierForegroundNotification(
            context = this,
            peerCount = currentState.connectedPeers.size,
            heldAlertCount = currentState.heldAlerts.size,
            statusLine = currentState.nearbyStatusText,
            carryingEnabled = initialCarryingEnabled,
            sosActive = currentState.ownSos?.phase == SosPhase.ACTIVE
        )

        val started = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ForegroundServiceTypeResolver.startForegroundWithFallback(desiredTypes) { fgsType ->
                    startForeground(AlertNotificationHelper.CARRIER_NOTIFICATION_ID, notification, fgsType)
                }
            } else {
                startForeground(AlertNotificationHelper.CARRIER_NOTIFICATION_ID, notification)
            }
            true
        } catch (se: SecurityException) {
            DhootaStateRepository.updateCarryingState(
                enabled = false,
                statusText = "Nearby foreground permission denied"
            )
            false
        } catch (t: Throwable) {
            DhootaStateRepository.updateCarryingState(
                enabled = false,
                statusText = "Unable to run carrier service"
            )
            false
        }

        if (!started) {
            stopSelf()
            return START_NOT_STICKY
        }

        DhootaStateRepository.updateRadioReadiness(PermissionAndRadioHelper.checkRadioReadiness(this))
        DhootaStateRepository.setCarrierServiceRunning(true)
        when (intent?.action) {
            ACTION_START_SOS_TRANSPORT -> {
                DhootaStateRepository.updateCarryingState(
                    enabled = DhootaStateRepository.state.value.carrierOptedIn
                )
            }
            ACTION_REFRESH_NAME -> {
                DhootaStateRepository.updateCarryingState(
                    enabled = DhootaStateRepository.state.value.carrierOptedIn || DhootaStateRepository.state.value.carryingEnabled
                )
            }
            else -> {
                DhootaStateRepository.setCarrierOptedIn(true)
                DhootaStateRepository.updateCarryingState(enabled = true)
            }
        }

        val updatedState = DhootaStateRepository.state.value
        updateForegroundNotification(
            peerCount = updatedState.connectedPeers.size,
            heldAlertCount = updatedState.heldAlerts.size,
            statusLine = updatedState.nearbyStatusText,
            carryingEnabled = updatedState.carryingEnabled,
            sosActive = updatedState.ownSos?.phase == SosPhase.ACTIVE
        )

        if (intent?.action == ACTION_REFRESH_NAME) {
            restartAdvertisingOnly()
        } else {
            startAdvertisingAndDiscovery()
        }

        if (DhootaStateRepository.state.value.ownSos?.phase == SosPhase.ACTIVE) {
            startVictimLocationUpdateLoop()
        }

        return START_STICKY
    }

    override fun onDestroy() {
        sosUpdateJob?.cancel()
        radioRestartJob?.cancel()
        stateObserverJob?.cancel()
        retryJob?.cancel()
        clearEndpointTrackingAndJobs(clearPayloadDedupe = true)
        runCatching { unregisterReceiver(radioStateReceiver) }
        runCatching { connectionsClient.stopAdvertising() }
        runCatching { connectionsClient.stopDiscovery() }
        runCatching { connectionsClient.stopAllEndpoints() }
        alarmController.stopAll()
        DhootaStateRepository.registerBridge(null)
        DhootaStateRepository.clearAllPeers()
        DhootaStateRepository.setCarrierServiceRunning(false)
        DhootaStateRepository.updateCarryingState(enabled = false, statusText = "Carrier paused — pending alerts kept safely on device")
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // --- DhootaTransportBridge ---

    override fun sendToNode(
        attemptKey: TransferMessageKey,
        targetNodeId: String,
        message: DhootaMessage
    ) {
        val endpointId = DhootaStateRepository.getEndpointIdForNode(targetNodeId)
        if (endpointId == null) {
            DhootaStateRepository.onMissingEndpointMapping(attemptKey)
            scheduleRetryCheckIfNeeded()
            return
        }

        val bytes = DhootaProtocol.encode(message)
        val payload = Payload.fromBytes(bytes)
        val payloadId = payload.id

        // Bind payloadId BEFORE invoking sendPayload() so early PayloadTransferUpdate callbacks
        // cannot race ahead of addOnSuccessListener().
        DhootaStateRepository.onOutgoingPayloadBound(attemptKey, payloadId, endpointId)

        try {
            connectionsClient.sendPayload(endpointId, payload)
                .addOnSuccessListener {
                    // Task success means Nearby accepted the request — NOT transfer completion.
                    DhootaStateRepository.onSendPayloadAccepted(attemptKey, payloadId, endpointId)
                }
                .addOnFailureListener { err ->
                    val code = extractStatusCode(err)
                    val reason = if (code != null) {
                        "SEND_PAYLOAD_API_ERROR_$code"
                    } else {
                        "SEND_PAYLOAD_FAILED_${err.javaClass.simpleName}"
                    }
                    DhootaStateRepository.onSendPayloadTaskFailed(attemptKey, reason)
                    updateStatusFromException("Send failed", err)
                    scheduleRetryCheckIfNeeded()
                }
        } catch (t: Throwable) {
            DhootaStateRepository.onSendPayloadTaskFailed(
                attemptKey = attemptKey,
                reason = "SEND_PAYLOAD_THROWABLE_${t.javaClass.simpleName}"
            )
            scheduleRetryCheckIfNeeded()
        }
    }

    override fun onIncomingAlert(alert: HeldAlert) {
        // Start alarm & vibration from the service so it rings even if only heads-up shows
        alarmController.startForAlert(alert.sosId)
        AlertNotificationHelper.postIncomingSosNotification(applicationContext, alert)
    }

    override fun stopAlarmAndCancelNotification(sosId: String) {
        alarmController.stopForAlert(sosId)
        AlertNotificationHelper.cancelSosNotification(applicationContext, sosId)
    }

    override fun onVictimSosActivated() {
        startVictimLocationUpdateLoop()
    }

    override fun onVictimSosCancelled() {
        sosUpdateJob?.cancel()
        sosUpdateJob = null
        // Stop any ringing alarm if none remain
        if (DhootaStateRepository.state.value.heldAlerts.none { !it.dismissedByCarrier && !it.carrierResponded }) {
            alarmController.stopAll()
        }
    }

    override fun acceptPendingConnection(endpointId: String) {
        runCatching {
            connectionsClient.acceptConnection(endpointId, payloadCallback)
                .addOnFailureListener { err ->
                    updateStatusFromException("Accept failed", err)
                }
        }
    }

    override fun rejectPendingConnection(endpointId: String) {
        pendingInitiations.remove(endpointId)
        runCatching { connectionsClient.rejectConnection(endpointId) }
        updateActiveRadioStatusText()
    }

    override fun disconnectEndpoint(endpointId: String) {
        pendingInitiations.remove(endpointId)
        runCatching { connectionsClient.disconnectFromEndpoint(endpointId) }
    }

    override fun sendRawHandshake(endpointId: String, message: DhootaMessage) {
        val bytes = DhootaProtocol.encode(message)
        if (bytes.size > MAX_WIRE_MESSAGE_BYTES) return
        val payload = Payload.fromBytes(bytes)
        runCatching { connectionsClient.sendPayload(endpointId, payload) }
    }

    // --- Nearby Connections (Strategy.P2P_CLUSTER) ---

    private fun startAdvertisingAndDiscovery() {
        val readiness = PermissionAndRadioHelper.checkRadioReadiness(this)
        DhootaStateRepository.updateRadioReadiness(readiness)
        if (!readiness.hasNearbyPermissions) {
            DhootaStateRepository.updateNearbyStatus("Grant Nearby permissions to scan")
            return
        }
        if (!readiness.bluetoothOn && !readiness.wifiOn) {
            DhootaStateRepository.updateNearbyStatus("Turn on Bluetooth and Wi-Fi to connect")
            return
        }
        startAdvertising()
        startDiscovery()
    }

    private fun restartAdvertisingOnly() {
        runCatching { connectionsClient.stopAdvertising() }
        isAdvertising = false
        startAdvertising()
    }

    private fun startAdvertising() {
        if (isAdvertising) return
        val state = DhootaStateRepository.state.value
        // M3 Section J: Advertise ONLY static prefix + opaque cryptographic nodeId (zero PII)
        val advertisedName = DhootaProtocol.formatPrivacySafeAdvertisedName(state.localNodeId)
        val options = AdvertisingOptions.Builder()
            .setStrategy(Strategy.P2P_CLUSTER)
            .build()

        runCatching {
            connectionsClient.startAdvertising(
                advertisedName,
                DHOOTA_SERVICE_ID,
                connectionLifecycleCallback,
                options
            ).addOnSuccessListener {
                isAdvertising = true
                updateActiveRadioStatusText()
            }.addOnFailureListener { err ->
                val code = extractStatusCode(err)
                if (code == ConnectionsStatusCodes.STATUS_ALREADY_ADVERTISING) {
                    isAdvertising = true
                    updateActiveRadioStatusText()
                } else {
                    isAdvertising = false
                    updateStatusFromException("Advertising failed", err)
                }
            }
        }
    }

    private fun startDiscovery() {
        if (isDiscovering) return
        val options = DiscoveryOptions.Builder()
            .setStrategy(Strategy.P2P_CLUSTER)
            .build()

        runCatching {
            connectionsClient.startDiscovery(
                DHOOTA_SERVICE_ID,
                endpointDiscoveryCallback,
                options
            ).addOnSuccessListener {
                isDiscovering = true
                updateActiveRadioStatusText()
            }.addOnFailureListener { err ->
                val code = extractStatusCode(err)
                if (code == ConnectionsStatusCodes.STATUS_ALREADY_DISCOVERING) {
                    isDiscovering = true
                    updateActiveRadioStatusText()
                } else {
                    isDiscovering = false
                    updateStatusFromException("Scanning failed", err)
                }
            }
        }
    }

    private val endpointDiscoveryCallback = object : EndpointDiscoveryCallback() {
        override fun onEndpointFound(endpointId: String, info: DiscoveredEndpointInfo) {
            if (info.serviceId != DHOOTA_SERVICE_ID) return
            if (discoveredEndpoints.size >= MAX_TRACKED_ENDPOINTS && !discoveredEndpoints.containsKey(endpointId)) {
                discoveredEndpoints.keys.firstOrNull()?.let { staleId ->
                    discoveredEndpoints.remove(staleId)
                    fallbackConnectJobs.remove(staleId)?.cancel()
                }
            }
            discoveredEndpoints[endpointId] = info.endpointName
            val parsed = DhootaProtocol.parseAdvertisedName(info.endpointName)
            val localNodeId = DhootaStateRepository.state.value.localNodeId
            if (parsed.nodeId == localNodeId) return
            if (DhootaStateRepository.getPeerByEndpoint(endpointId) != null) return

            // Deterministic tie-break: smaller nodeId initiates immediately; larger waits ~3s
            if (DhootaProtocol.shouldInitiateImmediately(localNodeId, parsed.nodeId)) {
                fallbackConnectJobs.remove(endpointId)?.cancel()
                requestPeerConnection(endpointId, info.endpointName)
            } else {
                fallbackConnectJobs.remove(endpointId)?.cancel()
                fallbackConnectJobs[endpointId] = serviceScope.launch {
                    delay(3_000L)
                    if (DhootaStateRepository.getPeerByEndpoint(endpointId) == null &&
                        !pendingInitiations.containsKey(endpointId) &&
                        discoveredEndpoints.containsKey(endpointId)
                    ) {
                        requestPeerConnection(endpointId, info.endpointName)
                    }
                }
            }
        }

        override fun onEndpointLost(endpointId: String) {
            discoveredEndpoints.remove(endpointId)
            fallbackConnectJobs.remove(endpointId)?.cancel()
        }
    }

    private fun requestPeerConnection(endpointId: String, remoteAdvertisedName: String) {
        val state = DhootaStateRepository.state.value
        // M3 Section J: Privacy-safe advertisement identifier without user display name or PII
        val myAdvertisedName = DhootaProtocol.formatPrivacySafeAdvertisedName(state.localNodeId)
        pendingInitiations[endpointId] = remoteAdvertisedName
        runCatching {
            connectionsClient.requestConnection(
                myAdvertisedName,
                endpointId,
                connectionLifecycleCallback
            ).addOnFailureListener { err ->
                pendingInitiations.remove(endpointId)
                val code = extractStatusCode(err)
                if (code == ConnectionsStatusCodes.STATUS_ALREADY_CONNECTED_TO_ENDPOINT) {
                    handlePeerConnectedSuccess(endpointId, remoteAdvertisedName)
                } else {
                    updateStatusFromException("Connect retry", err)
                    scheduleReconnect(endpointId, remoteAdvertisedName)
                }
            }
        }
    }

    private val connectionLifecycleCallback = object : ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(endpointId: String, connectionInfo: ConnectionInfo) {
            fallbackConnectJobs.remove(endpointId)?.cancel()
            reconnectJobs.remove(endpointId)?.cancel()
            pendingInitiations[endpointId] = connectionInfo.endpointName
            discoveredEndpoints[endpointId] = connectionInfo.endpointName

            val authDigits = resolveAuthenticationDigits(connectionInfo)

            // M3 Section D: NEVER blindly auto-accept unknown devices!
            serviceScope.launch {
                when (
                    val decision = DhootaStateRepository.evaluateConnectionInitiated(
                        endpointId = endpointId,
                        rawAdvertisedName = connectionInfo.endpointName,
                        authenticationDigits = authDigits,
                        isIncomingConnection = connectionInfo.isIncomingConnection
                    )
                ) {
                    is ConnectionDecision.AutoAcceptTrusted -> {
                        acceptPendingConnection(endpointId)
                    }
                    is ConnectionDecision.RequireUserVerification -> {
                        DhootaStateRepository.updateNearbyStatus(
                            "Verify nearby device code ${decision.pending.authenticationDigits}"
                        )
                    }
                    is ConnectionDecision.RejectPeer -> {
                        rejectPendingConnection(endpointId)
                        DhootaStateRepository.updateNearbyStatus("Connection rejected: ${decision.reason}")
                    }
                }
            }
        }

        override fun onConnectionResult(endpointId: String, result: ConnectionResolution) {
            val statusCode = result.status.statusCode
            val remoteRawName = pendingInitiations.remove(endpointId)
                ?: discoveredEndpoints[endpointId]
                ?: "Nearby Phone"

            if (statusCode == ConnectionsStatusCodes.STATUS_OK ||
                statusCode == ConnectionsStatusCodes.STATUS_ALREADY_CONNECTED_TO_ENDPOINT
            ) {
                handlePeerConnectedSuccess(endpointId, remoteRawName)
            } else {
                DhootaStateRepository.clearPendingVerificationForEndpoint(endpointId)
                DhootaStateRepository.updateNearbyStatus(NearbyStatusFormatter.formatStatusCode(statusCode))
                scheduleReconnect(endpointId, remoteRawName)
            }
        }

        override fun onDisconnected(endpointId: String) {
            val previousPeer = DhootaStateRepository.getPeerByEndpoint(endpointId)
            DhootaStateRepository.onPeerDisconnected(endpointId)
            updateActiveRadioStatusText()
            val rawName = discoveredEndpoints[endpointId] ?: previousPeer?.let {
                DhootaProtocol.formatPrivacySafeAdvertisedName(it.nodeId)
            }
            if (rawName != null && DhootaStateRepository.state.value.carryingEnabled) {
                scheduleReconnect(endpointId, rawName)
            }
        }
    }

    private fun handlePeerConnectedSuccess(endpointId: String, rawAdvertisedName: String) {
        fallbackConnectJobs.remove(endpointId)?.cancel()
        reconnectJobs.remove(endpointId)?.cancel()
        val parsed = DhootaProtocol.parseAdvertisedName(rawAdvertisedName)
        // Send signed IDENTITY_HANDSHAKE immediately so peer can verify key ownership & continuity
        DhootaStateRepository.createOutboundIdentityHandshake()?.let { handshake ->
            sendRawHandshake(endpointId, handshake)
        }
        DhootaStateRepository.onPeerConnected(
            endpointId = endpointId,
            nodeId = parsed.nodeId,
            displayName = parsed.displayName
        )
        updateActiveRadioStatusText()
    }

    private val payloadCallback = object : PayloadCallback() {
        override fun onPayloadReceived(endpointId: String, payload: Payload) {
            if (payload.type != Payload.Type.BYTES) return
            // Guard against duplicate application delivery of the same incoming Nearby payload ID
            if (!recentIncomingPayloadIds.add(payload.id)) return
            if (recentIncomingPayloadIds.size > 512) {
                recentIncomingPayloadIds.clear()
                recentIncomingPayloadIds.add(payload.id)
            }
            val bytes = payload.asBytes() ?: return
            // M3 Section I: Strict payload size bound BEFORE decoding or state mutation
            if (bytes.isEmpty() || bytes.size > MAX_WIRE_MESSAGE_BYTES) return
            val message = DhootaProtocol.decode(bytes) ?: return
            DhootaStateRepository.onIncomingMessage(endpointId, message)
        }

        override fun onPayloadTransferUpdate(endpointId: String, update: PayloadTransferUpdate) {
            // Incoming BYTES payloads also emit transfer updates; ignore them so they never
            // cause duplicate application processing or touch outgoing transfer state.
            if (recentIncomingPayloadIds.contains(update.payloadId)) return

            val mappedStatus = when (update.status) {
                PayloadTransferUpdate.Status.IN_PROGRESS -> NearbyTransferStatus.IN_PROGRESS
                PayloadTransferUpdate.Status.SUCCESS -> NearbyTransferStatus.SUCCESS
                PayloadTransferUpdate.Status.FAILURE -> NearbyTransferStatus.FAILURE
                PayloadTransferUpdate.Status.CANCELED -> NearbyTransferStatus.CANCELED
                else -> return
            }

            DhootaStateRepository.onPayloadTransferUpdate(update.payloadId, mappedStatus)
            if (mappedStatus == NearbyTransferStatus.FAILURE ||
                mappedStatus == NearbyTransferStatus.CANCELED ||
                mappedStatus == NearbyTransferStatus.SUCCESS
            ) {
                scheduleRetryCheckIfNeeded()
            }
        }
    }

    private fun scheduleRetryCheckIfNeeded() {
        if (retryJob?.isActive == true) return
        retryJob = serviceScope.launch {
            var checks = 0
            while (isActive && checks < TransportRetryPolicy.MAX_AUTO_RETRIES_PER_CONNECTION + 4) {
                delay(TransportRetryPolicy.BASE_RETRY_DELAY_MS)
                if (!DhootaStateRepository.state.value.carryingEnabled) break
                DhootaStateRepository.processDueRetries()
                if (!DhootaStateRepository.hasRetryEligibleForConnectedPeers()) break
                checks++
            }
        }
    }

    private fun scheduleReconnect(endpointId: String, rawAdvertisedName: String) {
        reconnectJobs.remove(endpointId)?.cancel()
        reconnectJobs[endpointId] = serviceScope.launch {
            delay(3_500L)
            if (!isActive || !DhootaStateRepository.state.value.carryingEnabled) return@launch
            if (DhootaStateRepository.getPeerByEndpoint(endpointId) != null) return@launch
            if (discoveredEndpoints.containsKey(endpointId)) {
                val parsed = DhootaProtocol.parseAdvertisedName(rawAdvertisedName)
                val localId = DhootaStateRepository.state.value.localNodeId
                if (DhootaProtocol.shouldInitiateImmediately(localId, parsed.nodeId)) {
                    requestPeerConnection(endpointId, rawAdvertisedName)
                } else {
                    delay(3_000L)
                    if (DhootaStateRepository.getPeerByEndpoint(endpointId) == null &&
                        discoveredEndpoints.containsKey(endpointId)
                    ) {
                        requestPeerConnection(endpointId, rawAdvertisedName)
                    }
                }
            } else {
                scheduleNearbyRestart(delayMs = 1_000L)
            }
        }
    }

    private fun scheduleNearbyRestart(delayMs: Long) {
        radioRestartJob?.cancel()
        radioRestartJob = serviceScope.launch {
            delay(delayMs)
            if (!isActive || !DhootaStateRepository.state.value.carryingEnabled) return@launch
            fallbackConnectJobs.values.forEach { it.cancel() }
            fallbackConnectJobs.clear()
            discoveredEndpoints.clear()
            pendingInitiations.clear()
            runCatching { connectionsClient.stopAdvertising() }
            runCatching { connectionsClient.stopDiscovery() }
            isAdvertising = false
            isDiscovering = false
            startAdvertisingAndDiscovery()
        }
    }

    private fun startVictimLocationUpdateLoop() {
        if (sosUpdateJob?.isActive == true) return
        sosUpdateJob = serviceScope.launch {
            while (isActive) {
                delay(15_000L)
                val own = DhootaStateRepository.state.value.ownSos
                if (own == null || own.phase != SosPhase.ACTIVE) break
                val fix = DeviceLocationProvider.requestBestFixForSos(applicationContext, timeoutMs = 4_000L)
                if (fix != null) {
                    DhootaStateRepository.broadcastOwnSosLocationUpdate(fix)
                }
            }
        }
    }

    private fun clearEndpointTrackingAndJobs(clearPayloadDedupe: Boolean) {
        fallbackConnectJobs.values.forEach { it.cancel() }
        fallbackConnectJobs.clear()
        reconnectJobs.values.forEach { it.cancel() }
        reconnectJobs.clear()
        discoveredEndpoints.clear()
        pendingInitiations.clear()
        if (clearPayloadDedupe) {
            recentIncomingPayloadIds.clear()
        }
    }

    private fun stopNearbyAndSelf() {
        sosUpdateJob?.cancel()
        radioRestartJob?.cancel()
        retryJob?.cancel()
        clearEndpointTrackingAndJobs(clearPayloadDedupe = true)
        runCatching { connectionsClient.stopAdvertising() }
        runCatching { connectionsClient.stopDiscovery() }
        runCatching { connectionsClient.stopAllEndpoints() }
        isAdvertising = false
        isDiscovering = false
        alarmController.stopAll()
        DhootaStateRepository.clearAllPeers()
        DhootaStateRepository.setCarrierServiceRunning(false)
        DhootaStateRepository.updateCarryingState(enabled = false, statusText = "Carrier paused — pending alerts kept safely on device")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun updateActiveRadioStatusText() {
        val peerCount = DhootaStateRepository.state.value.connectedPeers.size
        val text = when {
            peerCount > 0 -> if (peerCount == 1) "Connected to 1 nearby phone" else "Connected to $peerCount nearby phones"
            isAdvertising && isDiscovering -> "Advertising and scanning for nearby phones"
            isAdvertising -> "Advertising to nearby phones"
            isDiscovering -> "Scanning for nearby phones"
            else -> "Starting Nearby radio…"
        }
        DhootaStateRepository.updateNearbyStatus(text)
    }

    private fun extractStatusCode(err: Exception): Int? =
        (err as? ApiException)?.statusCode

    private fun updateStatusFromException(prefix: String, err: Exception) {
        val code = extractStatusCode(err)
        val msg = if (code != null) {
            NearbyStatusFormatter.formatStatusCode(code)
        } else {
            "$prefix: ${err.localizedMessage ?: "check Bluetooth and Wi-Fi"}"
        }
        DhootaStateRepository.updateNearbyStatus(msg)
    }

    @Suppress("DEPRECATION")
    private fun resolveAuthenticationDigits(connectionInfo: ConnectionInfo): String =
        connectionInfo.authenticationDigits
            .takeIf { it.isNotBlank() }
            ?: connectionInfo.authenticationToken

    private fun updateForegroundNotification(
        peerCount: Int,
        heldAlertCount: Int,
        statusLine: String,
        carryingEnabled: Boolean = DhootaStateRepository.state.value.carryingEnabled,
        sosActive: Boolean = DhootaStateRepository.state.value.ownSos?.phase == SosPhase.ACTIVE
    ) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager ?: return
        val notif = AlertNotificationHelper.buildCarrierForegroundNotification(
            context = this,
            peerCount = peerCount,
            heldAlertCount = heldAlertCount,
            statusLine = statusLine,
            carryingEnabled = carryingEnabled,
            sosActive = sosActive
        )
        runCatching { nm.notify(AlertNotificationHelper.CARRIER_NOTIFICATION_ID, notif) }
    }
}
