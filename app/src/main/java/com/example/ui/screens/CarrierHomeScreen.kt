package com.example.ui.screens

import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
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
import androidx.compose.material.icons.filled.BluetoothConnected
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.material.icons.filled.Sos
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.core.CarrierQueueBucket
import com.example.core.DhootaAppState
import com.example.core.HeldAlert
import com.example.core.RadarMath
import com.example.service.PermissionAndRadioHelper
import com.example.ui.theme.AppBackground
import com.example.ui.theme.CarrierTeal
import com.example.ui.theme.CarrierTealContainer
import com.example.ui.theme.DeepNavy
import com.example.ui.theme.EmergencyRed
import com.example.ui.theme.EmergencyRedContainer
import com.example.ui.theme.MonoMediumStyle
import com.example.ui.theme.MonoSmallStyle
import com.example.ui.theme.OnCarrierTeal
import com.example.ui.theme.OnCarrierTealContainer
import com.example.ui.theme.OnEmergencyRed
import com.example.ui.theme.OnEmergencyRedContainer
import com.example.ui.theme.OnSuccessContainer
import com.example.ui.theme.OnWarningContainer
import com.example.ui.theme.OutlineHairline
import com.example.ui.theme.OutlinePrimary
import com.example.ui.theme.SuccessContainer
import com.example.ui.theme.SurfaceHigh
import com.example.ui.theme.SurfaceLow
import com.example.ui.theme.SurfaceLowest
import com.example.ui.theme.WarningContainer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun CarrierHomeScreen(
    state: DhootaAppState,
    onToggleCarrying: (Boolean) -> Unit,
    onUpdateUserName: (String) -> Unit,
    onToggleSideKeyMode: (Boolean) -> Unit,
    onOpenSos: () -> Unit,
    onOpenAlert: (String) -> Unit,
    onRefreshReadiness: () -> Unit,
    onPreviewIncomingSos: () -> Unit = {},
    onConfirmPeerVerification: (String) -> Unit = {},
    onRejectPeerVerification: (String) -> Unit = {},
    onPermissionRequested: (String) -> Unit = {},
    onOpenAppSettings: () -> Unit = {},
    onOpenBystanderReport: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var showEditNameDialog by remember { mutableStateOf(false) }

    val settingsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { onRefreshReadiness() }

    val nearbyPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) {
        onRefreshReadiness()
        if (PermissionAndRadioHelper.hasNearbyPermissions(context)) {
            onToggleCarrying(true)
        }
    }

    val timeFormatter = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = AppBackground,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            // Stitch Carrier Home Header
            Surface(
                color = SurfaceLowest,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.windowInsetsPadding(WindowInsets.statusBars)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "DHOOTA",
                                style = MaterialTheme.typography.titleLarge,
                                color = DeepNavy,
                                modifier = Modifier.testTag("home_title_dhoota")
                            )
                            Surface(
                                shape = RoundedCornerShape(999.dp),
                                color = SurfaceLow,
                                modifier = Modifier
                                    .padding(top = 4.dp)
                                    .testTag("home_name_chip")
                                    .clickable { showEditNameDialog = true }
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = state.userName.ifBlank { "Set optional name" },
                                        style = MaterialTheme.typography.labelMedium,
                                        color = CarrierTeal,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Icon(
                                        imageVector = Icons.Filled.Edit,
                                        contentDescription = "Edit name",
                                        tint = CarrierTeal,
                                        modifier = Modifier.size(12.dp)
                                    )
                                }
                            }
                        }

                        Spacer(modifier = Modifier.width(12.dp))

                        // Always-accessible emergency pill from Stitch code.html
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = EmergencyRed,
                            modifier = Modifier
                                .defaultMinSize(minHeight = 48.dp)
                                .testTag("home_header_sos_button")
                                .clickable(onClick = onOpenSos)
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Sos,
                                    contentDescription = null,
                                    tint = OnEmergencyRed,
                                    modifier = Modifier.size(18.dp)
                                )
                                Text(
                                    text = "I NEED HELP",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = OnEmergencyRed
                                )
                            }
                        }
                    }
                    HorizontalDivider(color = OutlineHairline)
                }
            }
        },
        bottomBar = {
            // Stitch Carrier Home Footer
            Surface(
                color = SurfaceLowest,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.windowInsetsPadding(WindowInsets.navigationBars)) {
                    HorizontalDivider(color = OutlineHairline)
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp)
                    ) {
                        Button(
                            onClick = onOpenSos,
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = EmergencyRedContainer,
                                contentColor = OnEmergencyRedContainer
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .testTag("home_footer_sos_button")
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Sos,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "Switch to SOS Mode",
                                style = MaterialTheme.typography.labelLarge
                            )
                        }
                    }
                }
            }
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Local storage/encryption error surface (never silently hides key invalidation or DB failure)
            if (state.localStorageError != null) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = WarningContainer,
                    border = BorderStroke(1.dp, OnWarningContainer.copy(alpha = 0.35f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("home_storage_error_banner")
                ) {
                    Text(
                        text = "Local storage notice: ${state.localStorageError}",
                        style = MaterialTheme.typography.bodySmall,
                        color = OnWarningContainer,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }

            // M3 device identity error notice (fail-closed key invalidation / mismatch surface)
            if (state.identityError != null) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = EmergencyRedContainer,
                    border = BorderStroke(1.dp, EmergencyRed),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("home_identity_error_banner")
                ) {
                    Text(
                        text = "Device security notice: ${state.identityError}",
                        style = MaterialTheme.typography.bodySmall,
                        color = OnEmergencyRedContainer,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }

            // M3 explicit first-contact Nearby peer verification card (never auto-trusts unknown peers)
            state.pendingPeerVerifications.forEach { pending ->
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = SurfaceLowest,
                    border = BorderStroke(1.dp, CarrierTeal),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("peer_verify_card_${pending.endpointId}")
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "Verify nearby device",
                            style = MaterialTheme.typography.titleMedium,
                            color = DeepNavy
                        )
                        Text(
                            text = "Code: ${pending.authenticationDigits}",
                            style = MonoMediumStyle,
                            color = CarrierTeal,
                            modifier = Modifier.testTag("peer_verify_code_${pending.endpointId}")
                        )
                        Text(
                            text = "Confirm this code matches the other phone before connecting. This verifies the device link only — not healthcare credentials.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                onClick = { onRejectPeerVerification(pending.endpointId) },
                                modifier = Modifier
                                    .weight(1f)
                                    .defaultMinSize(minHeight = 48.dp)
                                    .testTag("peer_verify_reject_${pending.endpointId}")
                            ) {
                                Text("Reject")
                            }
                            Button(
                                onClick = { onConfirmPeerVerification(pending.endpointId) },
                                colors = ButtonDefaults.buttonColors(containerColor = CarrierTeal),
                                modifier = Modifier
                                    .weight(1f)
                                    .defaultMinSize(minHeight = 48.dp)
                                    .testTag("peer_verify_confirm_${pending.endpointId}")
                            ) {
                                Text("Confirm match", color = OnCarrierTeal)
                            }
                        }
                    }
                }
            }

            // 1. Active own SOS banner if victim SOS is currently running
            val activeSos = state.ownSos
            if (activeSos != null) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = EmergencyRedContainer,
                    border = BorderStroke(1.dp, EmergencyRed),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("home_active_sos_banner")
                        .clickable(onClick = onOpenSos)
                ) {
                    Row(
                        modifier = Modifier.padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Your SOS is active",
                                style = MaterialTheme.typography.titleMedium,
                                color = EmergencyRed
                            )
                            Text(
                                text = "Tap to view live delivery status or cancel",
                                style = MaterialTheme.typography.bodySmall,
                                color = OnEmergencyRedContainer
                            )
                        }
                        Icon(
                            imageVector = Icons.Filled.Sos,
                            contentDescription = "Open active SOS",
                            tint = EmergencyRed,
                            modifier = Modifier.size(24.dp)
                        )
                    }
                }
            }

            // 2. Carrying Switch Card (from Stitch code.html) + Plain-Language Nearby Status (all builds)
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = SurfaceLowest,
                border = BorderStroke(1.dp, OutlineHairline),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(10.dp)
                                        .clip(CircleShape)
                                        .background(if (state.carryingEnabled) CarrierTeal else OutlinePrimary)
                                )
                                Text(
                                    text = if (state.carryingEnabled) "Carrying Enabled" else "Carrying Off",
                                    style = MaterialTheme.typography.titleLarge,
                                    color = DeepNavy
                                )
                            }
                            Text(
                                text = if (state.carryingEnabled) {
                                    "Voluntary relay ON · Cannot decrypt private medical/victim payloads"
                                } else {
                                    "Opt in to store & relay encrypted SOS packets for nearby peers"
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Switch(
                            checked = state.carryingEnabled,
                            onCheckedChange = { wantOn ->
                                if (wantOn && !state.radioReadiness.hasNearbyPermissions) {
                                    onPermissionRequested("nearby")
                                    nearbyPermLauncher.launch(PermissionAndRadioHelper.nearbyRadioPermissions())
                                } else {
                                    onToggleCarrying(wantOn)
                                }
                            },
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = OnCarrierTeal,
                                checkedTrackColor = CarrierTeal,
                                uncheckedThumbColor = SurfaceLowest,
                                uncheckedTrackColor = SurfaceHigh
                            ),
                            modifier = Modifier.testTag("home_carrying_switch")
                        )
                    }

                    HorizontalDivider(color = OutlineHairline)

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Carrier service",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = if (state.carrierServiceRunning) CarrierTealContainer else SurfaceHigh
                        ) {
                            Text(
                                text = if (state.carrierServiceRunning) "Running" else "Stopped",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (state.carrierServiceRunning) OnCarrierTealContainer else DeepNavy,
                                modifier = Modifier
                                    .padding(horizontal = 10.dp, vertical = 4.dp)
                                    .testTag("home_service_status_badge")
                            )
                        }
                    }

                    if (!state.carryingEnabled && (state.heldAlerts.isNotEmpty() || state.pendingOutboxCount > 0)) {
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = WarningContainer,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("home_paused_custody_notice")
                        ) {
                            Text(
                                text = "Carrying paused — ${state.heldAlerts.size} alert(s) and ${state.pendingOutboxCount} pending forwarding task(s) remain safely stored locally.",
                                style = MaterialTheme.typography.bodySmall,
                                color = OnWarningContainer,
                                modifier = Modifier.padding(10.dp)
                            )
                        }
                    }

                    Text(
                        text = "Role note: Being a Carrier does NOT grant healthcare responder credentials. A carrier handoff confirms nearby storage, not final emergency resolution.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    HorizontalDivider(color = OutlineHairline)

                    // Plain-language Nearby status shown in ALL builds
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Nearby status",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = state.nearbyStatusText,
                            style = MaterialTheme.typography.bodySmall,
                            color = DeepNavy,
                            modifier = Modifier.testTag("home_nearby_status")
                        )
                    }

                    if (!state.radioReadiness.hasNearbyPermissions) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            OutlinedButton(
                                onClick = {
                                    onPermissionRequested("nearby")
                                    nearbyPermLauncher.launch(PermissionAndRadioHelper.nearbyRadioPermissions())
                                },
                                shape = RoundedCornerShape(8.dp),
                                border = BorderStroke(1.dp, CarrierTeal),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .testTag("home_grant_nearby_button")
                            ) {
                                Text("Grant Nearby permissions", color = CarrierTeal)
                            }
                            if ("nearby" in state.requestedPermissionScopes) {
                                OutlinedButton(
                                    onClick = onOpenAppSettings,
                                    shape = RoundedCornerShape(8.dp),
                                    modifier = Modifier
                                        .height(48.dp)
                                        .testTag("home_open_settings_button")
                                ) {
                                    Text("App Settings")
                                }
                            }
                        }
                    }
                }
            }

            // 3. Radio Readiness Card (Bluetooth, Wi-Fi, Location)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Radio readiness",
                    style = MaterialTheme.typography.titleMedium,
                    color = DeepNavy,
                    modifier = Modifier.padding(horizontal = 4.dp)
                )
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = SurfaceLowest,
                    border = BorderStroke(1.dp, OutlineHairline),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column {
                        RadioRow(
                            icon = Icons.Filled.BluetoothConnected,
                            label = "Bluetooth",
                            isReady = state.radioReadiness.bluetoothOn,
                            buttonTestTag = "radio_turn_on_bluetooth",
                            onTurnOn = {
                                runCatching {
                                    settingsLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
                                }
                            }
                        )
                        HorizontalDivider(color = OutlineHairline)
                        RadioRow(
                            icon = Icons.Filled.Wifi,
                            label = "Wi-Fi",
                            isReady = state.radioReadiness.wifiOn,
                            buttonTestTag = "radio_turn_on_wifi",
                            onTurnOn = {
                                val panelIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                                    Intent(Settings.Panel.ACTION_WIFI)
                                } else {
                                    Intent(Settings.ACTION_WIFI_SETTINGS)
                                }
                                runCatching { settingsLauncher.launch(panelIntent) }
                                    .onFailure {
                                        runCatching { settingsLauncher.launch(Intent(Settings.ACTION_WIFI_SETTINGS)) }
                                    }
                            }
                        )
                        HorizontalDivider(color = OutlineHairline)
                        RadioRow(
                            icon = Icons.Filled.LocationOn,
                            label = "Location services",
                            isReady = state.radioReadiness.locationOn,
                            buttonTestTag = "radio_turn_on_location",
                            onTurnOn = {
                                runCatching {
                                    settingsLauncher.launch(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                                }
                            }
                        )
                    }
                }
            }

            // 4. Nearby Devices (real connected endpoints only — no fake signal/distance)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Nearby devices",
                        style = MaterialTheme.typography.titleMedium,
                        color = DeepNavy
                    )
                    Text(
                        text = "${state.connectedPeers.size} connected",
                        style = MaterialTheme.typography.labelMedium,
                        color = CarrierTeal
                    )
                }

                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = SurfaceLowest,
                    border = BorderStroke(1.dp, OutlineHairline),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    if (state.connectedPeers.isEmpty()) {
                        Text(
                            text = "No nearby devices yet",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .padding(16.dp)
                                .testTag("home_empty_peers")
                        )
                    } else {
                        Column {
                            state.connectedPeers.forEachIndexed { idx, peer ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(16.dp)
                                        .testTag("home_peer_${peer.nodeId}"),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Filled.Smartphone,
                                            contentDescription = null,
                                            tint = CarrierTeal,
                                            modifier = Modifier.size(24.dp)
                                        )
                                        Column {
                                            Text(
                                                text = peer.displayName,
                                                style = MaterialTheme.typography.titleMedium,
                                                color = DeepNavy
                                            )
                                            Text(
                                                text = "Connected ${timeFormatter.format(Date(peer.connectedAtMs))}",
                                                style = MonoMediumStyle,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    }
                                    Surface(
                                        shape = RoundedCornerShape(999.dp),
                                        color = CarrierTealContainer
                                    ) {
                                        Text(
                                            text = "Connected",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = OnCarrierTealContainer,
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                                        )
                                    }
                                }
                                if (idx < state.connectedPeers.lastIndex) {
                                    HorizontalDivider(color = OutlineHairline)
                                }
                            }
                        }
                    }
                }
            }

            // 5. Alerts Held (truthful copy: "Held on this phone")
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Alerts held",
                        style = MaterialTheme.typography.titleMedium,
                        color = DeepNavy
                    )
                    Text(
                        text = "${state.heldAlerts.size} held",
                        style = MaterialTheme.typography.labelMedium,
                        color = DeepNavy
                    )
                }

                if (state.heldAlerts.isEmpty()) {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = SurfaceLowest,
                        border = BorderStroke(1.dp, OutlineHairline),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "No alerts held",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .padding(16.dp)
                                .testTag("home_empty_alerts")
                        )
                    }
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        state.heldAlerts.forEach { alert ->
                            HeldAlertCard(
                                alert = alert,
                                onClick = { onOpenAlert(alert.sosId) }
                            )
                        }
                    }
                }
            }

            // 6. Forwarding Queue Status Breakdown (Waiting / Forwarding / Failed / Durably Handed Off)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Forwarding queue (${state.carrierQueueItems.size} tasks)",
                    style = MaterialTheme.typography.titleMedium,
                    color = DeepNavy,
                    modifier = Modifier.padding(horizontal = 4.dp)
                )
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = SurfaceLowest,
                    border = BorderStroke(1.dp, OutlineHairline),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("home_forwarding_queue_card")
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        val waitingCount = state.carrierQueueItems.count { it.bucket == CarrierQueueBucket.WAITING }
                        val forwardingCount = state.carrierQueueItems.count { it.bucket == CarrierQueueBucket.FORWARDING }
                        val failedCount = state.carrierQueueItems.count { it.bucket == CarrierQueueBucket.FAILED }
                        val durableCount = state.carrierQueueItems.count { it.bucket == CarrierQueueBucket.DURABLY_HANDED_OFF }
                        Text(
                            text = "Waiting: $waitingCount · Forwarding: $forwardingCount · Failed: $failedCount · Durably handed off: $durableCount",
                            style = MonoMediumStyle,
                            color = DeepNavy,
                            modifier = Modifier.testTag("home_forwarding_queue_counts")
                        )
                        if (state.carrierQueueItems.isEmpty()) {
                            Text(
                                text = "No pending forwarding tasks yet. A successful carrier handoff is NOT final emergency resolution.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            state.carrierQueueItems.take(5).forEach { item ->
                                val statusWord = when (item.bucket) {
                                    CarrierQueueBucket.WAITING -> "Waiting"
                                    CarrierQueueBucket.FORWARDING -> "Forwarding"
                                    CarrierQueueBucket.FAILED -> "Failed (${item.failureReason ?: "retryable"})"
                                    CarrierQueueBucket.DURABLY_HANDED_OFF -> "Durably handed off"
                                }
                                Text(
                                    text = "${item.sosId} -> ${item.targetNodeId}: $statusWord (attempt #${item.attemptCount})",
                                    style = MonoSmallStyle,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }

            // 7. Side-key mode fallback toggle (OFF by default) + Bystander shortcut
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = SurfaceLowest,
                border = BorderStroke(1.dp, OutlineHairline),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Side-key mode",
                                style = MaterialTheme.typography.titleSmall,
                                color = DeepNavy
                            )
                            Text(
                                text = "Start SOS countdown when opened via side button. On Samsung, bind the Send SOS shortcut in Side button settings.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Switch(
                            checked = state.sideKeyModeEnabled,
                            onCheckedChange = onToggleSideKeyMode,
                            modifier = Modifier.testTag("home_side_key_switch")
                        )
                    }
                    if (onOpenBystanderReport != null) {
                        OutlinedButton(
                            onClick = onOpenBystanderReport,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("home_bystander_report_button")
                        ) {
                            Text("Someone Else Needs Help (Bystander Report)", color = DeepNavy)
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))
        }
    }

    if (showEditNameDialog) {
        EditNameDialog(
            currentName = state.userName,
            onSave = { updated ->
                onUpdateUserName(updated)
                showEditNameDialog = false
            },
            onDismiss = { showEditNameDialog = false }
        )
    }
}

@Composable
private fun RadioRow(
    icon: ImageVector,
    label: String,
    isReady: Boolean,
    buttonTestTag: String,
    onTurnOn: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (isReady) CarrierTeal else OnWarningContainer,
                modifier = Modifier.size(20.dp)
            )
            Text(
                text = label,
                style = MaterialTheme.typography.titleSmall,
                color = DeepNavy
            )
        }

        if (isReady) {
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = SuccessContainer
            ) {
                Text(
                    text = "OK",
                    style = MaterialTheme.typography.labelMedium,
                    color = OnSuccessContainer,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                )
            }
        } else {
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = WarningContainer,
                modifier = Modifier
                    .defaultMinSize(minHeight = 48.dp)
                    .testTag(buttonTestTag)
                    .clickable(onClick = onTurnOn)
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
                ) {
                    Text(
                        text = "Turn on",
                        style = MaterialTheme.typography.labelLarge,
                        color = OnWarningContainer
                    )
                }
            }
        }
    }
}

@Composable
private fun HeldAlertCard(
    alert: HeldAlert,
    onClick: () -> Unit
) {
    val isExpired = alert.freshnessState == "EXPIRED"
    val isUncertain = alert.freshnessState == "EXPIRY_UNCERTAIN_QUARANTINED"
    val badgeColor = when {
        isExpired || isUncertain -> WarningContainer
        alert.carrierResponded -> SuccessContainer
        else -> EmergencyRedContainer
    }
    val badgeTextColor = when {
        isExpired || isUncertain -> OnWarningContainer
        alert.carrierResponded -> OnSuccessContainer
        else -> EmergencyRed
    }
    val badgeLabel = when {
        isExpired -> "EXPIRED"
        isUncertain -> "EXPIRY UNCERTAIN"
        alert.carrierResponded -> "Peer responded"
        else -> "SOS"
    }

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = SurfaceLowest,
        border = BorderStroke(
            1.dp,
            when {
                isExpired || isUncertain -> OnWarningContainer.copy(alpha = 0.45f)
                alert.carrierResponded -> CarrierTeal
                else -> EmergencyRed.copy(alpha = 0.5f)
            }
        ),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("home_held_alert_${alert.sosId}")
            .clickable(onClick = onClick)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = alert.victimName.ifBlank { "Encrypted emergency" },
                    style = MaterialTheme.typography.titleMedium,
                    color = DeepNavy
                )
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = badgeColor
                ) {
                    Text(
                        text = badgeLabel,
                        style = MaterialTheme.typography.labelMedium,
                        color = badgeTextColor,
                        modifier = Modifier
                            .padding(horizontal = 10.dp, vertical = 4.dp)
                            .testTag("home_held_alert_badge_${alert.sosId}")
                    )
                }
            }
            Text(
                text = buildString {
                    append(if (alert.persistedLocally) "Saved on this phone" else "Held on this phone")
                    if (alert.custodyAckSent) append(" · Custody ACK sent")
                    if (alert.queuedForwardTargets > 0) {
                        append(" · Queued for forwarding (${alert.queuedForwardTargets})")
                    }
                    if (alert.hops > 0) append(" · Relayed (${alert.hops} hop${if (alert.hops == 1) "" else "s"})")
                    append(" · ")
                    append(RadarMath.formatElapsed(alert.sentMs))
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (alert.verifiedRelayTrail.isNotEmpty()) {
                Text(
                    text = "Verified path: ${alert.verifiedRelayTrail.joinToString(" -> ")}",
                    style = MonoSmallStyle,
                    color = CarrierTeal,
                    modifier = Modifier.testTag("home_held_alert_trail_${alert.sosId}")
                )
            }
        }
    }
}

@Composable
private fun EditNameDialog(
    currentName: String,
    onSave: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var draft by remember(currentName) { mutableStateOf(currentName) }
    var error by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Edit your name") },
        text = {
            OutlinedTextField(
                value = draft,
                onValueChange = {
                    draft = it
                    if (error != null) error = null
                },
                label = { Text("Name") },
                singleLine = true,
                isError = error != null,
                supportingText = error?.let { msg -> { Text(msg) } },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("edit_name_input")
            )
        },
        confirmButton = {
            Button(
                onClick = {
                    val trimmed = draft.trim()
                    if (trimmed.isEmpty()) {
                        error = "Name cannot be empty"
                    } else {
                        onSave(trimmed)
                    }
                },
                modifier = Modifier.testTag("edit_name_save_button")
            ) {
                Text("Save")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}
