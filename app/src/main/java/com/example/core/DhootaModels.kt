package com.example.core

import com.example.security.PendingPeerVerification

enum class EmergencyOriginType {
    SELF_SOS,
    BYSTANDER_REPORT
}

enum class EmergencyCategory(val label: String) {
    MEDICAL("Medical"),
    ACCIDENT("Road Accident"),
    FIRE_OR_RESCUE("Fire / Trapped"),
    OTHER("Other Emergency")
}

enum class AffectedPersonIdentity(val label: String) {
    UNKNOWN_UNCONSCIOUS("Unknown / Unconscious"),
    KNOWN_TO_REPORTER("Known to Reporter")
}

enum class AffectedCountRange(val label: String) {
    ONE("1 person"),
    TWO_TO_FIVE("2–5 people"),
    MORE_THAN_FIVE("More than 5 people")
}

enum class LocationSourceKind(val badgeLabel: String) {
    LIVE("LIVE"),
    LAST_KNOWN("LAST KNOWN"),
    USER_PROVIDED("USER-PROVIDED"),
    UNAVAILABLE("UNAVAILABLE")
}

data class BlockedDeliveryReason(
    val code: String,
    val title: String,
    val detail: String
)

enum class CarrierQueueBucket {
    WAITING,
    FORWARDING,
    FAILED,
    DURABLY_HANDED_OFF
}

data class CarrierQueueItemSummary(
    val transferKey: String,
    val sosId: String,
    val targetNodeId: String,
    val bucket: CarrierQueueBucket,
    val rawState: String,
    val attemptCount: Int,
    val failureReason: String?,
    val updatedAtMs: Long
)

data class LocalEmergencyHistoryItem(
    val sosId: String,
    val originType: EmergencyOriginType,
    val categoryLabel: String,
    val statusLabel: String,
    val createdAtMs: Long,
    val lastConfirmedEvent: String,
    val lastConfirmedAtMs: Long?,
    val expiredOrCancelled: Boolean,
    val userProvidedLocationNote: String = ""
)

data class LocationFix(
    val lat: Double,
    val lon: Double,
    val accM: Float,
    val fixTimeMs: Long,
    val live: Boolean
)

data class ConnectedPeer(
    val endpointId: String,
    val nodeId: String,
    val displayName: String,
    val connectedAtMs: Long,
    val authenticated: Boolean = false
)

data class HeldAlert(
    val sosId: String,
    val originNodeId: String,
    val victimName: String,
    val lat: Double?,
    val lon: Double?,
    val accM: Float?,
    val fixTimeMs: Long?,
    val live: Boolean,
    val sentMs: Long,
    val receivedAtMs: Long,
    val hops: Int,
    val dismissedByCarrier: Boolean = false,
    val carrierResponded: Boolean = false,
    val isDebugPreview: Boolean = false,
    /** M2 durable persistence metadata. */
    val messageKey: String = "",
    val persistedLocally: Boolean = false,
    val custodyAckSent: Boolean = false,
    val queuedForwardTargets: Int = 0,
    /** M3 cryptographic origin metadata (preserved across hops without breaking originSignature). */
    val originVerified: Boolean = false,
    val payloadEncryptedForOthers: Boolean = false,
    val eventSeq: Long = 0L,
    val messageId: String = "",
    val wireEnvelope: DhootaMessage? = null,
    /** M4 lifecycle freshness, verified relay trail, and destination policy metadata. */
    val freshnessState: String = "FRESH_CONFIRMED",
    val expiresAtMs: Long? = null,
    val verifiedRelayTrail: List<String> = emptyList(),
    val destinationPolicy: String = "",
    /** M5 bystander distinction & category context. */
    val isBystanderReport: Boolean = false,
    val unverifiedReporterSupply: Boolean = false,
    val categoryLabel: String = ""
) {
    val hasCoordinates: Boolean
        get() = lat != null && lon != null

    fun toForwardMessage(nextHops: Int): DhootaMessage {
        val original = wireEnvelope
        if (original != null) {
            return original.copy(hops = nextHops)
        }
        return DhootaMessage(
            type = MessageType.SOS,
            sosId = sosId,
            senderId = originNodeId,
            name = victimName,
            lat = lat,
            lon = lon,
            accM = accM,
            fixTimeMs = fixTimeMs,
            live = live,
            sentMs = sentMs,
            hops = nextHops
        )
    }
}

enum class SosPhase {
    IDLE,
    COUNTDOWN,
    ACTIVE
}

data class ActiveSosState(
    val sosId: String,
    val phase: SosPhase,
    val countdownSeconds: Int = 5,
    val locationChecked: Boolean = false,
    val locationFix: LocationFix? = null,
    val sentMs: Long? = null,
    /** Targets whose SOS payload attempt is currently PENDING or TRANSPORT_IN_PROGRESS. */
    val pendingNodeIds: Set<String> = emptySet(),
    /** Targets where Nearby reported PayloadTransferUpdate.Status.SUCCESS (NOT durable storage). */
    val transportCompletedNodeIds: Set<String> = emptySet(),
    /** Targets whose transfer attempt failed/canceled/disconnected and is RETRY_ELIGIBLE. */
    val retryEligibleNodeIds: Set<String> = emptySet(),
    /** Targets that returned a matching durable CUSTODY_ACK (verified device key in M3; NOT healthcare responder). */
    val custodyConfirmedNodeIds: Set<String> = emptySet(),
    /** True once the SOS record is durably persisted in local Room storage. */
    val savedLocally: Boolean = false,
    /** Volatile in-memory application receipts (RECEIPT); does NOT confirm durable storage. */
    val receiptSenderIds: Set<String> = emptySet(),
    val goingHelpers: Map<String, String> = emptyMap(), // senderId -> carrier display name
    /** M4 verified PII-free relay trail (node IDs only; populated exclusively from verified hops). */
    val verifiedRelayTrail: List<String> = emptyList(),
    /** M4 durable responder feedback status notes (separate from per-hop CUSTODY_ACK). */
    val responderFeedbackNotes: List<String> = emptyList(),
    /** M4 honest notice when no authorized destination/gateway is available. */
    val deliveryNotConfirmedNote: String? = null,
    /** Monotonic origin event sequence and canonical signed v2 envelope for consistent multi-peer/reconnect sends. */
    val eventSeq: Long = 1L,
    val signedWireEnvelope: DhootaMessage? = null,
    /** M5 SOS/Bystander metadata, location provenance, authorized receipt tracking, and blocked-delivery diagnostics. */
    val originType: EmergencyOriginType = EmergencyOriginType.SELF_SOS,
    val category: EmergencyCategory = EmergencyCategory.MEDICAL,
    val affectedPersonIdentity: AffectedPersonIdentity? = null,
    val affectedCountRange: AffectedCountRange? = null,
    val reporterDescription: String = "",
    val userProvidedLocationNote: String = "",
    val locationUnavailableReason: String? = null,
    val forwardedPeerCount: Int = 0,
    val authorizedRecipientNodeIds: Set<String> = emptySet(),
    val lastConfirmedEvent: String? = null,
    val lastConfirmedAtMs: Long? = null,
    val blockedReasons: List<BlockedDeliveryReason> = emptyList(),
    val expiresAtMs: Long? = null
) {
    val effectiveLocationSource: LocationSourceKind
        get() = when {
            locationFix?.live == true -> LocationSourceKind.LIVE
            locationFix != null -> LocationSourceKind.LAST_KNOWN
            userProvidedLocationNote.isNotBlank() -> LocationSourceKind.USER_PROVIDED
            else -> LocationSourceKind.UNAVAILABLE
        }
    /** Backward-compatible view of targets that have genuinely reached TRANSPORT_COMPLETED. */
    val sentToNodeIds: Set<String>
        get() = transportCompletedNodeIds

    /** Targets whose Nearby payload transfer finished but have NOT yet returned a matching CUSTODY_ACK. */
    val awaitingCustodyNodeIds: Set<String>
        get() = transportCompletedNodeIds - custodyConfirmedNodeIds

    val waitingForNearbyPhone: Boolean
        get() = phase == SosPhase.ACTIVE &&
            pendingNodeIds.isEmpty() &&
            transportCompletedNodeIds.isEmpty() &&
            custodyConfirmedNodeIds.isEmpty() &&
            retryEligibleNodeIds.isEmpty()

    val sendingToNearbyPhone: Boolean
        get() = phase == SosPhase.ACTIVE &&
            pendingNodeIds.isNotEmpty() &&
            transportCompletedNodeIds.isEmpty() &&
            custodyConfirmedNodeIds.isEmpty()

    val transferFailedWillRetry: Boolean
        get() = phase == SosPhase.ACTIVE &&
            transportCompletedNodeIds.isEmpty() &&
            custodyConfirmedNodeIds.isEmpty() &&
            pendingNodeIds.isEmpty() &&
            retryEligibleNodeIds.isNotEmpty()
}

data class RadioReadiness(
    val bluetoothOn: Boolean = false,
    val wifiOn: Boolean = false,
    val locationOn: Boolean = false,
    val hasNearbyPermissions: Boolean = false,
    val hasFineLocation: Boolean = false,
    val hasNotificationPermission: Boolean = false,
    val canUseFullScreenIntent: Boolean = false,
    val isIgnoringBatteryOptimizations: Boolean = false
) {
    val allRadiosReady: Boolean
        get() = bluetoothOn && wifiOn && locationOn
}

data class LaunchDebugInfo(
    val action: String? = null,
    val flags: Int = 0,
    val sourceBounds: String? = null,
    val triggeredSideKey: Boolean = false,
    val timestampMs: Long = 0L
)

data class DhootaAppState(
    val prefsLoaded: Boolean = false,
    val userName: String = "",
    val setupCompleted: Boolean = false,
    val sideKeyModeEnabled: Boolean = false,
    val localNodeId: String = "",
    val carryingEnabled: Boolean = false,
    val nearbyStatusText: String = "Carrying is off",
    val radioReadiness: RadioReadiness = RadioReadiness(),
    val connectedPeers: List<ConnectedPeer> = emptyList(),
    val heldAlerts: List<HeldAlert> = emptyList(),
    val ownSos: ActiveSosState? = null,
    val activeAlertSosId: String? = null,
    val lastLaunchDebug: LaunchDebugInfo? = null,
    val localStorageError: String? = null,
    val pendingOutboxCount: Int = 0,
    val pendingCustodyAckCount: Int = 0,
    /** M3 device identity & peer authentication state. */
    val deviceFingerprint: String = "",
    val identityError: String? = null,
    val pendingPeerVerifications: List<PendingPeerVerification> = emptyList(),
    val trustedPeerCount: Int = 0,
    /** M4 expired/quarantined alert count and verified relay trails by sosId. */
    val expiredOrQuarantinedCount: Int = 0,
    val verifiedRelayTrailsBySos: Map<String, List<String>> = emptyMap(),
    /** M5 explicit Carrier consent, FGS liveness, forwarding queue summary, and local SOS history. */
    val carrierOptedIn: Boolean = false,
    val carrierServiceRunning: Boolean = false,
    val carrierQueueItems: List<CarrierQueueItemSummary> = emptyList(),
    val myLocalEmergencyHistory: List<LocalEmergencyHistoryItem> = emptyList(),
    val lastBystanderDuplicateBlocked: Boolean = false,
    val requestedPermissionScopes: Set<String> = emptySet(),
    val carrierBlockedReasons: List<BlockedDeliveryReason> = emptyList()
)
