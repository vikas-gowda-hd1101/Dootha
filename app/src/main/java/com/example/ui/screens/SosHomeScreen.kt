package com.example.ui.screens

import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.material.icons.automirrored.filled.BluetoothSearching
import androidx.compose.material.icons.filled.GroupAdd
import androidx.compose.material.icons.filled.LocationOff
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Sos
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.example.core.DhootaAppState
import com.example.core.EmergencyCategory
import com.example.core.LocationFix
import com.example.service.PermissionAndRadioHelper
import com.example.ui.theme.AppBackground
import com.example.ui.theme.CarrierTeal
import com.example.ui.theme.CarrierTealContainer
import com.example.ui.theme.DeepNavy
import com.example.ui.theme.EmergencyRed
import com.example.ui.theme.EmergencyRedContainer
import com.example.ui.theme.MonoSmallStyle
import com.example.ui.theme.OnCarrierTealContainer
import com.example.ui.theme.OnEmergencyRed
import com.example.ui.theme.OnEmergencyRedContainer
import com.example.ui.theme.OnSuccessContainer
import com.example.ui.theme.OnWarningContainer
import com.example.ui.theme.OutlineHairline
import com.example.ui.theme.SuccessContainer
import com.example.ui.theme.SurfaceLow
import com.example.ui.theme.SurfaceLowest
import com.example.ui.theme.WarningContainer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * M5-A Emergency-First Entry Screen matching Frontend/sos_home/code.html.
 * Opens immediately into usable Guest SOS without requiring account creation or mandatory login,
 * preserves mode switching to Carrier Mode, and exposes factual location/radio state.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SosHomeScreen(
    state: DhootaAppState,
    currentLocationFix: LocationFix?,
    locationUnavailableReason: String?,
    onStartSelfSos: (EmergencyCategory, String) -> Unit,
    onOpenBystanderReport: () -> Unit,
    onOpenMyAlerts: () -> Unit,
    onOpenActiveSos: () -> Unit,
    onOpenCarrierMode: () -> Unit,
    onRefreshReadiness: () -> Unit,
    onPermissionRequested: (String) -> Unit,
    onOpenAppSettings: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var selectedCategory by remember { mutableStateOf(EmergencyCategory.MEDICAL) }
    var userLocationNote by remember { mutableStateOf("") }
    val timeFmt = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }

    val nearbyPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { onRefreshReadiness() }

    val locationPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { onRefreshReadiness() }

    val settingsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { onRefreshReadiness() }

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
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "DHOOTA",
                                style = MaterialTheme.typography.titleLarge,
                                color = DeepNavy
                            )
                            Text(
                                text = state.userName.ifBlank { "Guest SOS · Offline-ready" },
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.testTag("sos_home_identity_label")
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = onOpenMyAlerts,
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier
                                    .defaultMinSize(minHeight = 40.dp)
                                    .testTag("sos_home_my_alerts_button")
                            ) {
                                Icon(Icons.Filled.Notifications, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("My Alerts")
                            }
                            Surface(
                                shape = RoundedCornerShape(999.dp),
                                color = if (state.carrierServiceRunning || state.carryingEnabled) CarrierTealContainer else SurfaceLow,
                                modifier = Modifier
                                    .defaultMinSize(minHeight = 40.dp)
                                    .testTag("sos_home_carrier_button")
                                    .clickable(onClick = onOpenCarrierMode)
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.Shield,
                                        contentDescription = null,
                                        tint = CarrierTeal,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Text(
                                        text = if (state.carrierServiceRunning || state.carryingEnabled) {
                                            "Carrier ON"
                                        } else {
                                            "Carrier"
                                        },
                                        style = MaterialTheme.typography.labelMedium,
                                        color = if (state.carrierServiceRunning || state.carryingEnabled) {
                                            OnCarrierTealContainer
                                        } else {
                                            DeepNavy
                                        }
                                    )
                                }
                            }
                        }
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
                .padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            if (state.ownSos != null) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = EmergencyRedContainer,
                    border = BorderStroke(1.dp, EmergencyRed),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("sos_home_active_banner")
                        .clickable(onClick = onOpenActiveSos)
                ) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = "SOS is currently active (${state.ownSos.category.label})",
                            style = MaterialTheme.typography.titleMedium,
                            color = EmergencyRed
                        )
                        Text(
                            text = state.ownSos.lastConfirmedEvent ?: "Tap to inspect truthful delivery & custody timeline",
                            style = MaterialTheme.typography.bodySmall,
                            color = OnEmergencyRedContainer
                        )
                    }
                }
            }

            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = "Emergency Assistance",
                    style = MaterialTheme.typography.headlineMedium,
                    color = DeepNavy,
                    textAlign = TextAlign.Center
                )
                Text(
                    text = "Works offline and without an account. Creating an SOS saves locally first — nearby peers receive it only when connected.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
            }

            // Optional Quick Category Selector (never blocks SOS trigger)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                EmergencyCategory.entries.forEach { category ->
                    val selected = selectedCategory == category
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = if (selected) EmergencyRedContainer else SurfaceLowest,
                        border = BorderStroke(if (selected) 2.dp else 1.dp, if (selected) EmergencyRed else OutlineHairline),
                        modifier = Modifier
                            .testTag("sos_home_category_${category.name}")
                            .clickable { selectedCategory = category }
                    ) {
                        Text(
                            text = category.label,
                            style = MaterialTheme.typography.labelMedium,
                            color = if (selected) OnEmergencyRedContainer else DeepNavy,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                        )
                    }
                }
            }

            // Primary Hero SOS Button
            Button(
                onClick = { onStartSelfSos(selectedCategory, userLocationNote) },
                shape = CircleShape,
                colors = ButtonDefaults.buttonColors(
                    containerColor = EmergencyRed,
                    contentColor = OnEmergencyRed
                ),
                modifier = Modifier
                    .size(184.dp)
                    .testTag("sos_home_help_button")
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(Icons.Filled.Sos, contentDescription = null, modifier = Modifier.size(44.dp))
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "I NEED HELP",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "Tap to start SOS",
                        style = MaterialTheme.typography.labelSmall
                    )
                }
            }

            // Secondary Bystander Card
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = SurfaceLowest,
                border = BorderStroke(1.dp, OutlineHairline),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("sos_home_bystander_button")
                    .clickable(onClick = onOpenBystanderReport)
            ) {
                Row(
                    modifier = Modifier.padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Surface(shape = RoundedCornerShape(10.dp), color = DeepNavy) {
                        Icon(
                            imageVector = Icons.Filled.GroupAdd,
                            contentDescription = null,
                            tint = SurfaceLowest,
                            modifier = Modifier
                                .padding(10.dp)
                                .size(22.dp)
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Someone Else Needs Help",
                            style = MaterialTheme.typography.titleMedium,
                            color = DeepNavy
                        )
                        Text(
                            text = "Submit a bystander report (keeps your identity separate)",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            // Optional User-Provided Location Note (useful if GPS unavailable)
            OutlinedTextField(
                value = userLocationNote,
                onValueChange = { userLocationNote = it },
                label = { Text("Optional landmark (labelled USER-PROVIDED)") },
                placeholder = { Text("e.g., Floor 2 Ward B or Milepost 14") },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("sos_home_user_location_input")
            )

            // Factual Location & Radio Availability Cards (NO hardcoded GPS / NO fake mesh ready)
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = SurfaceLowest,
                border = BorderStroke(1.dp, OutlineHairline),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = if (currentLocationFix != null) Icons.Filled.LocationOn else Icons.Filled.LocationOff,
                                contentDescription = null,
                                tint = if (currentLocationFix != null) CarrierTeal else DeepNavy
                            )
                            Text("Location Availability", style = MaterialTheme.typography.titleSmall, color = DeepNavy)
                        }
                        val locBadge = when {
                            currentLocationFix?.live == true -> "LIVE"
                            currentLocationFix != null -> "LAST KNOWN"
                            userLocationNote.isNotBlank() -> "USER-PROVIDED"
                            else -> "UNAVAILABLE"
                        }
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = if (currentLocationFix != null) SuccessContainer else WarningContainer
                        ) {
                            Text(
                                text = locBadge,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (currentLocationFix != null) OnSuccessContainer else OnWarningContainer,
                                modifier = Modifier
                                    .padding(horizontal = 8.dp, vertical = 4.dp)
                                    .testTag("sos_home_location_badge")
                            )
                        }
                    }

                    if (currentLocationFix != null) {
                        Text(
                            text = String.format(
                                Locale.US,
                                "%.5f, %.5f (±%.0f m) · %s",
                                currentLocationFix.lat,
                                currentLocationFix.lon,
                                currentLocationFix.accM,
                                timeFmt.format(Date(currentLocationFix.fixTimeMs))
                            ),
                            style = MonoSmallStyle,
                            color = DeepNavy
                        )
                    } else {
                        Text(
                            text = locationUnavailableReason ?: "Location unavailable — SOS will send without coordinates unless a fix arrives.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    if (!state.radioReadiness.hasFineLocation) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = {
                                    onPermissionRequested("location")
                                    locationPermLauncher.launch(PermissionAndRadioHelper.fineLocationPermissions())
                                },
                                modifier = Modifier.testTag("sos_home_grant_location_button")
                            ) {
                                Text("Allow Location")
                            }
                            if ("location" in state.requestedPermissionScopes) {
                                TextButton(
                                    onClick = onOpenAppSettings,
                                    modifier = Modifier.testTag("sos_home_location_settings_button")
                                ) {
                                    Text("Open App Settings")
                                }
                            }
                        }
                    } else if (!state.radioReadiness.locationOn) {
                        OutlinedButton(
                            onClick = {
                                runCatching { settingsLauncher.launch(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }
                            },
                            modifier = Modifier.testTag("sos_home_enable_gps_button")
                        ) {
                            Text("Turn on Location Services")
                        }
                    }

                    HorizontalDivider(color = OutlineHairline)

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(Icons.AutoMirrored.Filled.BluetoothSearching, contentDescription = null, tint = CarrierTeal)
                            Column {
                                Text("Bluetooth & Nearby", style = MaterialTheme.typography.titleSmall, color = DeepNavy)
                                Text(
                                    text = buildString {
                                        append(if (state.radioReadiness.bluetoothOn) "Bluetooth on" else "Bluetooth off")
                                        append(" · ")
                                        append(if (state.radioReadiness.hasNearbyPermissions) "Permissions granted" else "Permission denied")
                                        append(" · ")
                                        append("${state.connectedPeers.size} nearby connected")
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.testTag("sos_home_connectivity_summary")
                                )
                            }
                        }
                    }

                    if (!state.radioReadiness.hasNearbyPermissions) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = {
                                    onPermissionRequested("nearby")
                                    nearbyPermLauncher.launch(PermissionAndRadioHelper.nearbyRadioPermissions())
                                },
                                modifier = Modifier.testTag("sos_home_grant_nearby_button")
                            ) {
                                Text("Grant Nearby Permission")
                            }
                            if ("nearby" in state.requestedPermissionScopes) {
                                TextButton(
                                    onClick = onOpenAppSettings,
                                    modifier = Modifier.testTag("sos_home_nearby_settings_button")
                                ) {
                                    Text("App Settings")
                                }
                            }
                        }
                    } else if (!state.radioReadiness.bluetoothOn && !state.radioReadiness.wifiOn) {
                        OutlinedButton(
                            onClick = {
                                runCatching { settingsLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)) }
                            }
                        ) {
                            Text("Enable Bluetooth")
                        }
                    }
                }
            }

            // Entry to Voluntary Carrier Participation
            OutlinedButton(
                onClick = onOpenCarrierMode,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("sos_home_become_carrier_button")
            ) {
                Text(
                    text = if (state.carrierOptedIn) {
                        "Open Carrier Dashboard (Carrying ${if (state.carryingEnabled) "Active" else "Paused"})"
                    } else {
                        "Help your community · Opt into Carrier Mode"
                    },
                    color = CarrierTeal
                )
            }
        }
    }
}
