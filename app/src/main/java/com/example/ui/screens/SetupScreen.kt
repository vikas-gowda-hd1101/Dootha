package com.example.ui.screens

import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.core.net.toUri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.BluetoothConnected
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.ScreenLockPortrait
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.example.core.RadioReadiness
import com.example.service.PermissionAndRadioHelper
import com.example.ui.theme.AppBackground
import com.example.ui.theme.CarrierTeal
import com.example.ui.theme.DeepNavy
import com.example.ui.theme.OnSuccessContainer
import com.example.ui.theme.OutlineHairline
import com.example.ui.theme.SuccessContainer
import com.example.ui.theme.SuccessGreen
import com.example.ui.theme.SurfaceLowest

@Composable
fun SetupScreen(
    initialName: String,
    readiness: RadioReadiness,
    onRefreshReadiness: () -> Unit,
    onCompleteSetup: (String) -> Unit,
    onSkipAsGuest: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var name by remember(initialName) { mutableStateOf(initialName) }
    var nameError by remember { mutableStateOf<String?>(null) }

    val nearbyPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { onRefreshReadiness() }

    val locationPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { onRefreshReadiness() }

    val notifPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { onRefreshReadiness() }

    val settingsReturnLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { onRefreshReadiness() }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(AppBackground)
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = "DHOOTA",
                style = MaterialTheme.typography.headlineLarge,
                color = DeepNavy
            )
            Text(
                text = "First-time setup for offline SOS and nearby carrying.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        // Step 1: Required Name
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
                Text(
                    text = "Your name (required)",
                    style = MaterialTheme.typography.titleMedium,
                    color = DeepNavy
                )
                Text(
                    text = "Shown to nearby phones if you send an SOS or tap I'm going.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = name,
                    onValueChange = {
                        name = it
                        if (nameError != null) nameError = null
                    },
                    label = { Text("Enter your name") },
                    singleLine = true,
                    isError = nameError != null,
                    supportingText = nameError?.let { err ->
                        { Text(err, color = MaterialTheme.colorScheme.error) }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("setup_name_input")
                )
            }
        }

        // Step 2: Permissions checklist
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = SurfaceLowest,
            border = BorderStroke(1.dp, OutlineHairline),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(vertical = 8.dp)) {
                Text(
                    text = "Permissions checklist",
                    style = MaterialTheme.typography.titleMedium,
                    color = DeepNavy,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                )

                PermissionChecklistRow(
                    icon = Icons.Filled.BluetoothConnected,
                    title = "Nearby devices",
                    reason = "Finds and connects to nearby phones over Bluetooth and Wi-Fi without internet.",
                    granted = readiness.hasNearbyPermissions,
                    actionTestTag = "setup_perm_nearby",
                    onAction = {
                        nearbyPermLauncher.launch(PermissionAndRadioHelper.nearbyRadioPermissions())
                    }
                )
                HorizontalDivider(color = OutlineHairline)

                PermissionChecklistRow(
                    icon = Icons.Filled.LocationOn,
                    title = "Fine location",
                    reason = "Attaches GPS coordinates to your SOS and shows distance and direction.",
                    granted = readiness.hasFineLocation,
                    actionTestTag = "setup_perm_location",
                    onAction = {
                        locationPermLauncher.launch(PermissionAndRadioHelper.fineLocationPermissions())
                    }
                )
                HorizontalDivider(color = OutlineHairline)

                PermissionChecklistRow(
                    icon = Icons.Filled.NotificationsActive,
                    title = "Notifications",
                    reason = "Shows persistent carrying status and alerts when an SOS arrives.",
                    granted = readiness.hasNotificationPermission,
                    actionTestTag = "setup_perm_notifications",
                    onAction = {
                        val perms = PermissionAndRadioHelper.notificationPermissions()
                        if (perms.isNotEmpty()) notifPermLauncher.launch(perms)
                    }
                )
                HorizontalDivider(color = OutlineHairline)

                PermissionChecklistRow(
                    icon = Icons.Filled.ScreenLockPortrait,
                    title = "Full-screen alerts",
                    reason = "Wakes the screen and shows incoming SOS alerts even when locked.",
                    granted = readiness.canUseFullScreenIntent,
                    actionTestTag = "setup_perm_fullscreen",
                    onAction = {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                            val intent = Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT).apply {
                                data = "package:${context.packageName}".toUri()
                            }
                            runCatching { settingsReturnLauncher.launch(intent) }
                        } else {
                            onRefreshReadiness()
                        }
                    }
                )
                HorizontalDivider(color = OutlineHairline)

                PermissionChecklistRow(
                    icon = Icons.Filled.BatteryChargingFull,
                    title = "Ignore battery optimization",
                    reason = "Keeps offline carrying running reliably while your screen is off.",
                    granted = readiness.isIgnoringBatteryOptimizations,
                    actionTestTag = "setup_perm_battery",
                    onAction = {
                        val directIntent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                            data = "package:${context.packageName}".toUri()
                        }
                        val fallbackIntent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                        runCatching { settingsReturnLauncher.launch(directIntent) }
                            .onFailure { runCatching { settingsReturnLauncher.launch(fallbackIntent) } }
                    }
                )
            }
        }

        Button(
            onClick = {
                val trimmed = name.trim()
                if (trimmed.isEmpty()) {
                    nameError = "Please enter your name to continue."
                } else {
                    onCompleteSetup(trimmed)
                }
            },
            shape = RoundedCornerShape(12.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = CarrierTeal,
                contentColor = MaterialTheme.colorScheme.onSecondary
            ),
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp)
                .testTag("setup_continue_button")
        ) {
            Text(
                text = "Start Carrying",
                style = MaterialTheme.typography.titleMedium
            )
        }

        if (onSkipAsGuest != null) {
            OutlinedButton(
                onClick = onSkipAsGuest,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("setup_skip_guest_button")
            ) {
                Text(
                    text = "Continue as Guest (Emergency SOS ready)",
                    style = MaterialTheme.typography.labelLarge,
                    color = DeepNavy
                )
            }
        }

        Spacer(modifier = Modifier.height(16.dp))
    }
}

@Composable
private fun PermissionChecklistRow(
    icon: ImageVector,
    title: String,
    reason: String,
    granted: Boolean,
    actionTestTag: String,
    onAction: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (granted) SuccessGreen else CarrierTeal,
            modifier = Modifier.size(22.dp)
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = DeepNavy
            )
            Text(
                text = reason,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (granted) {
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = SuccessContainer
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Filled.CheckCircle,
                        contentDescription = "Granted",
                        tint = OnSuccessContainer,
                        modifier = Modifier.size(14.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = "OK",
                        style = MaterialTheme.typography.labelMedium,
                        color = OnSuccessContainer
                    )
                }
            }
        } else {
            OutlinedButton(
                onClick = onAction,
                shape = RoundedCornerShape(8.dp),
                border = BorderStroke(1.dp, CarrierTeal),
                modifier = Modifier.testTag(actionTestTag)
            ) {
                Text(
                    text = "Allow",
                    style = MaterialTheme.typography.labelLarge,
                    color = CarrierTeal
                )
            }
        }
    }
}
