package com.example

import com.example.core.DhootaMessage
import com.example.core.MAX_RELAY_HOPS
import com.example.core.MessageType
import com.example.core.SECURITY_PROTOCOL_VERSION
import com.example.routing.DestinationAwareRoutingEngine
import com.example.routing.ForwardingEvaluationContext
import com.example.routing.LifecycleFreshnessState
import com.example.routing.PeerRoutingProfile
import com.example.routing.ReplicationConfig
import com.example.routing.ReplicationStrategy
import com.example.security.DestinationPolicies
import com.example.security.PeerTrustState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * DHOOTA Milestone 4 — Deterministic Synthetic Encounter Trace Routing Experiment Harness (Section Q).
 *
 * IMPORTANT EVIDENCE CLASSIFICATION:
 * - Every result produced here is strictly **VERIFIED BY SIMULATED TRACE** (synthetic encounter model).
 * - This harness MUST NEVER be misrepresented as physical multi-device Nearby Connections radio validation.
 *
 * Compares:
 * 1. LEGACY_HOP_FLOOD (M1–M3 3-hop opportunistic flood)
 * 2. SPRAY_AND_WAIT_BINARY Small (L = 2)
 * 3. SPRAY_AND_WAIT_BINARY Medium (L = 4)
 * 4. SPRAY_AND_WAIT_BINARY Large (L = 8)
 *
 * Across all 8 required encounter scenarios and all 8 required metrics.
 */
class DhootaM4RoutingExperimentsTest {

    data class EncounterEvent(
        val tick: Int,
        val nodeA: String,
        val nodeB: String,
        val failTransfer: Boolean = false
    )

    data class SimScenario(
        val id: String,
        val name: String,
        val originNodeId: String,
        val destinationNodeId: String,
        val nodes: Map<String, PeerRoutingProfile>,
        val encounters: List<EncounterEvent>,
        val sosExpiresAtTick: Int = 100,
        val cancelAtTick: Int? = null,
        val feedbackReturnAtTick: Int? = null
    )

    data class ExperimentMetrics(
        val scenarioId: String,
        val strategyLabel: String,
        val deliveredToDestination: Boolean,
        val deliveryLatencyTicks: Int?,
        val totalTransmissions: Int,
        val duplicateTransmissions: Int,
        val maxConcurrentCopies: Int,
        val uniqueCarriersStoring: Int,
        val postCancelTransmissions: Int,
        val expiredSuppressedCount: Int,
        val feedbackReturnedToOrigin: Boolean
    )

    private fun trustedCarrier(id: String) = PeerRoutingProfile(
        nodeId = id,
        isConnected = true,
        isAuthenticatedDevice = true,
        trustState = PeerTrustState.TRUSTED_PEER,
        carrierEnabled = true,
        isAuthorizedEncryptionRecipient = false
    )

    private fun authorizedDest(id: String) = PeerRoutingProfile(
        nodeId = id,
        isConnected = true,
        isAuthenticatedDevice = true,
        trustState = PeerTrustState.TRUSTED_PEER,
        carrierEnabled = true,
        isAuthorizedEncryptionRecipient = true
    )

    private fun untrustedPeer(id: String) = PeerRoutingProfile(
        nodeId = id,
        isConnected = true,
        isAuthenticatedDevice = false,
        trustState = PeerTrustState.UNKNOWN_PEER,
        carrierEnabled = true,
        isAuthorizedEncryptionRecipient = false,
        selfDeclaredRole = "Doctor"
    )

    private fun optedOutPeer(id: String) = PeerRoutingProfile(
        nodeId = id,
        isConnected = true,
        isAuthenticatedDevice = true,
        trustState = PeerTrustState.TRUSTED_PEER,
        carrierEnabled = false,
        isAuthorizedEncryptionRecipient = false
    )

    private fun runSimulation(
        scenario: SimScenario,
        strategy: ReplicationStrategy,
        initialBudget: Int,
        label: String
    ): ExperimentMetrics {
        val copiesByNode = LinkedHashMap<String, Int>()
        val hopsByNode = LinkedHashMap<String, Int>()
        val custodyConfirmedPairs = HashSet<Pair<String, String>>()
        val cancelledNodes = HashSet<String>()
        val feedbackHolders = HashSet<String>()

        copiesByNode[scenario.originNodeId] = initialBudget
        hopsByNode[scenario.originNodeId] = 0

        var delivered = false
        var deliveryTick: Int? = null
        var totalTx = 0
        var duplicateTx = 0
        var maxCopiesHeld = 1
        var postCancelTx = 0
        var expiredSuppressed = 0
        var feedbackDeliveredToOrigin = false

        val sortedEncounters = scenario.encounters.sortedBy { it.tick }
        for (enc in sortedEncounters) {
            // Trigger origin cancellation if scheduled
            if (scenario.cancelAtTick != null && enc.tick >= scenario.cancelAtTick) {
                cancelledNodes.add(scenario.originNodeId)
            }
            // Trigger responder feedback after destination delivery if scheduled
            if (delivered && scenario.feedbackReturnAtTick != null && enc.tick >= scenario.feedbackReturnAtTick) {
                feedbackHolders.add(scenario.destinationNodeId)
            }

            // Evaluate bidirectional encounters (A->B and B->A) deterministically
            val directions = listOf(enc.nodeA to enc.nodeB, enc.nodeB to enc.nodeA)
            for ((senderId, receiverId) in directions) {
                val receiverProfile = scenario.nodes[receiverId] ?: continue

                // 1. Propagate CANCEL first (higher precedence than SOS, even after expiry)
                if (senderId in cancelledNodes && receiverId !in cancelledNodes) {
                    val cancelMsg = DhootaMessage(
                        v = SECURITY_PROTOCOL_VERSION,
                        type = MessageType.CANCEL,
                        sosId = scenario.id,
                        senderId = scenario.originNodeId,
                        name = "",
                        sentMs = 1_000L,
                        hops = (hopsByNode[senderId] ?: 0).coerceAtMost(MAX_RELAY_HOPS - 1),
                        destinationPolicy = DestinationPolicies.E2EE_AUTHORIZED_RECIPIENTS
                    )
                    val cancelDec = DestinationAwareRoutingEngine.evaluateForwarding(
                        ForwardingEvaluationContext(
                            localNodeId = senderId,
                            message = cancelMsg,
                            peer = receiverProfile,
                            remainingCopyBudget = 0,
                            strategy = strategy,
                            isCancelled = true,
                            freshnessState = if (enc.tick >= scenario.sosExpiresAtTick) {
                                LifecycleFreshnessState.EXPIRED
                            } else {
                                LifecycleFreshnessState.FRESH_CONFIRMED
                            }
                        )
                    )
                    if (cancelDec.allowForward) {
                        totalTx++
                        if (!enc.failTransfer) {
                            cancelledNodes.add(receiverId)
                        }
                    }
                }

                // 2. Propagate Responder Feedback return path (store-carry-forward back toward origin)
                if (senderId in feedbackHolders && receiverId !in feedbackHolders &&
                    receiverProfile.trustState == PeerTrustState.TRUSTED_PEER && receiverProfile.isAuthenticatedDevice
                ) {
                    totalTx++
                    if (!enc.failTransfer) {
                        feedbackHolders.add(receiverId)
                        if (receiverId == scenario.originNodeId) {
                            feedbackDeliveredToOrigin = true
                        }
                    }
                }

                // 3. Evaluate SOS forwarding via production DestinationAwareRoutingEngine
                val senderBudget = copiesByNode[senderId] ?: continue
                val senderHops = hopsByNode[senderId] ?: 0
                val isExpired = enc.tick >= scenario.sosExpiresAtTick
                val isSenderCancelled = senderId in cancelledNodes

                val sosMsg = DhootaMessage(
                    v = SECURITY_PROTOCOL_VERSION,
                    type = MessageType.SOS,
                    sosId = scenario.id,
                    senderId = scenario.originNodeId,
                    name = "",
                    sentMs = 1_000L,
                    hops = senderHops,
                    destinationPolicy = DestinationPolicies.E2EE_AUTHORIZED_RECIPIENTS,
                    encryptedPayload = "enc_blob",
                    encryptedPayloadIv = "iv_blob",
                    wrappedKeys = "dest:wrapped"
                )

                val decision = DestinationAwareRoutingEngine.evaluateForwarding(
                    ForwardingEvaluationContext(
                        localNodeId = senderId,
                        message = sosMsg,
                        peer = receiverProfile,
                        remainingCopyBudget = senderBudget,
                        strategy = strategy,
                        alreadyCustodyConfirmed = (senderId to receiverId) in custodyConfirmedPairs,
                        isCancelled = isSenderCancelled,
                        freshnessState = if (isExpired) {
                            LifecycleFreshnessState.EXPIRED
                        } else {
                            LifecycleFreshnessState.FRESH_CONFIRMED
                        }
                    )
                )

                if (!decision.allowForward) {
                    if (decision.reason == com.example.routing.RoutingDecisionReason.MESSAGE_EXPIRED) {
                        expiredSuppressed++
                    }
                    continue
                }

                // Perform simulated transmission
                totalTx++
                if (scenario.cancelAtTick != null && enc.tick >= scenario.cancelAtTick) {
                    postCancelTx++
                }
                val alreadyHeldByReceiver = receiverId in copiesByNode
                if (alreadyHeldByReceiver) {
                    duplicateTx++
                }

                // On simulated transfer failure: copy reservation is released (no budget lost, retryable later!)
                if (enc.failTransfer) {
                    continue
                }

                // Durable CUSTODY_ACK confirmed -> commit copy transfer
                custodyConfirmedPairs.add(senderId to receiverId)
                if (!alreadyHeldByReceiver) {
                    if (strategy == ReplicationStrategy.LEGACY_HOP_FLOOD) {
                        copiesByNode[receiverId] = 1
                    } else {
                        val transferred = decision.copiesToAllocate
                        copiesByNode[senderId] = (senderBudget - transferred).coerceAtLeast(if (decision.isDestinationDelivery) 0 else 1)
                        copiesByNode[receiverId] = transferred
                    }
                    hopsByNode[receiverId] = (senderHops + 1).coerceAtMost(MAX_RELAY_HOPS)
                }

                if (receiverId == scenario.destinationNodeId && !delivered) {
                    delivered = true
                    deliveryTick = enc.tick
                }
                val activeHolders = copiesByNode.keys.count { it !in cancelledNodes }
                if (activeHolders > maxCopiesHeld) maxCopiesHeld = activeHolders
            }
        }

        val uniqueCarriers = (copiesByNode.keys - scenario.originNodeId).size
        return ExperimentMetrics(
            scenarioId = scenario.id,
            strategyLabel = label,
            deliveredToDestination = delivered,
            deliveryLatencyTicks = deliveryTick,
            totalTransmissions = totalTx,
            duplicateTransmissions = duplicateTx,
            maxConcurrentCopies = maxCopiesHeld,
            uniqueCarriersStoring = uniqueCarriers,
            postCancelTransmissions = postCancelTx,
            expiredSuppressedCount = expiredSuppressed,
            feedbackReturnedToOrigin = feedbackDeliveredToOrigin
        )
    }

    private fun buildEightScenarios(): List<SimScenario> = listOf(
        // S1: Sparse rural foot/vehicle path
        SimScenario(
            id = "S1_SPARSE_RURAL",
            name = "Sparse rural foot/vehicle chain",
            originNodeId = "O",
            destinationNodeId = "D",
            nodes = mapOf(
                "O" to trustedCarrier("O"),
                "C1" to trustedCarrier("C1"),
                "C2" to trustedCarrier("C2"),
                "C3" to trustedCarrier("C3"),
                "D" to authorizedDest("D")
            ),
            encounters = listOf(
                EncounterEvent(5, "O", "C1"),
                EncounterEvent(18, "C1", "C2"),
                EncounterEvent(35, "C2", "D"),
                EncounterEvent(40, "O", "C3")
            )
        ),
        // S2: Dense village cluster (flood amplification stress test)
        SimScenario(
            id = "S2_DENSE_VILLAGE",
            name = "Dense village cluster (10 carriers)",
            originNodeId = "O",
            destinationNodeId = "D",
            nodes = buildMap {
                put("O", trustedCarrier("O"))
                for (i in 1..10) put("C$i", trustedCarrier("C$i"))
                put("D", authorizedDest("D"))
            },
            encounters = buildList {
                // Origin encounters 6 carriers in dense cluster
                for (i in 1..6) add(EncounterEvent(i, "O", "C$i"))
                // Dense peer-to-peer cross encounters
                add(EncounterEvent(7, "C1", "C7"))
                add(EncounterEvent(8, "C2", "C8"))
                add(EncounterEvent(9, "C3", "C9"))
                add(EncounterEvent(10, "C4", "C10"))
                add(EncounterEvent(11, "C1", "C2"))
                add(EncounterEvent(12, "C2", "C3"))
                add(EncounterEvent(13, "C5", "C6"))
                add(EncounterEvent(14, "C7", "C8"))
                add(EncounterEvent(15, "C9", "C10"))
                // Carrier C2 reaches destination D
                add(EncounterEvent(20, "C2", "D"))
            }
        ),
        // S3: Partitioned network with ferry carrier bridging clusters
        SimScenario(
            id = "S3_PARTITIONED_FERRY",
            name = "Partitioned clusters bridged by ferry carrier",
            originNodeId = "O",
            destinationNodeId = "D",
            nodes = mapOf(
                "O" to trustedCarrier("O"),
                "A1" to trustedCarrier("A1"),
                "A2" to trustedCarrier("A2"),
                "FERRY" to trustedCarrier("FERRY"),
                "B1" to trustedCarrier("B1"),
                "D" to authorizedDest("D")
            ),
            encounters = listOf(
                EncounterEvent(2, "O", "A1"),
                EncounterEvent(4, "O", "FERRY"),
                EncounterEvent(8, "O", "A2"),
                EncounterEvent(25, "FERRY", "B1"),
                EncounterEvent(30, "FERRY", "D")
            )
        ),
        // S4: Transient disconnects & flaky transfers (failures release budget for retry!)
        SimScenario(
            id = "S4_FLAKY_LINKS",
            name = "Flaky links with failed transfers then reconnect",
            originNodeId = "O",
            destinationNodeId = "D",
            nodes = mapOf(
                "O" to trustedCarrier("O"),
                "C1" to trustedCarrier("C1"),
                "C2" to trustedCarrier("C2"),
                "D" to authorizedDest("D")
            ),
            encounters = listOf(
                EncounterEvent(3, "O", "C1", failTransfer = true),
                EncounterEvent(6, "O", "C1", failTransfer = false),
                EncounterEvent(10, "C1", "C2", failTransfer = true),
                EncounterEvent(14, "C1", "C2", failTransfer = false),
                EncounterEvent(20, "C2", "D", failTransfer = true),
                EncounterEvent(24, "C2", "D", failTransfer = false)
            )
        ),
        // S5: Early cancellation mid-relay
        SimScenario(
            id = "S5_EARLY_CANCEL",
            name = "Early victim cancellation mid-relay",
            originNodeId = "O",
            destinationNodeId = "D",
            nodes = mapOf(
                "O" to trustedCarrier("O"),
                "C1" to trustedCarrier("C1"),
                "C2" to trustedCarrier("C2"),
                "C3" to trustedCarrier("C3"),
                "D" to authorizedDest("D")
            ),
            encounters = listOf(
                EncounterEvent(2, "O", "C1"),
                EncounterEvent(5, "O", "C1"), // Cancel propagates from O -> C1 at tick 5
                EncounterEvent(8, "C1", "C2"), // C1 already cancelled -> suppresses SOS, propagates CANCEL
                EncounterEvent(12, "C2", "C3"),
                EncounterEvent(16, "C3", "D")
            ),
            cancelAtTick = 5
        ),
        // S6: Late arrival / TTL expiry before destination encounter
        SimScenario(
            id = "S6_TTL_EXPIRY",
            name = "TTL expiry before destination encounter",
            originNodeId = "O",
            destinationNodeId = "D",
            nodes = mapOf(
                "O" to trustedCarrier("O"),
                "C1" to trustedCarrier("C1"),
                "C2" to trustedCarrier("C2"),
                "D" to authorizedDest("D")
            ),
            encounters = listOf(
                EncounterEvent(3, "O", "C1"),
                EncounterEvent(25, "C1", "C2"), // After expiry at tick 20
                EncounterEvent(30, "C1", "D")   // After expiry at tick 20
            ),
            sosExpiresAtTick = 20
        ),
        // S7: Multi-hop responder feedback return after origin disconnected
        SimScenario(
            id = "S7_FEEDBACK_RETURN",
            name = "Multi-hop responder feedback return after disconnect",
            originNodeId = "O",
            destinationNodeId = "D",
            nodes = mapOf(
                "O" to trustedCarrier("O"),
                "C1" to trustedCarrier("C1"),
                "C2" to trustedCarrier("C2"),
                "D" to authorizedDest("D")
            ),
            encounters = listOf(
                EncounterEvent(2, "O", "C1"),
                EncounterEvent(6, "C1", "C2"),
                EncounterEvent(10, "C2", "D"),
                // Origin O disconnected; feedback returns D -> C2 -> C1 -> O
                EncounterEvent(15, "D", "C2"),
                EncounterEvent(20, "C2", "C1"),
                EncounterEvent(26, "C1", "O")
            ),
            feedbackReturnAtTick = 12
        ),
        // S8: Mixed trusted vs untrusted (self-declared Doctor) vs non-carrier peers
        SimScenario(
            id = "S8_MIXED_TRUST",
            name = "Mixed trusted, untrusted self-declared Doctor, and opted-out peers",
            originNodeId = "O",
            destinationNodeId = "D",
            nodes = mapOf(
                "O" to trustedCarrier("O"),
                "UNTRUSTED_DOC" to untrustedPeer("UNTRUSTED_DOC"),
                "OPT_OUT" to optedOutPeer("OPT_OUT"),
                "C1" to trustedCarrier("C1"),
                "D" to authorizedDest("D")
            ),
            encounters = listOf(
                EncounterEvent(2, "O", "UNTRUSTED_DOC"),
                EncounterEvent(4, "O", "OPT_OUT"),
                EncounterEvent(6, "O", "C1"),
                EncounterEvent(12, "C1", "D")
            )
        )
    )

    @Test
    fun runAllDeterministicRoutingExperimentsAndVerifyControlledRelayGuarantees() {
        val scenarios = buildEightScenarios()
        val configs = listOf(
            Triple("LEGACY_FLOOD", ReplicationStrategy.LEGACY_HOP_FLOOD, 1),
            Triple("SW_BIN_L2", ReplicationStrategy.SPRAY_AND_WAIT_BINARY, ReplicationConfig.SMALL_BUDGET),
            Triple("SW_BIN_L4", ReplicationStrategy.SPRAY_AND_WAIT_BINARY, ReplicationConfig.DEFAULT_MEDIUM_BUDGET),
            Triple("SW_BIN_L8", ReplicationStrategy.SPRAY_AND_WAIT_BINARY, ReplicationConfig.LARGE_BUDGET)
        )

        val allResults = mutableListOf<ExperimentMetrics>()
        println("=== DHOOTA M4 DETERMINISTIC SYNTHETIC ROUTING EXPERIMENT RESULTS (SIMULATED TRACE ONLY) ===")
        println("Scenario | Strategy | Delivered | Latency | TotalTx | DupTx | MaxCopies | UniqueCarriers | PostCancelTx | ExpiredSuppressed | FeedbackReturn")
        for (scenario in scenarios) {
            for ((label, strat, budget) in configs) {
                val m = runSimulation(scenario, strat, budget, label)
                allResults += m
                println(
                    "${m.scenarioId} | ${m.strategyLabel} | ${m.deliveredToDestination} | ${m.deliveryLatencyTicks ?: "N/A"} | " +
                        "${m.totalTransmissions} | ${m.duplicateTransmissions} | ${m.maxConcurrentCopies} | " +
                        "${m.uniqueCarriersStoring} | ${m.postCancelTransmissions} | ${m.expiredSuppressedCount} | ${m.feedbackReturnedToOrigin}"
                )
            }
        }

        // Core deterministic assertions verifying M4 properties across the synthetic traces:
        // 1. In dense village cluster (S2), Binary Spray-and-Wait (L=4) uses strictly fewer total transmissions
        //    and strictly fewer carriers storing copies than Legacy 3-hop Flood while still delivering!
        val s2Flood = allResults.first { it.scenarioId == "S2_DENSE_VILLAGE" && it.strategyLabel == "LEGACY_FLOOD" }
        val s2Medium = allResults.first { it.scenarioId == "S2_DENSE_VILLAGE" && it.strategyLabel == "SW_BIN_L4" }
        assertTrue("S2_MEDIUM should deliver in dense cluster", s2Medium.deliveredToDestination)
        assertTrue(
            "SW_BIN_L4 transmissions (${s2Medium.totalTransmissions}) must be strictly less than LEGACY_FLOOD (${s2Flood.totalTransmissions})",
            s2Medium.totalTransmissions < s2Flood.totalTransmissions
        )
        assertTrue(
            "SW_BIN_L4 unique carriers (${s2Medium.uniqueCarriersStoring}) must be <= 4 and < flood (${s2Flood.uniqueCarriersStoring})",
            s2Medium.uniqueCarriersStoring <= 4 && s2Medium.uniqueCarriersStoring < s2Flood.uniqueCarriersStoring
        )

        // 2. Partitioned ferry scenario (S3): demonstrates honest trade-off — L=2 exhausts spray copies on A1 before
        //    encountering FERRY, whereas L=4 and L=8 preserve budget and deliver via FERRY!
        val s3Small = allResults.first { it.scenarioId == "S3_PARTITIONED_FERRY" && it.strategyLabel == "SW_BIN_L2" }
        val s3Medium = allResults.first { it.scenarioId == "S3_PARTITIONED_FERRY" && it.strategyLabel == "SW_BIN_L4" }
        assertFalse("L=2 demonstrates low-budget trade-off in partitioned ferry", s3Small.deliveredToDestination)
        assertTrue("L=4 delivers across partitioned ferry", s3Medium.deliveredToDestination)

        // 3. Flaky links (S4): failed transfers release copy budget so later retry delivers cleanly!
        val s4Medium = allResults.first { it.scenarioId == "S4_FLAKY_LINKS" && it.strategyLabel == "SW_BIN_L4" }
        assertTrue("S4 flaky retry must deliver once link recovers", s4Medium.deliveredToDestination)

        // 4. Early cancellation (S5): zero post-cancel SOS transmissions after C1 receives CANCEL, and D never receives SOS
        val s5Medium = allResults.first { it.scenarioId == "S5_EARLY_CANCEL" && it.strategyLabel == "SW_BIN_L4" }
        assertFalse("S5 early cancel must prevent SOS reaching destination", s5Medium.deliveredToDestination)
        assertEquals("S5 must have zero post-cancel SOS transmissions", 0, s5Medium.postCancelTransmissions)

        // 5. TTL expiry (S6): expired SOS is suppressed and never delivered after expiry tick
        val s6Medium = allResults.first { it.scenarioId == "S6_TTL_EXPIRY" && it.strategyLabel == "SW_BIN_L4" }
        assertFalse("S6 expired SOS must not deliver", s6Medium.deliveredToDestination)
        assertTrue("S6 must record expired forwarding suppressions", s6Medium.expiredSuppressedCount >= 2)

        // 6. Responder feedback return (S7): multi-hop return feedback reaches origin O even after disconnect
        val s7Medium = allResults.first { it.scenarioId == "S7_FEEDBACK_RETURN" && it.strategyLabel == "SW_BIN_L4" }
        assertTrue(s7Medium.deliveredToDestination)
        assertTrue("S7 responder feedback must return to origin", s7Medium.feedbackReturnedToOrigin)

        // 7. Mixed trust (S8): untrusted self-declared Doctor & opted-out peer receive ZERO copies; trusted C1 delivers to D
        val s8Medium = allResults.first { it.scenarioId == "S8_MIXED_TRUST" && it.strategyLabel == "SW_BIN_L4" }
        assertTrue(s8Medium.deliveredToDestination)
        assertEquals("Only C1 and D should store message in S8", 2, s8Medium.uniqueCarriersStoring)
    }
}
