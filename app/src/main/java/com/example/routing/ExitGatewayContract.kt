package com.example.routing

/**
 * Unprovisioned Exit Gateway preparation interface (M4 Section M).
 *
 * Architectural boundary:
 * - Prepares a clean, auditable contract for a future authorized gateway milestone.
 * - Performs ZERO live external HTTP, SMS, cellular, 112, or 108 transmissions in M4.
 * - Always fails closed with [GatewaySubmissionResult.DisabledInCurrentMilestone].
 */
data class ExitGatewayConfig(
    val enabled: Boolean = false,
    val externalDispatchAllowed: Boolean = false,
    val provisionedGatewayNodeId: String? = null
)

data class GatewaySubmissionRequest(
    val sosId: String,
    val messageId: String,
    val originNodeId: String,
    val destinationPolicy: String,
    val signedEnvelopeJson: String,
    val createdAtMs: Long
)

sealed class GatewaySubmissionResult {
    data class DisabledInCurrentMilestone(val reason: String) : GatewaySubmissionResult()
    data class RejectedPolicy(val reason: String) : GatewaySubmissionResult()
    data class AcceptedPendingExternalDispatch(val receiptId: String) : GatewaySubmissionResult()
    data class FailedTransient(val reason: String) : GatewaySubmissionResult()
}

interface ExitGatewayTransport {
    val config: ExitGatewayConfig
    suspend fun submitEncryptedEnvelope(request: GatewaySubmissionRequest): GatewaySubmissionResult
}

/**
 * Default M4 implementation: strictly unprovisioned and performs ZERO external transmission.
 */
class UnprovisionedExitGatewayStub(
    override val config: ExitGatewayConfig = ExitGatewayConfig(
        enabled = false,
        externalDispatchAllowed = false,
        provisionedGatewayNodeId = null
    )
) : ExitGatewayTransport {
    override suspend fun submitEncryptedEnvelope(
        request: GatewaySubmissionRequest
    ): GatewaySubmissionResult {
        return GatewaySubmissionResult.DisabledInCurrentMilestone(
            "Exit gateway is unprovisioned in M4; zero external network, SMS, 112, or 108 dispatch performed"
        )
    }
}
