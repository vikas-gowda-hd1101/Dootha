package com.example

import com.example.core.ActiveSosState
import com.example.core.DhootaMessage
import com.example.core.DhootaProtocol
import com.example.core.DhootaStateRepository
import com.example.core.DhootaTransportBridge
import com.example.core.HeldAlert
import com.example.core.LocationFix
import com.example.core.MAX_RELAY_HOPS
import com.example.core.MeshRouter
import com.example.core.MeshRoutingState
import com.example.core.MessageType
import com.example.core.NearbyStatusFormatter
import com.example.core.NearbyTransferStatus
import com.example.core.RadarMath
import com.example.core.RouterAction
import com.example.core.SosPhase
import com.example.core.TransferMessageKey
import com.example.core.TransferState
import com.example.service.ForegroundServiceTypeResolver
import com.example.service.SideKeyLaunchEvaluator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DhootaCoreUnitTest {

    @Test
    fun peerConnectWithActiveSos_sendsCurrentSosImmediatelyAndExitsWaitingState() {
        val fix = LocationFix(12.9716, 77.5946, 8f, 1_000L, live = true)
        val initial = MeshRoutingState(localNodeId = "vic00001", localDisplayName = "Asha")

        // Victim activates SOS with 0 connected peers -> waiting for a nearby phone
        val started = MeshRouter.startOwnSosBroadcast(
            state = initial,
            sosId = "sos_100",
            fix = fix,
            connectedNodeIds = emptySet(),
            nowMs = 2_000L
        )
        assertTrue(started.actions.isEmpty())
        val startedOwn = started.state.ownSos!!
        assertTrue(startedOwn.waitingForNearbyPhone)
        assertEquals(0, startedOwn.sentToNodeIds.size)

        // Later, a peer connects -> immediately transmit current SOS
        val connected = MeshRouter.onPeerConnected(
            state = started.state,
            peerNodeId = "car00002",
            nowMs = 5_000L
        )
        assertEquals(1, connected.actions.size)
        val send = connected.actions.first() as RouterAction.SendToNode
        assertEquals("car00002", send.targetNodeId)
        assertEquals(MessageType.SOS, send.message.type)
        assertEquals("sos_100", send.message.sosId)
        assertEquals("vic00001", send.message.senderId)
        assertEquals("Asha", send.message.name)
        assertEquals(12.9716, send.message.lat!!, 1e-6)
        val connectedOwn = connected.state.ownSos!!
        assertFalse(connectedOwn.waitingForNearbyPhone)
        assertTrue(connectedOwn.sendingToNearbyPhone)
        assertEquals(setOf("car00002"), connectedOwn.pendingNodeIds)
        assertTrue(connectedOwn.transportCompletedNodeIds.isEmpty())

        // After genuine transport transfer SUCCESS, target moves to transportCompletedNodeIds
        val bound = MeshRouter.onTargetPayloadBound(connected.state, send.attemptKey, 9001L, "ep_car2", 5_010L)
        val completed = MeshRouter.onPayloadTransferUpdate(bound.state, 9001L, NearbyTransferStatus.SUCCESS, 5_100L)
        val completedOwn = completed.state.ownSos!!
        assertEquals(setOf("car00002"), completedOwn.transportCompletedNodeIds)
        assertEquals(setOf("car00002"), completedOwn.sentToNodeIds)
        assertTrue(completedOwn.pendingNodeIds.isEmpty())
    }

    @Test
    fun incomingUpdateForUnknownNonCancelledSos_upsertsAsNewSosWithReceiptAlertAndRelay() {
        val carrier = MeshRoutingState(localNodeId = "car00002", localDisplayName = "Rohan")
        val updateMsg = DhootaMessage(
            type = MessageType.UPDATE,
            sosId = "sos_200",
            senderId = "vic00001",
            name = "Meera",
            lat = 28.6139,
            lon = 77.2090,
            accM = 10f,
            fixTimeMs = 10_000L,
            live = true,
            sentMs = 10_500L,
            hops = 0
        )

        val result = MeshRouter.onIncomingMessage(
            state = carrier,
            fromNodeId = "vic00001",
            message = updateMsg,
            connectedNodeIds = setOf("vic00001", "car00003"),
            nowMs = 11_000L
        )

        // Stored as a held alert
        val stored = result.state.heldAlerts["sos_200"]
        assertNotNull(stored)
        assertEquals("Meera", stored!!.victimName)
        assertEquals("vic00001", stored.originNodeId)

        // Triggered incoming alert (alarm + full-screen/heads-up notification)
        assertTrue(result.actions.any { it is RouterAction.TriggerIncomingAlert && it.alert.sosId == "sos_200" })

        // Sent RECEIPT back to sender
        val receipts = result.actions.filterIsInstance<RouterAction.SendToNode>()
            .filter { it.message.type == MessageType.RECEIPT }
        assertEquals(1, receipts.size)
        assertEquals("vic00001", receipts.first().targetNodeId)
        assertEquals("car00002", receipts.first().message.senderId)

        // Relayed as SOS (hops + 1) to other connected peer
        val relays = result.actions.filterIsInstance<RouterAction.SendToNode>()
            .filter { it.message.type == MessageType.SOS }
        assertEquals(1, relays.size)
        assertEquals("car00003", relays.first().targetNodeId)
        assertEquals(1, relays.first().message.hops)
    }

    @Test
    fun incomingUpdateForCancelledSos_isIgnored() {
        val carrier = MeshRoutingState(
            localNodeId = "car00002",
            localDisplayName = "Rohan",
            cancelledSosIds = setOf("sos_cancelled")
        )
        val updateMsg = DhootaMessage(
            type = MessageType.UPDATE,
            sosId = "sos_cancelled",
            senderId = "vic00001",
            name = "Meera",
            lat = 28.6,
            lon = 77.2,
            accM = 12f,
            fixTimeMs = 9_000L,
            live = true,
            sentMs = 9_500L,
            hops = 0
        )

        val result = MeshRouter.onIncomingMessage(
            state = carrier,
            fromNodeId = "vic00001",
            message = updateMsg,
            connectedNodeIds = setOf("vic00001", "car00003"),
            nowMs = 10_000L
        )

        assertTrue(result.state.heldAlerts.isEmpty())
        assertTrue(result.actions.isEmpty())
    }

    @Test
    fun foregroundServiceTypes_visibleWithLocationIncludesLocation_backgroundRestartConnectedDeviceOnly() {
        val visibleWithLocation = ForegroundServiceTypeResolver.resolveDesiredTypes(
            fromVisibleScreen = true,
            hasLocationPermission = true
        )
        assertEquals(
            ForegroundServiceTypeResolver.TYPE_CONNECTED_DEVICE or ForegroundServiceTypeResolver.TYPE_LOCATION,
            visibleWithLocation
        )

        val backgroundRestart = ForegroundServiceTypeResolver.resolveDesiredTypes(
            fromVisibleScreen = false,
            hasLocationPermission = true
        )
        assertEquals(ForegroundServiceTypeResolver.TYPE_CONNECTED_DEVICE, backgroundRestart)

        val visibleWithoutLocation = ForegroundServiceTypeResolver.resolveDesiredTypes(
            fromVisibleScreen = true,
            hasLocationPermission = false
        )
        assertEquals(ForegroundServiceTypeResolver.TYPE_CONNECTED_DEVICE, visibleWithoutLocation)
    }

    @Test
    fun foregroundServiceTypes_securityExceptionFallsBackToConnectedDeviceOnly() {
        val desired = ForegroundServiceTypeResolver.TYPE_CONNECTED_DEVICE or ForegroundServiceTypeResolver.TYPE_LOCATION
        val attempts = mutableListOf<Int>()

        val effective = ForegroundServiceTypeResolver.startForegroundWithFallback(desired) { type ->
            attempts += type
            if ((type and ForegroundServiceTypeResolver.TYPE_LOCATION) != 0) {
                throw SecurityException("Location FGS denied in background")
            }
        }

        assertEquals(listOf(desired, ForegroundServiceTypeResolver.TYPE_CONNECTED_DEVICE), attempts)
        assertEquals(ForegroundServiceTypeResolver.TYPE_CONNECTED_DEVICE, effective)
    }

    @Test
    fun receiptAndGoing_dedupedAndCountedByTypeSosIdSenderId() {
        val victimStart = MeshRouter.startOwnSosBroadcast(
            state = MeshRoutingState(localNodeId = "vic00001", localDisplayName = "Asha"),
            sosId = "sos_300",
            fix = null,
            connectedNodeIds = setOf("car00002", "car00003"),
            nowMs = 1_000L
        ).state

        val receiptFromCar2 = DhootaMessage(
            type = MessageType.RECEIPT,
            sosId = "sos_300",
            senderId = "car00002",
            name = "Rohan",
            sentMs = 2_000L,
            hops = 0
        )

        // First receipt from car00002 -> counted once
        val r1 = MeshRouter.onIncomingMessage(victimStart, "car00002", receiptFromCar2, setOf("car00002", "car00003"), 2_100L)
        assertEquals(setOf("car00002"), r1.state.ownSos!!.receiptSenderIds)

        // Duplicate receipt from car00002 via another relay -> still counted once
        val r2 = MeshRouter.onIncomingMessage(r1.state, "car00003", receiptFromCar2.copy(hops = 1), setOf("car00002", "car00003"), 2_200L)
        assertEquals(setOf("car00002"), r2.state.ownSos!!.receiptSenderIds)

        // Receipt from car00003 -> now 2 unique receipts
        val receiptFromCar3 = receiptFromCar2.copy(senderId = "car00003", name = "Priya")
        val r3 = MeshRouter.onIncomingMessage(r2.state, "car00003", receiptFromCar3, setOf("car00002", "car00003"), 2_300L)
        assertEquals(setOf("car00002", "car00003"), r3.state.ownSos!!.receiptSenderIds)

        // GOING from car00002 -> distinct type from RECEIPT, so processed!
        val goingFromCar2 = DhootaMessage(
            type = MessageType.GOING,
            sosId = "sos_300",
            senderId = "car00002",
            name = "Rohan",
            sentMs = 3_000L,
            hops = 0
        )
        val g1 = MeshRouter.onIncomingMessage(r3.state, "car00002", goingFromCar2, setOf("car00002", "car00003"), 3_100L)
        assertEquals(mapOf("car00002" to "Rohan"), g1.state.ownSos!!.goingHelpers)

        // Duplicate GOING from car00002 via relay -> ignored (no duplicate entries)
        val g2 = MeshRouter.onIncomingMessage(g1.state, "car00003", goingFromCar2.copy(hops = 1), setOf("car00002", "car00003"), 3_200L)
        assertEquals(mapOf("car00002" to "Rohan"), g2.state.ownSos!!.goingHelpers)
    }

    @Test
    fun routesAndForwardedSetsKeyedByNodeId_surviveEndpointIdChangeOnReconnect() {
        val sentMessages = mutableListOf<Triple<TransferMessageKey, String, DhootaMessage>>()
        DhootaStateRepository.resetForTest(
            userName = "RelayNode",
            setupCompleted = true,
            localNodeId = "rel00002"
        )
        DhootaStateRepository.registerBridge(object : DhootaTransportBridge {
            override fun sendToNode(attemptKey: TransferMessageKey, targetNodeId: String, message: DhootaMessage) {
                sentMessages += Triple(attemptKey, targetNodeId, message)
            }
            override fun onIncomingAlert(alert: HeldAlert) = Unit
            override fun stopAlarmAndCancelNotification(sosId: String) = Unit
            override fun onVictimSosActivated() = Unit
            override fun onVictimSosCancelled() = Unit
        })

        // Victim connects on endpoint "ep_v1" and Carrier B connects on "ep_c1"
        DhootaStateRepository.onPeerConnected("ep_v1", "vic00001", "Asha", 1_000L)
        DhootaStateRepository.onPeerConnected("ep_c1", "car00003", "Priya", 1_000L)

        // Incoming SOS from victim -> relayed once to car00003
        DhootaStateRepository.onIncomingMessage(
            fromEndpointId = "ep_v1",
            message = DhootaMessage(
                type = MessageType.SOS,
                sosId = "sos_400",
                senderId = "vic00001",
                name = "Asha",
                sentMs = 1_500L,
                hops = 0
            ),
            nowMs = 1_600L
        )
        val relayAttempt = sentMessages.firstOrNull { it.second == "car00003" && it.third.type == MessageType.SOS }
        assertNotNull(relayAttempt)
        // Complete genuine transport transfer before disconnect
        DhootaStateRepository.onOutgoingPayloadBound(relayAttempt!!.first, 7701L, "ep_c1", 1_650L)
        DhootaStateRepository.onSendPayloadAccepted(relayAttempt.first, 7701L, "ep_c1", 1_660L)
        DhootaStateRepository.onPayloadTransferUpdate(7701L, NearbyTransferStatus.SUCCESS, 1_700L)
        assertEquals(TransferState.TRANSPORT_COMPLETED, DhootaStateRepository.getTransferState(relayAttempt.first))

        // Both peers disconnect and reconnect with BRAND NEW Nearby endpointIds!
        DhootaStateRepository.onPeerDisconnected("ep_v1")
        DhootaStateRepository.onPeerDisconnected("ep_c1")
        sentMessages.clear()

        DhootaStateRepository.onPeerConnected("ep_v2_new", "vic00001", "Asha", 3_000L)
        DhootaStateRepository.onPeerConnected("ep_c2_new", "car00003", "Priya", 3_000L)

        // Must NOT re-forward SOS to car00003 (completed forwarding is keyed by stable nodeId!)
        assertEquals(0, sentMessages.count { it.second == "car00003" && it.third.type == MessageType.SOS })
        // Endpoint lookup now resolves to new endpointId
        assertEquals("ep_v2_new", DhootaStateRepository.getEndpointIdForNode("vic00001"))

        // Carrier B sends GOING on its new endpoint -> must route upstream to vic00001 even though vic00001 changed endpointId!
        DhootaStateRepository.onIncomingMessage(
            fromEndpointId = "ep_c2_new",
            message = DhootaMessage(
                type = MessageType.GOING,
                sosId = "sos_400",
                senderId = "car00003",
                name = "Priya",
                sentMs = 4_000L,
                hops = 0
            ),
            nowMs = 4_100L
        )

        val routedGoing = sentMessages.filter { it.second == "vic00001" && it.third.type == MessageType.GOING }
        assertEquals(1, routedGoing.size)
        assertEquals("car00003", routedGoing.first().third.senderId)
        assertEquals(1, routedGoing.first().third.hops)

        DhootaStateRepository.resetForTest()
    }

    @Test
    fun advertisedNameParsing_splitsOnLastPipe_preservesPipesInName() {
        val parsedSimple = DhootaProtocol.parseAdvertisedName("Asha|ab12cd34")
        assertEquals("Asha", parsedSimple.displayName)
        assertEquals("ab12cd34", parsedSimple.nodeId)

        val parsedWithPipes = DhootaProtocol.parseAdvertisedName("Team | West | Asha|xy98zw76")
        assertEquals("Team | West | Asha", parsedWithPipes.displayName)
        assertEquals("xy98zw76", parsedWithPipes.nodeId)

        val parsedNoPipe = DhootaProtocol.parseAdvertisedName("PlainDevice")
        assertEquals("PlainDevice", parsedNoPipe.displayName)
        assertEquals("PlainDevice", parsedNoPipe.nodeId)
    }

    @Test
    fun connectionTieBreak_smallerNodeIdInitiatesImmediately() {
        assertTrue(DhootaProtocol.shouldInitiateImmediately("aaaa1111", "bbbb2222"))
        assertFalse(DhootaProtocol.shouldInitiateImmediately("bbbb2222", "aaaa1111"))
        assertFalse(DhootaProtocol.shouldInitiateImmediately("aaaa1111", "aaaa1111"))
    }

    @Test
    fun threeHopRelayCap_enforcedForSosUpdateAndCancel() {
        val relay = MeshRoutingState(localNodeId = "rel00004", localDisplayName = "Hop3Node")
        val peers = setOf("prev0003", "next0005")

        // SOS at hop 3 is stored & receipted, but NOT forwarded (hops + 1 = 4 > MAX_RELAY_HOPS)
        val sosAtCap = DhootaMessage(
            type = MessageType.SOS,
            sosId = "sos_hop",
            senderId = "vic00001",
            name = "Asha",
            sentMs = 1_000L,
            hops = MAX_RELAY_HOPS
        )
        val rSos = MeshRouter.onIncomingMessage(relay, "prev0003", sosAtCap, peers, 1_100L)
        assertNotNull(rSos.state.heldAlerts["sos_hop"])
        assertEquals(
            0,
            rSos.actions.filterIsInstance<RouterAction.SendToNode>().count { it.message.type == MessageType.SOS }
        )

        // UPDATE at hop 2 IS relayed (hop 3), UPDATE at hop 3 is NOT relayed
        val updHop2 = sosAtCap.copy(type = MessageType.UPDATE, lat = 13.0, lon = 77.6, sentMs = 2_000L, hops = 2)
        val rUpd2 = MeshRouter.onIncomingMessage(rSos.state, "prev0003", updHop2, peers, 2_100L)
        val relayedUpd = rUpd2.actions.filterIsInstance<RouterAction.SendToNode>().filter { it.message.type == MessageType.UPDATE }
        assertEquals(1, relayedUpd.size)
        assertEquals("next0005", relayedUpd.first().targetNodeId)
        assertEquals(3, relayedUpd.first().message.hops)

        val updHop3 = updHop2.copy(sentMs = 3_000L, hops = 3)
        val rUpd3 = MeshRouter.onIncomingMessage(rUpd2.state, "prev0003", updHop3, peers, 3_100L)
        assertEquals(0, rUpd3.actions.filterIsInstance<RouterAction.SendToNode>().count { it.message.type == MessageType.UPDATE })

        // CANCEL at hop 2 IS relayed (hop 3), stops alarm, closes alert, and removes held alert
        val cancelHop2 = sosAtCap.copy(type = MessageType.CANCEL, sentMs = 4_000L, hops = 2)
        val rCancel = MeshRouter.onIncomingMessage(rUpd3.state, "prev0003", cancelHop2, peers, 4_100L)
        assertNull(rCancel.state.heldAlerts["sos_hop"])
        assertTrue("sos_hop" in rCancel.state.cancelledSosIds)
        assertTrue(rCancel.actions.any { it is RouterAction.StopAlarmAndCancelNotification && it.sosId == "sos_hop" })
        assertTrue(rCancel.actions.any { it is RouterAction.CloseAlertScreen && it.sosId == "sos_hop" })
        val relayedCancel = rCancel.actions.filterIsInstance<RouterAction.SendToNode>().filter { it.message.type == MessageType.CANCEL }
        assertEquals(1, relayedCancel.size)
        assertEquals("next0005", relayedCancel.first().targetNodeId)
        assertEquals(3, relayedCancel.first().message.hops)
    }

    @Test
    fun selfSosSuppression_neverAlertsForOwnSos() {
        val victim = MeshRoutingState(
            localNodeId = "vic00001",
            localDisplayName = "Asha",
            ownSos = ActiveSosState(sosId = "sos_self", phase = SosPhase.ACTIVE)
        )
        val echoed = DhootaMessage(
            type = MessageType.SOS,
            sosId = "sos_self",
            senderId = "vic00001",
            name = "Asha",
            sentMs = 1_000L,
            hops = 1
        )
        val res = MeshRouter.onIncomingMessage(victim, "car00002", echoed, setOf("car00002"), 1_100L)
        assertTrue(res.state.heldAlerts.isEmpty())
        assertTrue(res.actions.isEmpty())
    }

    @Test
    fun dismissCarrierAlert_stopsAlarmAndKeepsAlertRelayingSilently() {
        val carrier = MeshRoutingState(localNodeId = "car00002", localDisplayName = "Rohan")
        val incoming = MeshRouter.onIncomingMessage(
            state = carrier,
            fromNodeId = "vic00001",
            message = DhootaMessage(
                type = MessageType.SOS,
                sosId = "sos_500",
                senderId = "vic00001",
                name = "Asha",
                sentMs = 1_000L,
                hops = 0
            ),
            connectedNodeIds = setOf("vic00001"),
            nowMs = 1_100L
        )
        val dismissed = MeshRouter.dismissCarrierAlert(incoming.state, "sos_500")
        assertTrue(dismissed.actions.any { it is RouterAction.StopAlarmAndCancelNotification })
        assertTrue(dismissed.actions.any { it is RouterAction.CloseAlertScreen })
        assertTrue(dismissed.state.heldAlerts["sos_500"]!!.dismissedByCarrier)

        // When a new peer connects later, dismissed alert is STILL relayed silently!
        val forwarded = MeshRouter.onPeerConnected(dismissed.state, "car00003", 2_000L)
        val sends = forwarded.actions.filterIsInstance<RouterAction.SendToNode>()
        assertEquals(1, sends.size)
        assertEquals("car00003", sends.first().targetNodeId)
        assertEquals(MessageType.SOS, sends.first().message.type)
        assertEquals(1, sends.first().message.hops)
    }

    @Test
    fun sideKeyLaunchEvaluator_respectsOffDefaultFreshLaunchNotificationExtraAndSourceBounds() {
        // Off by default -> never triggers
        assertFalse(SideKeyLaunchEvaluator.shouldTriggerSideKeySos(false, true, true, false, false))
        // Enabled + fresh launch + not from notification + no launcher icon bounds -> triggers
        assertTrue(SideKeyLaunchEvaluator.shouldTriggerSideKeySos(true, true, true, false, false))
        // Tapped from launcher icon (has sourceBounds) -> does NOT trigger
        assertFalse(SideKeyLaunchEvaluator.shouldTriggerSideKeySos(true, true, true, false, true))
        // Tapped from notification (EXTRA_FROM_NOTIFICATION = true) -> does NOT trigger
        assertFalse(SideKeyLaunchEvaluator.shouldTriggerSideKeySos(true, true, true, true, false))
        // Configuration change / recreated activity (savedInstanceState != null) -> does NOT trigger
        assertFalse(SideKeyLaunchEvaluator.shouldTriggerSideKeySos(true, true, false, false, false))
        // Setup not completed -> does NOT trigger
        assertFalse(SideKeyLaunchEvaluator.shouldTriggerSideKeySos(true, false, true, false, false))
    }

    @Test
    fun jsonCodec_roundTripsSenderIdAndNullCoordinates() {
        val withCoords = DhootaMessage(
            type = MessageType.SOS,
            sosId = "sos_json_1",
            senderId = "ab12cd34",
            name = "Dr. \"Asha\" | O'Connor",
            lat = 12.9715987,
            lon = 77.5945627,
            accM = 11.5f,
            fixTimeMs = 1_700_000_000_000L,
            live = true,
            sentMs = 1_700_000_005_000L,
            hops = 2
        )
        val decoded1 = DhootaProtocol.decode(DhootaProtocol.encode(withCoords))
        assertEquals(withCoords, decoded1)

        val withoutCoords = DhootaMessage(
            type = MessageType.SOS,
            sosId = "sos_json_2",
            senderId = "xy98zw76",
            name = "Kiran",
            lat = null,
            lon = null,
            accM = null,
            fixTimeMs = null,
            live = false,
            sentMs = 1_700_000_010_000L,
            hops = 0
        )
        val decoded2 = DhootaProtocol.decode(DhootaProtocol.encode(withoutCoords))
        assertEquals(withoutCoords, decoded2)
        assertEquals("Already connected to nearby phone", NearbyStatusFormatter.formatStatusCode(8003))
    }

    @Test
    fun radarMath_autoSelectsRingsAndComputesDistanceBearingAndRelativeAngle() {
        assertEquals(10, RadarMath.selectRadarScaleMeters(5.0))
        assertEquals(50, RadarMath.selectRadarScaleMeters(35.0))
        assertEquals(100, RadarMath.selectRadarScaleMeters(80.0))
        assertEquals(500, RadarMath.selectRadarScaleMeters(320.0))
        assertEquals(1000, RadarMath.selectRadarScaleMeters(950.0))
        assertEquals(1000, RadarMath.selectRadarScaleMeters(2500.0))

        // Due north ~111 m (0.001 deg latitude)
        val d = RadarMath.distanceMeters(12.9700, 77.5900, 12.9710, 77.5900)
        assertTrue(d in 105.0..118.0)
        val bearing = RadarMath.bearingDegrees(12.9700, 77.5900, 12.9710, 77.5900)
        assertTrue(bearing < 2f || bearing > 358f)

        // Bearing east (90 deg), facing south (180 deg) -> victim is to left (270 deg)
        assertEquals(270f, RadarMath.relativeArrowAngle(90f, 180f), 0.01f)
    }
}
