package com.example

import com.example.core.DhootaMessage
import com.example.core.DhootaStateRepository
import com.example.core.DhootaTransportBridge
import com.example.core.HeldAlert
import com.example.core.LocationFix
import com.example.core.MeshRouter
import com.example.core.MeshRoutingState
import com.example.core.MessageType
import com.example.core.NearbyTransferStatus
import com.example.core.RouterAction
import com.example.core.TransferMessageKey
import com.example.core.TransferState
import com.example.core.TransportDiagnosticEvent
import com.example.core.TransportDiagnosticLogger
import com.example.core.TransportRetryPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Milestone 1 Transport Reliability, Delivery Accounting, and Retry Eligibility test suite.
 * Covers all 14 required M1 behaviours using pure state transitions and a fake transport bridge
 * (no Nearby radio or Android emulator required).
 */
class DhootaM1TransportReliabilityTest {

    private class CapturingLogger : TransportDiagnosticLogger {
        val events = mutableListOf<TransportDiagnosticEvent>()
        override fun log(event: TransportDiagnosticEvent) {
            events += event
        }
    }

    private class FakeTransportBridge : DhootaTransportBridge {
        val sent = mutableListOf<Triple<TransferMessageKey, String, DhootaMessage>>()
        var autoMissingEndpoint = false

        override fun sendToNode(attemptKey: TransferMessageKey, targetNodeId: String, message: DhootaMessage) {
            sent += Triple(attemptKey, targetNodeId, message)
            if (autoMissingEndpoint) {
                DhootaStateRepository.onMissingEndpointMapping(attemptKey)
            }
        }

        override fun onIncomingAlert(alert: HeldAlert) = Unit
        override fun stopAlarmAndCancelNotification(sosId: String) = Unit
        override fun onVictimSosActivated() = Unit
        override fun onVictimSosCancelled() = Unit
    }

    @After
    fun tearDown() {
        DhootaStateRepository.resetForTest()
    }

    @Test
    fun t01_and_t02_creatingSendAction_entersPendingAndDoesNotMarkTargetTransferred() {
        val relay = MeshRoutingState(localNodeId = "rel00002", localDisplayName = "Relay")
        val incomingSos = DhootaMessage(
            type = MessageType.SOS,
            sosId = "sos_m1_01",
            senderId = "vic00001",
            name = "Asha",
            lat = 12.9716,
            lon = 77.5946,
            accM = 8f,
            fixTimeMs = 1_000L,
            live = true,
            sentMs = 1_500L,
            hops = 0
        )

        val result = MeshRouter.onIncomingMessage(
            state = relay,
            fromNodeId = "vic00001",
            message = incomingSos,
            connectedNodeIds = setOf("vic00001", "car00003"),
            nowMs = 2_000L
        )

        val relayAction = result.actions.filterIsInstance<RouterAction.SendToNode>()
            .single { it.targetNodeId == "car00003" && it.message.type == MessageType.SOS }

        // Requirement 1: creating send action MUST NOT mark target as forwarded/transferred
        assertFalse(result.state.hasCompletedForward("sos_m1_01", "car00003"))
        // Requirement 2: transfer attempt enters PENDING state
        assertEquals(TransferState.PENDING, result.state.transferStateOf(relayAction.attemptKey))
        assertTrue(result.state.hasInFlightSosForward("sos_m1_01", "car00003"))
        assertTrue(result.diagnosticEvents.any { it.event == "ATTEMPT_CREATED" && it.targetNodeId == "car00003" })
    }

    @Test
    fun t03_sendPayloadTaskSuccessAlone_movesToInProgressNotCompleted() {
        val victim = MeshRoutingState(localNodeId = "vic00001", localDisplayName = "Asha")
        val started = MeshRouter.startOwnSosBroadcast(
            state = victim,
            sosId = "sos_m1_03",
            fix = LocationFix(12.97, 77.59, 9f, 1_000L, true),
            connectedNodeIds = setOf("car00002"),
            nowMs = 2_000L
        )
        val send = started.actions.single() as RouterAction.SendToNode

        val bound = MeshRouter.onTargetPayloadBound(started.state, send.attemptKey, 1001L, "ep_1", 2_010L)
        val accepted = MeshRouter.onSendPayloadAccepted(bound.state, send.attemptKey, 1001L, "ep_1", 2_020L)

        // Requirement 3: sendPayload() success means Nearby accepted the request — NOT transfer completed
        assertEquals(TransferState.TRANSPORT_IN_PROGRESS, accepted.state.transferStateOf(send.attemptKey))
        val acceptedOwn = accepted.state.ownSos!!
        assertTrue(acceptedOwn.transportCompletedNodeIds.isEmpty())
        assertEquals(setOf("car00002"), acceptedOwn.pendingNodeIds)
        assertTrue(accepted.diagnosticEvents.any { it.event == "SEND_PAYLOAD_ACCEPTED" })
    }

    @Test
    fun t04_and_t11_genuineTransportSuccess_marksCompletedWithoutFalseDurableCustodyOrReceipt() {
        val victim = MeshRoutingState(localNodeId = "vic00001", localDisplayName = "Asha")
        val started = MeshRouter.startOwnSosBroadcast(
            state = victim,
            sosId = "sos_m1_04",
            fix = LocationFix(12.97, 77.59, 9f, 1_000L, true),
            connectedNodeIds = setOf("car00002"),
            nowMs = 2_000L
        )
        val send = started.actions.single() as RouterAction.SendToNode
        val bound = MeshRouter.onTargetPayloadBound(started.state, send.attemptKey, 1002L, "ep_1", 2_010L)
        val accepted = MeshRouter.onSendPayloadAccepted(bound.state, send.attemptKey, 1002L, "ep_1", 2_020L)

        // Requirement 4: genuine PayloadTransferUpdate.Status.SUCCESS marks TRANSPORT_COMPLETED
        val completed = MeshRouter.onPayloadTransferUpdate(
            state = accepted.state,
            payloadId = 1002L,
            status = NearbyTransferStatus.SUCCESS,
            nowMs = 2_500L
        )
        val completedOwn = completed.state.ownSos!!
        assertEquals(TransferState.TRANSPORT_COMPLETED, completed.state.transferStateOf(send.attemptKey))
        assertEquals(setOf("car00002"), completedOwn.transportCompletedNodeIds)
        assertTrue(completedOwn.pendingNodeIds.isEmpty())
        assertTrue(completed.diagnosticEvents.any { it.event == "PAYLOAD_TRANSFER_COMPLETED" })

        // Requirement 11: transport completion MUST NOT fabricate receipt, going, or durable custody
        assertTrue(completedOwn.receiptSenderIds.isEmpty())
        assertTrue(completedOwn.goingHelpers.isEmpty())
    }

    @Test
    fun t05_transportFailure_releasesPendingAndMarksRetryEligible() {
        val relay = MeshRoutingState(localNodeId = "rel00002", localDisplayName = "Relay")
        val sos = DhootaMessage(
            type = MessageType.SOS,
            sosId = "sos_m1_05",
            senderId = "vic00001",
            name = "Asha",
            sentMs = 1_000L,
            hops = 0
        )
        val admitted = MeshRouter.onIncomingMessage(relay, "vic00001", sos, setOf("vic00001", "car00003"), 1_100L)
        val relaySend = admitted.actions.filterIsInstance<RouterAction.SendToNode>()
            .single { it.targetNodeId == "car00003" }

        val bound = MeshRouter.onTargetPayloadBound(admitted.state, relaySend.attemptKey, 2001L, "ep_c3", 1_110L)
        val accepted = MeshRouter.onSendPayloadAccepted(bound.state, relaySend.attemptKey, 2001L, "ep_c3", 1_120L)
        val failed = MeshRouter.onPayloadTransferUpdate(accepted.state, 2001L, NearbyTransferStatus.FAILURE, 1_500L)

        // Requirement 5: FAILURE -> RETRY_ELIGIBLE, pending released, NOT marked forwarded
        assertEquals(TransferState.RETRY_ELIGIBLE, failed.state.transferStateOf(relaySend.attemptKey))
        assertFalse(failed.state.hasInFlightSosForward("sos_m1_05", "car00003"))
        assertFalse(failed.state.hasCompletedForward("sos_m1_05", "car00003"))
        assertTrue(failed.diagnosticEvents.any { it.event == "PAYLOAD_TRANSFER_FAILED" })
        assertTrue(failed.diagnosticEvents.any { it.event == "RETRY_ELIGIBILITY_RESTORED" })
    }

    @Test
    fun t06_transportCanceled_releasesPendingAndMarksRetryEligible() {
        val victim = MeshRoutingState(localNodeId = "vic00001", localDisplayName = "Asha")
        val started = MeshRouter.startOwnSosBroadcast(victim, "sos_m1_06", null, setOf("car00002"), 1_000L)
        val send = started.actions.single() as RouterAction.SendToNode

        val bound = MeshRouter.onTargetPayloadBound(started.state, send.attemptKey, 2002L, "ep_c2", 1_010L)
        val canceled = MeshRouter.onPayloadTransferUpdate(bound.state, 2002L, NearbyTransferStatus.CANCELED, 1_300L)

        // Requirement 6: CANCELED -> RETRY_ELIGIBLE
        val canceledOwn = canceled.state.ownSos!!
        assertEquals(TransferState.RETRY_ELIGIBLE, canceled.state.transferStateOf(send.attemptKey))
        assertTrue(canceledOwn.pendingNodeIds.isEmpty())
        assertTrue(canceledOwn.transportCompletedNodeIds.isEmpty())
        assertEquals(setOf("car00002"), canceledOwn.retryEligibleNodeIds)
        assertTrue(canceledOwn.transferFailedWillRetry)
    }

    @Test
    fun t07_missingEndpointMapping_recordsExplicitFailureAndAllowsLaterRetry() {
        val logger = CapturingLogger()
        val bridge = FakeTransportBridge().apply { autoMissingEndpoint = true }
        DhootaStateRepository.resetForTest(
            userName = "Asha",
            setupCompleted = true,
            localNodeId = "vic00001",
            logger = logger
        )
        DhootaStateRepository.registerBridge(bridge)

        DhootaStateRepository.onPeerConnected("ep_stale", "car00002", "Rohan", 1_000L)
        // Activate SOS -> bridge simulates missing endpoint mapping (does NOT silently discard)
        DhootaStateRepository.activateAndBroadcastOwnSos(null, 2_000L)

        assertEquals(1, bridge.sent.size)
        val firstKey = bridge.sent.first().first
        assertEquals(TransferState.RETRY_ELIGIBLE, DhootaStateRepository.getTransferState(firstKey))
        assertEquals(
            "MISSING_ENDPOINT_MAPPING",
            DhootaStateRepository.getTransferAttempt(firstKey)?.lastFailureReason
        )
        assertTrue(logger.events.any { it.event == "MISSING_ENDPOINT_MAPPING" })
        assertTrue(logger.events.any { it.event == "RETRY_ELIGIBILITY_RESTORED" })

        // Now valid connection becomes available -> retry fires automatically on reconnect!
        bridge.autoMissingEndpoint = false
        bridge.sent.clear()
        DhootaStateRepository.onPeerConnected("ep_valid_2", "car00002", "Rohan", 4_000L)
        assertEquals(1, bridge.sent.size)
        assertEquals(TransferState.PENDING, DhootaStateRepository.getTransferState(firstKey))
        assertEquals(2, DhootaStateRepository.getTransferAttempt(firstKey)?.attemptNumber)
    }

    @Test
    fun t08_disconnectMidTransferAndReconnect_allowsRetryAndCompletesOnSecondAttempt() {
        val logger = CapturingLogger()
        val bridge = FakeTransportBridge()
        DhootaStateRepository.resetForTest(
            userName = "RelayNode",
            setupCompleted = true,
            localNodeId = "rel00002",
            logger = logger
        )
        DhootaStateRepository.registerBridge(bridge)

        DhootaStateRepository.onPeerConnected("ep_v1", "vic00001", "Asha", 1_000L)
        DhootaStateRepository.onPeerConnected("ep_c1", "car00003", "Priya", 1_000L)

        // Receive SOS -> starts relay attempt #1 to car00003
        DhootaStateRepository.onIncomingMessage(
            fromEndpointId = "ep_v1",
            message = DhootaMessage(
                type = MessageType.SOS,
                sosId = "sos_m1_08",
                senderId = "vic00001",
                name = "Asha",
                sentMs = 1_500L,
                hops = 0
            ),
            nowMs = 1_600L
        )
        val attempt1 = bridge.sent.single { it.second == "car00003" && it.third.type == MessageType.SOS }
        DhootaStateRepository.onOutgoingPayloadBound(attempt1.first, 3001L, "ep_c1", 1_610L)
        DhootaStateRepository.onSendPayloadAccepted(attempt1.first, 3001L, "ep_c1", 1_620L)
        assertEquals(TransferState.TRANSPORT_IN_PROGRESS, DhootaStateRepository.getTransferState(attempt1.first))

        // car00003 disconnects MID-TRANSFER -> attempt released to RETRY_ELIGIBLE
        DhootaStateRepository.onPeerDisconnected("ep_c1", 1_800L)
        assertEquals(TransferState.RETRY_ELIGIBLE, DhootaStateRepository.getTransferState(attempt1.first))
        assertTrue(logger.events.any { it.event == "PEER_DISCONNECTED_DURING_TRANSFER" })

        // car00003 reconnects on a NEW Nearby endpointId -> attempt #2 submitted and succeeds!
        bridge.sent.clear()
        DhootaStateRepository.onPeerConnected("ep_c2_new", "car00003", "Priya", 5_000L)
        val attempt2 = bridge.sent.singleOrNull { it.second == "car00003" && it.third.type == MessageType.SOS }
        assertNotNull(attempt2)
        assertEquals(2, DhootaStateRepository.getTransferAttempt(attempt2!!.first)?.attemptNumber)

        DhootaStateRepository.onOutgoingPayloadBound(attempt2.first, 3002L, "ep_c2_new", 5_010L)
        DhootaStateRepository.onPayloadTransferUpdate(3002L, NearbyTransferStatus.SUCCESS, 5_100L)
        assertEquals(TransferState.TRANSPORT_COMPLETED, DhootaStateRepository.getTransferState(attempt2.first))

        // Reconnecting a third time after genuine completion does NOT resend!
        bridge.sent.clear()
        DhootaStateRepository.onPeerDisconnected("ep_c2_new", 6_000L)
        DhootaStateRepository.onPeerConnected("ep_c3_new", "car00003", "Priya", 7_000L)
        assertTrue(bridge.sent.none { it.second == "car00003" && it.third.type == MessageType.SOS })
    }

    @Test
    fun t09_duplicateConnectionEvent_doesNotSubmitDuplicateInFlightPayload() {
        val logger = CapturingLogger()
        val bridge = FakeTransportBridge()
        DhootaStateRepository.resetForTest(
            userName = "Asha",
            setupCompleted = true,
            localNodeId = "vic00001",
            logger = logger
        )
        DhootaStateRepository.registerBridge(bridge)

        DhootaStateRepository.activateAndBroadcastOwnSos(null, 1_000L)

        // First connection initiates PENDING SOS transfer
        DhootaStateRepository.onPeerConnected("ep_1", "car00002", "Rohan", 2_000L)
        assertEquals(1, bridge.sent.size)
        val key = bridge.sent.first().first
        assertEquals(TransferState.PENDING, DhootaStateRepository.getTransferState(key))

        // Duplicate connection callback while PENDING -> suppressed!
        DhootaStateRepository.onPeerConnected("ep_1", "car00002", "Rohan", 2_050L)
        assertEquals(1, bridge.sent.size)
        assertTrue(logger.events.any { it.event == "DUPLICATE_ATTEMPT_SUPPRESSED" })

        // Move to TRANSPORT_IN_PROGRESS -> duplicate connection callback STILL suppressed!
        DhootaStateRepository.onOutgoingPayloadBound(key, 4001L, "ep_1", 2_060L)
        DhootaStateRepository.onSendPayloadAccepted(key, 4001L, "ep_1", 2_070L)
        DhootaStateRepository.onPeerConnected("ep_1_dup", "car00002", "Rohan", 2_100L)
        assertEquals(1, bridge.sent.size)
    }

    @Test
    fun t10_updateForExistingSos_hasDistinctTransferIdentityFromOriginalSosAndPriorUpdates() {
        val victim = MeshRoutingState(localNodeId = "vic00001", localDisplayName = "Asha")
        val peers = setOf("car00002")

        val sosRes = MeshRouter.startOwnSosBroadcast(
            state = victim,
            sosId = "sos_m1_10",
            fix = LocationFix(12.9700, 77.5900, 12f, 1_000L, true),
            connectedNodeIds = peers,
            nowMs = 1_000L
        )
        val sosSend = sosRes.actions.single() as RouterAction.SendToNode
        val sosCompleted = MeshRouter.onPayloadTransferUpdate(
            MeshRouter.onTargetPayloadBound(sosRes.state, sosSend.attemptKey, 5001L, "ep_1", 1_010L).state,
            5001L,
            NearbyTransferStatus.SUCCESS,
            1_050L
        ).state

        // First UPDATE at t=11_000L must get its own transfer identity and be sent even though SOS completed!
        val upd1Res = MeshRouter.sendOwnSosUpdate(
            state = sosCompleted,
            fix = LocationFix(12.9710, 77.5910, 10f, 11_000L, true),
            connectedNodeIds = peers,
            nowMs = 11_000L
        )
        val upd1Send = upd1Res.actions.single() as RouterAction.SendToNode
        assertNotEquals(sosSend.attemptKey, upd1Send.attemptKey)
        assertEquals(MessageType.UPDATE, upd1Send.attemptKey.messageType)
        assertEquals(TransferState.PENDING, upd1Res.state.transferStateOf(upd1Send.attemptKey))

        // Second UPDATE at t=21_000L gets its own distinct identity from UPDATE #1 as well!
        val upd2Res = MeshRouter.sendOwnSosUpdate(
            state = upd1Res.state,
            fix = LocationFix(12.9720, 77.5920, 8f, 21_000L, true),
            connectedNodeIds = peers,
            nowMs = 21_000L
        )
        val upd2Send = upd2Res.actions.single() as RouterAction.SendToNode
        assertNotEquals(upd1Send.attemptKey, upd2Send.attemptKey)
        assertEquals(TransferState.PENDING, upd2Res.state.transferStateOf(upd2Send.attemptKey))
    }

    @Test
    fun boundedRetryDelayAndCap_preventTightLoop_andUnmappedIncomingTransferUpdateIsIgnored() {
        val victim = MeshRoutingState(localNodeId = "vic00001", localDisplayName = "Asha")
        val peers = setOf("car00002")

        val started = MeshRouter.startOwnSosBroadcast(victim, "sos_m1_retry", null, peers, 1_000L)
        val send = started.actions.single() as RouterAction.SendToNode

        // Unmapped payloadId (e.g., incoming BYTES transfer update) is safely ignored
        val ignored = MeshRouter.onPayloadTransferUpdate(started.state, 999_999L, NearbyTransferStatus.SUCCESS, 1_010L)
        assertEquals(TransferState.PENDING, ignored.state.transferStateOf(send.attemptKey))
        assertTrue(ignored.diagnosticEvents.isEmpty())

        // Fail attempt #1 at t=1_100 -> nextRetryEarliestMs = 1_100 + 2_500 = 3_600
        val failed1 = MeshRouter.onSendPayloadTaskFailed(started.state, send.attemptKey, "SEND_PAYLOAD_API_ERROR_8010", 1_100L)
        assertEquals(TransferState.RETRY_ELIGIBLE, failed1.state.transferStateOf(send.attemptKey))

        // Before backoff window (t=2_000): NO retry emitted (no tight loop!)
        val tooEarly = MeshRouter.collectDueRetries(failed1.state, peers, 2_000L)
        assertTrue(tooEarly.actions.isEmpty())

        // At backoff window (t=3_600): retry #2 IS emitted
        val due = MeshRouter.collectDueRetries(failed1.state, peers, 1_100L + TransportRetryPolicy.BASE_RETRY_DELAY_MS)
        assertEquals(1, due.actions.size)
        assertEquals(2, (due.actions.single() as RouterAction.SendToNode).attemptNumber)
    }

    @Test
    fun diagnosticLogs_neverContainVictimNameOrRawGpsCoordinates() {
        val logger = CapturingLogger()
        val bridge = FakeTransportBridge()
        DhootaStateRepository.resetForTest(
            userName = "SecretVictimName",
            setupCompleted = true,
            localNodeId = "vic00001",
            logger = logger
        )
        DhootaStateRepository.registerBridge(bridge)

        DhootaStateRepository.onPeerConnected("ep_1", "car00002", "Helper", 1_000L)
        DhootaStateRepository.activateAndBroadcastOwnSos(
            fix = LocationFix(12.971598, 77.594563, 7f, 1_500L, live = true),
            nowMs = 2_000L
        )
        val key = bridge.sent.single().first
        DhootaStateRepository.onOutgoingPayloadBound(key, 6001L, "ep_1", 2_010L)
        DhootaStateRepository.onSendPayloadAccepted(key, 6001L, "ep_1", 2_020L)
        DhootaStateRepository.onPayloadTransferUpdate(6001L, NearbyTransferStatus.SUCCESS, 2_100L)

        assertTrue(logger.events.isNotEmpty())
        for (event in logger.events) {
            val line = event.formatLogLine()
            assertFalse("PII victim name leaked in log: $line", line.contains("SecretVictimName"))
            assertFalse("Raw latitude leaked in log: $line", line.contains("12.971598"))
            assertFalse("Raw longitude leaked in log: $line", line.contains("77.594563"))
        }
    }
}
