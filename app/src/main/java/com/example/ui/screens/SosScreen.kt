package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Sos
import androidx.compose.material.icons.filled.VolunteerActivism
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.core.ActiveSosState
import com.example.core.EmergencyOriginType
import com.example.core.LocationSourceKind
import com.example.core.SosPhase
import com.example.ui.theme.AppBackground
import com.example.ui.theme.CarrierTeal
import com.example.ui.theme.DeepNavy
import com.example.ui.theme.EmergencyRed
import com.example.ui.theme.EmergencyRedContainer
import com.example.ui.theme.MonoMediumStyle
import com.example.ui.theme.OnEmergencyRed
import com.example.ui.theme.OnEmergencyRedContainer
import com.example.ui.theme.OnSuccessContainer
import com.example.ui.theme.OnWarningContainer
import com.example.ui.theme.OutlineHairline
import com.example.ui.theme.RedditMonoFamily
import com.example.ui.theme.SuccessContainer
import com.example.ui.theme.SuccessGreen
import com.example.ui.theme.SurfaceLowest
import com.example.ui.theme.WarningAmber
import com.example.ui.theme.WarningContainer
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun SosScreen(
    ownSos: ActiveSosState?,
    connectedPeerCount: Int,
    onStartCountdown: () -> Unit,
    onCountdownTick: (Int) -> Unit,
    onAbortCountdown: () -> Unit,
    onTriggerSendNow: () -> Unit,
    onCancelActiveSos: () -> Unit,
    onBack: () -> Unit,
    showBackButton: Boolean = true,
    localStorageError: String? = null,
    modifier: Modifier = Modifier
) {
    var sendingInProgress by remember { mutableStateOf(false) }
    val timeFormatter = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }

    // 5-second countdown ticker when in COUNTDOWN phase
    LaunchedEffect(ownSos?.sosId, ownSos?.phase) {
        if (ownSos?.phase == SosPhase.COUNTDOWN) {
            sendingInProgress = false
            for (remaining in ownSos.countdownSeconds downTo 1) {
                onCountdownTick(remaining)
                delay(1_000L)
            }
            onCountdownTick(0)
            sendingInProgress = true
            onTriggerSendNow()
        } else if (ownSos?.phase == SosPhase.ACTIVE) {
            sendingInProgress = false
        }
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = AppBackground,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            Surface(color = SurfaceLowest, modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.windowInsetsPadding(WindowInsets.statusBars)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (showBackButton) {
                            IconButton(
                                onClick = onBack,
                                modifier = Modifier.testTag("sos_back_button")
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                    contentDescription = "Back to Home",
                                    tint = DeepNavy
                                )
                            }
                        } else {
                            Spacer(modifier = Modifier.width(12.dp))
                        }
                        Text(
                            text = "Emergency SOS",
                            style = MaterialTheme.typography.titleLarge,
                            color = DeepNavy
                        )
                    }
                    HorizontalDivider(color = OutlineHairline)
                }
            }
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .windowInsetsPadding(WindowInsets.navigationBars)
                .verticalScroll(rememberScrollState())
                .padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(20.dp)
        ) {
            when {
                ownSos == null || ownSos.phase == SosPhase.IDLE -> {
                    Spacer(modifier = Modifier.height(24.dp))
                    Text(
                        text = "Need urgent help nearby?",
                        style = MaterialTheme.typography.headlineLarge,
                        color = DeepNavy,
                        textAlign = TextAlign.Center
                    )
                    Text(
                        text = "Pressing SEND SOS starts a 5-second countdown before broadcasting your name and location to nearby phones offline.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )

                    Spacer(modifier = Modifier.height(12.dp))

                    Button(
                        onClick = onStartCountdown,
                        shape = CircleShape,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = EmergencyRed,
                            contentColor = OnEmergencyRed
                        ),
                        modifier = Modifier
                            .size(210.dp)
                            .testTag("sos_send_button")
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Icon(
                                imageVector = Icons.Filled.Sos,
                                contentDescription = null,
                                modifier = Modifier.size(48.dp)
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = "SEND SOS",
                                style = MaterialTheme.typography.headlineMedium,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }

                    Text(
                        text = if (connectedPeerCount > 0) {
                            "$connectedPeerCount nearby phone${if (connectedPeerCount == 1) "" else "s"} currently connected."
                        } else {
                            "No nearby phones connected yet — your SOS will send automatically as soon as one comes in range."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                }

                ownSos.phase == SosPhase.COUNTDOWN -> {
                    Spacer(modifier = Modifier.height(16.dp))
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = EmergencyRedContainer
                    ) {
                        Text(
                            text = if (sendingInProgress) "PREPARING LOCATION…" else "SENDING SOS IN",
                            style = MaterialTheme.typography.labelLarge,
                            color = EmergencyRed,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                        )
                    }

                    Box(
                        modifier = Modifier
                            .size(180.dp)
                            .background(EmergencyRed, CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = ownSos.countdownSeconds.toString(),
                            fontFamily = RedditMonoFamily,
                            fontSize = 72.sp,
                            fontWeight = FontWeight.Bold,
                            color = OnEmergencyRed,
                            modifier = Modifier.testTag("sos_countdown_number")
                        )
                    }

                    Text(
                        text = "Your name and best available GPS location will be broadcast to nearby DHOOTA phones.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )

                    Button(
                        onClick = onAbortCountdown,
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = DeepNavy,
                            contentColor = MaterialTheme.colorScheme.onPrimary
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(60.dp)
                            .testTag("sos_countdown_cancel_button")
                    ) {
                        Text(
                            text = "CANCEL",
                            style = MaterialTheme.typography.titleLarge
                        )
                    }

                    OutlinedButton(
                        onClick = {
                            if (!sendingInProgress) {
                                sendingInProgress = true
                                onTriggerSendNow()
                            }
                        },
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, EmergencyRed),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(50.dp)
                            .testTag("sos_countdown_send_now_button")
                    ) {
                        Text(
                            text = "Send now",
                            style = MaterialTheme.typography.titleMedium,
                            color = EmergencyRed
                        )
                    }
                }

                ownSos.phase == SosPhase.ACTIVE -> {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = EmergencyRed,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("sos_active_banner")
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = if (ownSos.originType == EmergencyOriginType.BYSTANDER_REPORT) {
                                    "BYSTANDER SOS ACTIVE · ${ownSos.category.label}"
                                } else {
                                    "SOS ACTIVE · ${ownSos.category.label}"
                                },
                                style = MaterialTheme.typography.headlineMedium,
                                color = OnEmergencyRed
                            )
                            if (ownSos.originType == EmergencyOriginType.BYSTANDER_REPORT) {
                                Text(
                                    text = "Bystander-reported emergency · Supplied by unverified reporter (you are kept separate from victim).",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = OnEmergencyRed,
                                    modifier = Modifier.testTag("sos_bystander_origin_badge")
                                )
                            }
                            Text(
                                text = "Location updates broadcast automatically every 15 seconds while active.",
                                style = MaterialTheme.typography.bodySmall,
                                color = OnEmergencyRed.copy(alpha = 0.9f)
                            )
                        }
                    }

                    // Live status list — ONLY things that genuinely happened
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = SurfaceLowest,
                        border = BorderStroke(1.dp, OutlineHairline),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Text(
                                text = "Live status",
                                style = MaterialTheme.typography.titleMedium,
                                color = DeepNavy
                            )

                            // 1. Location provenance status (LIVE, LAST KNOWN, USER-PROVIDED, or UNAVAILABLE)
                            val fix = ownSos.locationFix
                            when (ownSos.effectiveLocationSource) {
                                LocationSourceKind.LIVE, LocationSourceKind.LAST_KNOWN -> {
                                    val mode = ownSos.effectiveLocationSource.badgeLabel
                                    val nonNullFix = fix!!
                                    StatusTimelineRow(
                                        icon = Icons.Filled.LocationOn,
                                        tint = SuccessGreen,
                                        title = "Location found ($mode)",
                                        subtitle = String.format(
                                            Locale.US,
                                            "%.5f, %.5f (±%.0f m) · Fix %s",
                                            nonNullFix.lat,
                                            nonNullFix.lon,
                                            nonNullFix.accM,
                                            timeFormatter.format(Date(nonNullFix.fixTimeMs))
                                        ),
                                        monospaceSubtitle = true,
                                        testTag = "sos_status_location"
                                    )
                                }
                                LocationSourceKind.USER_PROVIDED -> {
                                    StatusTimelineRow(
                                        icon = Icons.Filled.LocationOn,
                                        tint = WarningAmber,
                                        title = "Location found (USER-PROVIDED)",
                                        subtitle = ownSos.userProvidedLocationNote,
                                        testTag = "sos_status_location"
                                    )
                                }
                                LocationSourceKind.UNAVAILABLE -> {
                                    StatusTimelineRow(
                                        icon = Icons.Filled.LocationOn,
                                        tint = WarningAmber,
                                        title = "Location unavailable",
                                        subtitle = ownSos.locationUnavailableReason
                                            ?: "SOS sent without coordinates; retrying every 15 seconds.",
                                        testTag = "sos_status_location"
                                    )
                                }
                            }

                            HorizontalDivider(color = OutlineHairline)

                            if (localStorageError != null) {
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = WarningContainer,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("sos_storage_error_banner")
                                ) {
                                    Text(
                                        text = "Local storage warning: $localStorageError",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = OnWarningContainer,
                                        modifier = Modifier.padding(10.dp)
                                    )
                                }
                                HorizontalDivider(color = OutlineHairline)
                            }

                            if (ownSos.savedLocally) {
                                StatusTimelineRow(
                                    icon = Icons.Filled.CheckCircle,
                                    tint = CarrierTeal,
                                    title = "Saved on this phone",
                                    subtitle = "Encrypted locally on this device (survives restart) — local creation does not confirm delivery to another person.",
                                    testTag = "sos_status_local_storage"
                                )
                                HorizontalDivider(color = OutlineHairline)
                            }

                            if (connectedPeerCount > 0) {
                                StatusTimelineRow(
                                    icon = Icons.Filled.CheckCircle,
                                    tint = CarrierTeal,
                                    title = "Nearby connection established ($connectedPeerCount peer${if (connectedPeerCount == 1) "" else "s"})",
                                    subtitle = "Direct offline radio link active with nearby DHOOTA peer.",
                                    testTag = "sos_status_connection"
                                )
                                HorizontalDivider(color = OutlineHairline)
                            }

                            // 2. Accurate transport delivery status (distinct from durable custody)
                            when {
                                ownSos.waitingForNearbyPhone -> {
                                    StatusTimelineRow(
                                        icon = Icons.Filled.Schedule,
                                        tint = WarningAmber,
                                        title = "Waiting for a nearby phone",
                                        subtitle = "Queued for forwarding — will transmit automatically as soon as another phone connects.",
                                        testTag = "sos_status_delivery"
                                    )
                                }

                                ownSos.transportCompletedNodeIds.isNotEmpty() -> {
                                    val n = ownSos.transportCompletedNodeIds.size
                                    val sentAt = ownSos.sentMs?.let { timeFormatter.format(Date(it)) }.orEmpty()
                                    val awaitingCustody = ownSos.awaitingCustodyNodeIds.isNotEmpty()
                                    val extra = buildString {
                                        if (awaitingCustody) {
                                            append("Transport transfer completed — awaiting custody acknowledgement")
                                        } else {
                                            append("Transport transfer completed")
                                        }
                                        if (sentAt.isNotBlank()) append(" ($sentAt)")
                                        if (ownSos.pendingNodeIds.isNotEmpty()) {
                                            append(" · Sending to ${ownSos.pendingNodeIds.size} more")
                                        }
                                        if (ownSos.retryEligibleNodeIds.isNotEmpty()) {
                                            append(" · ${ownSos.retryEligibleNodeIds.size} failed, will retry")
                                        }
                                    }
                                    StatusTimelineRow(
                                        icon = Icons.Filled.CheckCircle,
                                        tint = CarrierTeal,
                                        title = if (n == 1) {
                                            "Transfer completed (1 nearby phone)"
                                        } else {
                                            "Transfer completed ($n nearby phones)"
                                        },
                                        subtitle = extra,
                                        testTag = "sos_status_delivery"
                                    )
                                }

                                ownSos.sendingToNearbyPhone -> {
                                    val p = ownSos.pendingNodeIds.size
                                    StatusTimelineRow(
                                        icon = Icons.Filled.Schedule,
                                        tint = CarrierTeal,
                                        title = if (p == 1) "Sending to nearby phone" else "Sending to $p nearby phones",
                                        subtitle = "Nearby payload transfer in progress — waiting for transfer confirmation.",
                                        testTag = "sos_status_delivery"
                                    )
                                }

                                else -> {
                                    StatusTimelineRow(
                                        icon = Icons.Filled.Schedule,
                                        tint = WarningAmber,
                                        title = "Transfer failed — will retry",
                                        subtitle = "Will retry automatically when a nearby connection is ready.",
                                        testTag = "sos_status_delivery"
                                    )
                                }
                            }

                            // 3. Durable application-level custody acknowledgement (M2/M5-B)
                            if (ownSos.custodyConfirmedNodeIds.isNotEmpty()) {
                                HorizontalDivider(color = OutlineHairline)
                                val c = ownSos.custodyConfirmedNodeIds.size
                                val peerIds = ownSos.custodyConfirmedNodeIds.sorted().joinToString(", ")
                                StatusTimelineRow(
                                    icon = Icons.Filled.CheckCircle,
                                    tint = SuccessGreen,
                                    title = if (c == 1) {
                                        "Custody acknowledgement received (1 nearby phone)"
                                    } else {
                                        "Custody acknowledgement received ($c nearby phones)"
                                    },
                                    subtitle = "Stored by nearby app (unauthenticated peer) — not a healthcare responder",
                                    testTag = "sos_status_custody"
                                )
                                Text(
                                    text = "Custody peer IDs: $peerIds",
                                    style = MonoMediumStyle,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier
                                        .padding(start = 32.dp)
                                        .testTag("sos_status_custody_peers")
                                )
                            }

                            // 3b. Explicitly authorized recipient receipt (ONLY when verified from an authorized destination key)
                            if (ownSos.authorizedRecipientNodeIds.isNotEmpty()) {
                                HorizontalDivider(color = OutlineHairline)
                                StatusTimelineRow(
                                    icon = Icons.Filled.CheckCircle,
                                    tint = SuccessGreen,
                                    title = "Received by authorized recipient (${ownSos.authorizedRecipientNodeIds.size})",
                                    subtitle = "Verified recipient peer(s): ${ownSos.authorizedRecipientNodeIds.sorted().joinToString(", ")}",
                                    testTag = "sos_status_authorized_recipient"
                                )
                            }

                            // 4. Volatile application receipts (in-memory only; NOT durable storage)
                            if (ownSos.receiptSenderIds.isNotEmpty()) {
                                HorizontalDivider(color = OutlineHairline)
                                val count = ownSos.receiptSenderIds.size
                                StatusTimelineRow(
                                    icon = Icons.Filled.CheckCircle,
                                    tint = SuccessGreen,
                                    title = if (count == 1) {
                                        "Received by 1 nearby phone"
                                    } else {
                                        "Received by $count nearby phones"
                                    },
                                    subtitle = "Received by the nearby app — storage not yet confirmed",
                                    testTag = "sos_status_receipts"
                                )
                            }

                            // 5. Verified relay trail (PII-free node IDs, populated ONLY from verified hops)
                            if (ownSos.verifiedRelayTrail.isNotEmpty()) {
                                HorizontalDivider(color = OutlineHairline)
                                StatusTimelineRow(
                                    icon = Icons.Filled.CheckCircle,
                                    tint = CarrierTeal,
                                    title = "Verified relay path",
                                    subtitle = ownSos.verifiedRelayTrail.joinToString(" -> "),
                                    monospaceSubtitle = true,
                                    testTag = "sos_status_relay_trail"
                                )
                            }

                            // 6. Truthful destination availability notice when no healthcare/gateway destination is confirmed
                            if (ownSos.deliveryNotConfirmedNote != null) {
                                HorizontalDivider(color = OutlineHairline)
                                StatusTimelineRow(
                                    icon = Icons.Filled.Schedule,
                                    tint = WarningAmber,
                                    title = "Destination delivery not confirmed",
                                    subtitle = ownSos.deliveryNotConfirmedNote,
                                    testTag = "sos_status_delivery_unconfirmed"
                                )
                            }

                            // 7. Peer-reported responder feedback (strictly separate from custody ACK; never promises verified medical arrival)
                            if (ownSos.goingHelpers.isNotEmpty()) {
                                HorizontalDivider(color = OutlineHairline)
                                ownSos.goingHelpers.entries.forEach { (senderId, helperName) ->
                                    Surface(
                                        shape = RoundedCornerShape(12.dp),
                                        color = SuccessContainer,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .testTag("sos_status_going_$senderId")
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(12.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Filled.VolunteerActivism,
                                                contentDescription = null,
                                                tint = OnSuccessContainer,
                                                modifier = Modifier.size(20.dp)
                                            )
                                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                                Text(
                                                    text = "Peer responded: $helperName",
                                                    style = MaterialTheme.typography.titleMedium,
                                                    color = OnSuccessContainer
                                                )
                                                Text(
                                                    text = "Reported heading over — arrival & healthcare role unverified",
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = OnSuccessContainer
                                                )
                                            }
                                        }
                                    }
                                }
                            }

                            if (ownSos.responderFeedbackNotes.isNotEmpty()) {
                                HorizontalDivider(color = OutlineHairline)
                                ownSos.responderFeedbackNotes.forEachIndexed { idx, note ->
                                    StatusTimelineRow(
                                        icon = Icons.Filled.VolunteerActivism,
                                        tint = SuccessGreen,
                                        title = "Responder feedback",
                                        subtitle = note,
                                        testTag = "sos_status_feedback_$idx"
                                    )
                                }
                            }

                            if (ownSos.lastConfirmedEvent != null) {
                                HorizontalDivider(color = OutlineHairline)
                                val confirmedAtText = ownSos.lastConfirmedAtMs?.let {
                                    " (${timeFormatter.format(Date(it))})"
                                }.orEmpty()
                                StatusTimelineRow(
                                    icon = Icons.Filled.CheckCircle,
                                    tint = CarrierTeal,
                                    title = "Last confirmed event",
                                    subtitle = "${ownSos.lastConfirmedEvent}$confirmedAtText",
                                    testTag = "sos_last_confirmed_event"
                                )
                            }
                        }
                    }

                    // Honest explanation when delivery is blocked (never conflated with Delivered)
                    if (ownSos.blockedReasons.isNotEmpty()) {
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = WarningContainer,
                            border = BorderStroke(1.dp, WarningAmber.copy(alpha = 0.5f)),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("sos_blocked_reasons_card")
                        ) {
                            Column(
                                modifier = Modifier.padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = "Why full delivery is not confirmed yet",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = OnWarningContainer
                                )
                                ownSos.blockedReasons.forEach { reason ->
                                    Text(
                                        text = "• ${reason.title}: ${reason.detail}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = OnWarningContainer,
                                        modifier = Modifier.testTag("sos_blocked_${reason.code}")
                                    )
                                }
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(8.dp))

                    Button(
                        onClick = onCancelActiveSos,
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = DeepNavy,
                            contentColor = MaterialTheme.colorScheme.onPrimary
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(54.dp)
                            .testTag("sos_cancel_active_button")
                    ) {
                        Text(
                            text = "I'm safe - cancel SOS",
                            style = MaterialTheme.typography.titleMedium
                        )
                    }
                    Text(
                        text = "Cancelling saves locally right away and propagates cancellation to nearby peers as they connect.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                }
            }
        }
    }
}

@Composable
private fun StatusTimelineRow(
    icon: ImageVector,
    tint: Color,
    title: String,
    subtitle: String,
    monospaceSubtitle: Boolean = false,
    testTag: String
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .testTag(testTag),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier
                .padding(top = 2.dp)
                .size(20.dp)
        )
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = DeepNavy
            )
            Text(
                text = subtitle,
                style = if (monospaceSubtitle) MonoMediumStyle else MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
