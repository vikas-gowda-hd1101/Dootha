package com.example.routing

import com.example.core.DhootaMessage
import com.example.core.MAX_RELAY_HOPS
import com.example.core.MessageType
import com.example.security.DestinationPolicies
import com.example.security.PeerTrustState

/**
 * Structured routing decision reason codes (M4 Section F).
 * Transport-independent and deterministic — zero RSSI heuristics, zero invented encounter scores,
 * and zero trust in self-declared professional roles.
 */
enum class RoutingDecisionReason {
    ELIGIBLE_CARRIER,
    AUTHORIZED_DESTINATION,
    ALREADY_ACKNOWLEDGED,
    ALREADY_IN_FLIGHT,
    MAX_HOPS_REACHED,
    MESSAGE_EXPIRED,
    CLOCK_UNCERTAIN_QUARANTINED,
    MESSAGE_CANCELLED,
    BUDGET_EXHAUSTED,
    PEER_NOT_TRUSTED,
    PEER_NOT_CONNECTED,
    CARRIER_NOT_ENABLED,
    DESTINATION_KEY_NOT_PROVISIONED,
    POLICY_REJECTED,
    SELF_OR_ORIGIN_OR_UPSTREAM,
    RATE_LIMITED,
    GATEWAY_NOT_PROVISIONED
}

/**
 * Explicit separation of peer capabilities (M4 Section D & F):
 * - Connected endpoint != authenticated device != trusted peer != carrier != authorized recipient != verified healthcare responder.
 * - `selfDeclaredRole` (e.g., "Doctor", "ASHA", "Volunteer") is recorded strictly as untrusted display metadata
 *   and is NEVER consulted for encryption access, routing privileges, or medical responder status.
 */
data class PeerRoutingProfile(
    val nodeId: String,
    val isConnected: Boolean,
    val isAuthenticatedDevice: Boolean,
    val trustState: PeerTrustState,
    val carrierEnabled: Boolean = true,
    val isAuthorizedEncryptionRecipient: Boolean = false,
    val isAuthorizedCommunityHelper: Boolean = false,
    /**
     * ALWAYS false until a future milestone introduces a real PHC CA / verified healthcare credential
     * enrolment system. Self-declared roles NEVER flip this flag.
     */
    val hasVerifiedHealthcareCredential: Boolean = false,
    /**
     * ALWAYS false in M4 until a future milestone provisions an authorized exit gateway.
     */
    val isAuthorizedExitGateway: Boolean = false,
    /** Untrusted user-entered label (e.g., "Doctor", "ASHA"); strictly ignored by security & routing checks. */
    val selfDeclaredRole: String? = null
)

/**
 * Policy specification describing who can receive, read, alert, and acknowledge under each destinationPolicy.
 */
data class DestinationPolicySpec(
    val policyCode: String,
    val enabledInM4: Boolean,
    val requiresE2ee: Boolean,
    val allowsGeneralCarrierRelay: Boolean,
    val requiresDestinationKeyProvisioning: Boolean,
    val requiresVerifiedHealthcareCredentialToReadAlert: Boolean,
    val fallbackWhenNoDestinationAvailable: String
)

/**
 * Registry of all supported DHOOTA M4 destination policies (M4 Section D & M).
 */
object DestinationPolicyCatalog {
    val specs: Map<String, DestinationPolicySpec> = mapOf(
        DestinationPolicies.AUTHORIZED_HEALTHCARE_RECIPIENT to DestinationPolicySpec(
            policyCode = DestinationPolicies.AUTHORIZED_HEALTHCARE_RECIPIENT,
            enabledInM4 = false, // Blocked by missing PHC CA / healthcare credential issuance (can only pin E2EE key out-of-band)
            requiresE2ee = true,
            allowsGeneralCarrierRelay = true,
            requiresDestinationKeyProvisioning = true,
            requiresVerifiedHealthcareCredentialToReadAlert = true,
            fallbackWhenNoDestinationAvailable = "FAIL_CLOSED_NON_DELIVERY_NO_PLAINTEXT_FALLBACK"
        ),
        DestinationPolicies.HEALTHCARE_CLUSTER to DestinationPolicySpec(
            policyCode = DestinationPolicies.HEALTHCARE_CLUSTER,
            enabledInM4 = false, // Blocked by missing hospital/PHC cluster key distribution server
            requiresE2ee = true,
            allowsGeneralCarrierRelay = true,
            requiresDestinationKeyProvisioning = true,
            requiresVerifiedHealthcareCredentialToReadAlert = true,
            fallbackWhenNoDestinationAvailable = "FAIL_CLOSED_NON_DELIVERY_NO_PLAINTEXT_FALLBACK"
        ),
        DestinationPolicies.E2EE_AUTHORIZED_RECIPIENTS to DestinationPolicySpec(
            policyCode = DestinationPolicies.E2EE_AUTHORIZED_RECIPIENTS,
            enabledInM4 = true, // Uses M3 explicit out-of-band pinned peer encryption keys
            requiresE2ee = true,
            allowsGeneralCarrierRelay = true,
            requiresDestinationKeyProvisioning = true,
            requiresVerifiedHealthcareCredentialToReadAlert = false,
            fallbackWhenNoDestinationAvailable = "FAIL_CLOSED_NON_DELIVERY_NO_PLAINTEXT_FALLBACK"
        ),
        DestinationPolicies.COMMUNITY_ASSISTANCE to DestinationPolicySpec(
            policyCode = DestinationPolicies.COMMUNITY_ASSISTANCE,
            enabledInM4 = true,
            requiresE2ee = false,
            allowsGeneralCarrierRelay = true,
            requiresDestinationKeyProvisioning = false,
            requiresVerifiedHealthcareCredentialToReadAlert = false,
            fallbackWhenNoDestinationAvailable = "QUEUE_SAFELY_DELIVERY_UNCONFIRMED"
        ),
        DestinationPolicies.GENERAL_CARRIER_RELAY to DestinationPolicySpec(
            policyCode = DestinationPolicies.GENERAL_CARRIER_RELAY,
            enabledInM4 = true,
            requiresE2ee = false,
            allowsGeneralCarrierRelay = true,
            requiresDestinationKeyProvisioning = false,
            requiresVerifiedHealthcareCredentialToReadAlert = false,
            fallbackWhenNoDestinationAvailable = "QUEUE_SAFELY_DELIVERY_UNCONFIRMED"
        ),
        DestinationPolicies.EXIT_GATEWAY to DestinationPolicySpec(
            policyCode = DestinationPolicies.EXIT_GATEWAY,
            enabledInM4 = false, // Preparation interface only in M4; zero external transmission
            requiresE2ee = true,
            allowsGeneralCarrierRelay = true,
            requiresDestinationKeyProvisioning = true,
            requiresVerifiedHealthcareCredentialToReadAlert = false,
            fallbackWhenNoDestinationAvailable = "GATEWAY_NOT_PROVISIONED_QUEUE_LOCALLY"
        ),
        DestinationPolicies.LOCAL_EMERGENCY_BROADCAST to DestinationPolicySpec(
            policyCode = DestinationPolicies.LOCAL_EMERGENCY_BROADCAST,
            enabledInM4 = true,
            requiresE2ee = false,
            allowsGeneralCarrierRelay = true,
            requiresDestinationKeyProvisioning = false,
            requiresVerifiedHealthcareCredentialToReadAlert = false,
            fallbackWhenNoDestinationAvailable = "QUEUE_SAFELY_DELIVERY_UNCONFIRMED"
        ),
        DestinationPolicies.DIRECT_PEER to DestinationPolicySpec(
            policyCode = DestinationPolicies.DIRECT_PEER,
            enabledInM4 = true,
            requiresE2ee = false,
            allowsGeneralCarrierRelay = false,
            requiresDestinationKeyProvisioning = false,
            requiresVerifiedHealthcareCredentialToReadAlert = false,
            fallbackWhenNoDestinationAvailable = "WAIT_FOR_PEER_RECONNECT"
        )
    )

    fun specFor(policy: String?): DestinationPolicySpec? =
        policy?.let { specs[it] }
}

/**
 * Context required for a deterministic, transport-independent forwarding evaluation.
 */
data class ForwardingEvaluationContext(
    val localNodeId: String,
    val message: DhootaMessage,
    val peer: PeerRoutingProfile,
    val remainingCopyBudget: Int,
    val strategy: ReplicationStrategy,
    val maxRelayHops: Int = MAX_RELAY_HOPS,
    val alreadyCustodyConfirmed: Boolean = false,
    val alreadyInFlight: Boolean = false,
    val isCancelled: Boolean = false,
    val isUpstreamOrOrigin: Boolean = false,
    val freshnessState: LifecycleFreshnessState = LifecycleFreshnessState.FRESH_CONFIRMED,
    val isPeerRateLimited: Boolean = false,
    val destinationKeyProvisioned: Boolean = true
)

data class RoutingDecision(
    val allowForward: Boolean,
    val reason: RoutingDecisionReason,
    val copiesToAllocate: Int = 0,
    val isDestinationDelivery: Boolean = false,
    val explanation: String
)

/**
 * Pure, transport-independent destination-policy-aware routing engine (M4 Section D & F).
 *
 * Strictly enforces:
 * - Peer trust + authentication before forwarding.
 * - Carrier opt-in check.
 * - Hop limit (`MAX_RELAY_HOPS = 3`).
 * - Expiry & clock-confidence quarantine rules.
 * - Cancellation precedence (CANCEL may still propagate even if original SOS expired).
 * - Bounded copy-budget rules (wait phase delivers ONLY to authorized destination).
 * - Fail-closed behaviour when required destination keys are absent.
 */
object DestinationAwareRoutingEngine {

    fun evaluateForwarding(ctx: ForwardingEvaluationContext): RoutingDecision {
        val msg = ctx.message
        val peer = ctx.peer

        // 1. Self / origin / upstream loop prevention
        if (peer.nodeId == ctx.localNodeId || peer.nodeId == msg.senderId || ctx.isUpstreamOrOrigin) {
            return RoutingDecision(
                allowForward = false,
                reason = RoutingDecisionReason.SELF_OR_ORIGIN_OR_UPSTREAM,
                explanation = "Peer is local node, message origin, or upstream sender"
            )
        }

        // 2. Connectivity check
        if (!peer.isConnected) {
            return RoutingDecision(
                allowForward = false,
                reason = RoutingDecisionReason.PEER_NOT_CONNECTED,
                explanation = "Peer is not currently connected"
            )
        }

        // 3. Cryptographic trust & device authentication check (NEVER trust self-declared roles or unverified peers)
        if (peer.trustState != PeerTrustState.TRUSTED_PEER || !peer.isAuthenticatedDevice) {
            return RoutingDecision(
                allowForward = false,
                reason = RoutingDecisionReason.PEER_NOT_TRUSTED,
                explanation = "Peer is not a cryptographically authenticated TRUSTED_PEER"
            )
        }

        // 4. Peer transfer rate limit check
        if (ctx.isPeerRateLimited) {
            return RoutingDecision(
                allowForward = false,
                reason = RoutingDecisionReason.RATE_LIMITED,
                explanation = "Per-peer transfer rate limit exceeded"
            )
        }

        // 5. Cancellation precedence: cancelled SOS/UPDATE stops immediately; CANCEL itself propagates!
        if (ctx.isCancelled && msg.type != MessageType.CANCEL) {
            return RoutingDecision(
                allowForward = false,
                reason = RoutingDecisionReason.MESSAGE_CANCELLED,
                explanation = "Incident has been cancelled; suppressing non-CANCEL forwarding"
            )
        }

        // 6. Expiry & clock-confidence gate (CANCEL still propagates to prevent resurrection!)
        if (msg.type != MessageType.CANCEL) {
            when (ctx.freshnessState) {
                LifecycleFreshnessState.EXPIRED -> return RoutingDecision(
                    allowForward = false,
                    reason = RoutingDecisionReason.MESSAGE_EXPIRED,
                    explanation = "Message expired; forwarding stopped"
                )
                LifecycleFreshnessState.EXPIRY_UNCERTAIN_QUARANTINED -> return RoutingDecision(
                    allowForward = false,
                    reason = RoutingDecisionReason.CLOCK_UNCERTAIN_QUARANTINED,
                    explanation = "Message quarantined due to uncertain clock skew; not forwarded as confirmed fresh"
                )
                LifecycleFreshnessState.FRESH_CONFIRMED -> Unit
            }
        }

        // 7. Existing custody confirmation / in-flight dedupe
        if (ctx.alreadyCustodyConfirmed) {
            return RoutingDecision(
                allowForward = false,
                reason = RoutingDecisionReason.ALREADY_ACKNOWLEDGED,
                explanation = "Peer already returned durable CUSTODY_ACK for this message"
            )
        }
        if (ctx.alreadyInFlight) {
            return RoutingDecision(
                allowForward = false,
                reason = RoutingDecisionReason.ALREADY_IN_FLIGHT,
                explanation = "Transfer to this peer is already PENDING or TRANSPORT_IN_PROGRESS"
            )
        }

        // 8. Hop limit check (NEVER arbitrarily exceed MAX_RELAY_HOPS)
        val nextHops = msg.hops + 1
        if (nextHops > ctx.maxRelayHops) {
            return RoutingDecision(
                allowForward = false,
                reason = RoutingDecisionReason.MAX_HOPS_REACHED,
                explanation = "Next hop ($nextHops) exceeds maxRelayHops (${ctx.maxRelayHops})"
            )
        }

        // 9. Destination policy & provisioning check
        val policy = msg.destinationPolicy ?: DestinationPolicies.LOCAL_EMERGENCY_BROADCAST
        val spec = DestinationPolicyCatalog.specFor(policy)
            ?: return RoutingDecision(
                allowForward = false,
                reason = RoutingDecisionReason.POLICY_REJECTED,
                explanation = "Unknown destinationPolicy: $policy"
            )

        if (spec.requiresDestinationKeyProvisioning && !ctx.destinationKeyProvisioned) {
            return RoutingDecision(
                allowForward = false,
                reason = RoutingDecisionReason.DESTINATION_KEY_NOT_PROVISIONED,
                explanation = "Required destination encryption key is not provisioned; failing closed without plaintext fallback"
            )
        }
        if (spec.requiresE2ee && (msg.type == MessageType.SOS || msg.type == MessageType.UPDATE)) {
            if (msg.encryptedPayload.isNullOrBlank() || msg.wrappedKeys.isNullOrBlank()) {
                return RoutingDecision(
                    allowForward = false,
                    reason = RoutingDecisionReason.DESTINATION_KEY_NOT_PROVISIONED,
                    explanation = "E2EE envelope missing encrypted payload or wrapped recipient keys"
                )
            }
        }

        // Determine whether this peer is an authorized intended destination under the message policy.
        // CRITICAL: peer.selfDeclaredRole is NEVER trusted here!
        val isAuthorizedDestination = when (policy) {
            DestinationPolicies.AUTHORIZED_HEALTHCARE_RECIPIENT,
            DestinationPolicies.HEALTHCARE_CLUSTER ->
                peer.isAuthorizedEncryptionRecipient && peer.hasVerifiedHealthcareCredential
            DestinationPolicies.E2EE_AUTHORIZED_RECIPIENTS ->
                peer.isAuthorizedEncryptionRecipient
            DestinationPolicies.COMMUNITY_ASSISTANCE ->
                peer.isAuthorizedCommunityHelper || peer.isAuthorizedEncryptionRecipient
            DestinationPolicies.EXIT_GATEWAY ->
                peer.isAuthorizedExitGateway && peer.isAuthorizedEncryptionRecipient
            DestinationPolicies.LOCAL_EMERGENCY_BROADCAST,
            DestinationPolicies.GENERAL_CARRIER_RELAY -> false
            DestinationPolicies.DIRECT_PEER -> true
            else -> false
        }

        if (policy == DestinationPolicies.EXIT_GATEWAY && !spec.allowsGeneralCarrierRelay && !peer.isAuthorizedExitGateway) {
            return RoutingDecision(
                allowForward = false,
                reason = RoutingDecisionReason.GATEWAY_NOT_PROVISIONED,
                explanation = "No authorized exit gateway available in M4"
            )
        }

        // Direct destination delivery ALWAYS takes priority over carrier relay (allowed even in wait phase with budget >= 1)
        if (isAuthorizedDestination) {
            if (ctx.remainingCopyBudget < 1 && msg.type != MessageType.CANCEL) {
                return RoutingDecision(
                    allowForward = false,
                    reason = RoutingDecisionReason.BUDGET_EXHAUSTED,
                    explanation = "No remaining copy budget for destination handoff"
                )
            }
            return RoutingDecision(
                allowForward = true,
                reason = RoutingDecisionReason.AUTHORIZED_DESTINATION,
                copiesToAllocate = 1,
                isDestinationDelivery = true,
                explanation = "Peer is an authorized intended recipient for policy $policy"
            )
        }

        // 10. Non-destination carrier relay checks
        if (!spec.allowsGeneralCarrierRelay) {
            return RoutingDecision(
                allowForward = false,
                reason = RoutingDecisionReason.POLICY_REJECTED,
                explanation = "Policy $policy does not permit forwarding through non-destination carriers"
            )
        }
        if (!peer.carrierEnabled) {
            return RoutingDecision(
                allowForward = false,
                reason = RoutingDecisionReason.CARRIER_NOT_ENABLED,
                explanation = "Peer has not opted into carrier store-and-forward participation"
            )
        }

        // CANCEL always propagates to eligible carriers within hop limit (never starved by SOS copy budget)
        if (msg.type == MessageType.CANCEL) {
            return RoutingDecision(
                allowForward = true,
                reason = RoutingDecisionReason.ELIGIBLE_CARRIER,
                copiesToAllocate = 1,
                isDestinationDelivery = false,
                explanation = "Propagating origin-authenticated CANCEL to eligible trusted carrier"
            )
        }

        // 11. Bounded replication copy budget computation (M4 Section E)
        val copiesToAllocate = when (ctx.strategy) {
            ReplicationStrategy.LEGACY_HOP_FLOOD -> 1
            ReplicationStrategy.SPRAY_AND_WAIT_BINARY -> {
                if (ctx.remainingCopyBudget <= 1) 0 else ctx.remainingCopyBudget / 2
            }
            ReplicationStrategy.SPRAY_AND_WAIT_SOURCE -> {
                if (ctx.remainingCopyBudget <= 1) 0 else 1
            }
        }

        if (copiesToAllocate <= 0) {
            return RoutingDecision(
                allowForward = false,
                reason = RoutingDecisionReason.BUDGET_EXHAUSTED,
                copiesToAllocate = 0,
                isDestinationDelivery = false,
                explanation = "Wait phase reached (remaining copy budget = ${ctx.remainingCopyBudget}); holding for authorized destination only"
            )
        }

        return RoutingDecision(
            allowForward = true,
            reason = RoutingDecisionReason.ELIGIBLE_CARRIER,
            copiesToAllocate = copiesToAllocate,
            isDestinationDelivery = false,
            explanation = "Eligible trusted carrier allocated $copiesToAllocate copy token(s) under ${ctx.strategy.name}"
        )
    }
}
