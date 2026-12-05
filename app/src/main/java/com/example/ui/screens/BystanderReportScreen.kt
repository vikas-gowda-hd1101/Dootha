package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.example.core.AffectedCountRange
import com.example.core.AffectedPersonIdentity
import com.example.core.EmergencyCategory
import com.example.core.LocationFix
import com.example.core.RadioReadiness
import com.example.ui.theme.AppBackground
import com.example.ui.theme.DeepNavy
import com.example.ui.theme.EmergencyRed
import com.example.ui.theme.EmergencyRedContainer
import com.example.ui.theme.MonoMediumStyle
import com.example.ui.theme.OnEmergencyRed
import com.example.ui.theme.OnEmergencyRedContainer
import com.example.ui.theme.OnSuccessContainer
import com.example.ui.theme.OnWarningContainer
import com.example.ui.theme.OutlineHairline
import com.example.ui.theme.CarrierTealContainer
import com.example.ui.theme.SuccessContainer
import com.example.ui.theme.SurfaceLowest
import com.example.ui.theme.WarningContainer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * M5-D Bystander Emergency Report screen matching Frontend/bystander_report/code.html.
 * Keeps bystander identity separate, clearly tags self-supplied/unverified details,
 * never fabricates coordinates, and prevents accidental duplicate submissions.
 */
@Composable
fun BystanderReportScreen(
    readiness: RadioReadiness,
    currentLocationFix: LocationFix?,
    locationUnavailableReason: String?,
    duplicateWarningActive: Boolean,
    onRequestLocationPermission: () -> Unit,
    onSubmitReport: (
        category: EmergencyCategory,
        identity: AffectedPersonIdentity,
        count: AffectedCountRange,
        notes: String,
        userLocationNote: String,
        allowDuplicateOverride: Boolean
    ) -> Unit,
    onDismissDuplicateWarning: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    var selectedCategory by remember { mutableStateOf(EmergencyCategory.ACCIDENT) }
    var affectedIdentity by remember { mutableStateOf(AffectedPersonIdentity.UNKNOWN_UNCONSCIOUS) }
    var affectedCount by remember { mutableStateOf(AffectedCountRange.ONE) }
    var notes by remember { mutableStateOf("") }
    var userLocationNote by remember { mutableStateOf("") }
    val timeFormatter = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }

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
                        IconButton(
                            onClick = onBack,
                            modifier = Modifier.testTag("bystander_back_button")
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = "Back to SOS Home",
                                tint = DeepNavy
                            )
                        }
                        Column {
                            Text(
                                text = "Someone Else Needs Help",
                                style = MaterialTheme.typography.titleLarge,
                                color = DeepNavy
                            )
                            Text(
                                text = "Bystander report · Reporter kept separate",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    HorizontalDivider(color = OutlineHairline)
                }
            }
        },
        bottomBar = {
            Surface(color = SurfaceLowest, modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.windowInsetsPadding(WindowInsets.navigationBars)) {
                    HorizontalDivider(color = OutlineHairline)
                    Button(
                        onClick = {
                            onSubmitReport(
                                selectedCategory,
                                affectedIdentity,
                                affectedCount,
                                notes,
                                userLocationNote,
                                false
                            )
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = EmergencyRed,
                            contentColor = OnEmergencyRed
                        ),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp)
                            .height(52.dp)
                            .testTag("bystander_submit_button")
                    ) {
                        Icon(Icons.AutoMirrored.Filled.Send, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Confirm & Send Bystander SOS", style = MaterialTheme.typography.labelLarge)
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
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = WarningContainer,
                border = BorderStroke(1.dp, OnWarningContainer.copy(alpha = 0.35f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = "Submitted as an unverified bystander report. This does NOT mark you as the victim or certify healthcare credentials.",
                    style = MaterialTheme.typography.bodySmall,
                    color = OnWarningContainer,
                    modifier = Modifier
                        .padding(12.dp)
                        .testTag("bystander_role_disclaimer")
                )
            }

            if (duplicateWarningActive) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = EmergencyRedContainer,
                    border = BorderStroke(1.dp, EmergencyRed),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("bystander_duplicate_banner")
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(Icons.Filled.Warning, contentDescription = null, tint = EmergencyRed)
                            Text(
                                text = "Similar bystander report submitted moments ago",
                                style = MaterialTheme.typography.titleSmall,
                                color = EmergencyRed
                            )
                        }
                        Text(
                            text = "Duplicate guard prevented accidental double-tap. Confirm only if reporting a genuinely new emergency.",
                            style = MaterialTheme.typography.bodySmall,
                            color = OnEmergencyRedContainer
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = onDismissDuplicateWarning,
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("Keep single report")
                            }
                            Button(
                                onClick = {
                                    onSubmitReport(
                                        selectedCategory,
                                        affectedIdentity,
                                        affectedCount,
                                        notes,
                                        userLocationNote,
                                        true
                                    )
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = EmergencyRed),
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("bystander_submit_separate_button")
                            ) {
                                Text("Submit new incident", color = OnEmergencyRed)
                            }
                        }
                    }
                }
            }

            // Category Selection
            Text("Emergency Category", style = MaterialTheme.typography.titleMedium, color = DeepNavy)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                listOf(EmergencyCategory.ACCIDENT, EmergencyCategory.MEDICAL).forEach { category ->
                    val selected = selectedCategory == category
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = if (selected) EmergencyRedContainer else SurfaceLowest,
                        border = BorderStroke(if (selected) 2.dp else 1.dp, if (selected) EmergencyRed else OutlineHairline),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("bystander_cat_${category.name}")
                            .clickable { selectedCategory = category }
                    ) {
                        Text(
                            text = category.label,
                            style = MaterialTheme.typography.labelLarge,
                            color = if (selected) OnEmergencyRedContainer else DeepNavy,
                            modifier = Modifier.padding(14.dp)
                        )
                    }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                listOf(EmergencyCategory.FIRE_OR_RESCUE, EmergencyCategory.OTHER).forEach { category ->
                    val selected = selectedCategory == category
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = if (selected) EmergencyRedContainer else SurfaceLowest,
                        border = BorderStroke(if (selected) 2.dp else 1.dp, if (selected) EmergencyRed else OutlineHairline),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("bystander_cat_${category.name}")
                            .clickable { selectedCategory = category }
                    ) {
                        Text(
                            text = category.label,
                            style = MaterialTheme.typography.labelLarge,
                            color = if (selected) OnEmergencyRedContainer else DeepNavy,
                            modifier = Modifier.padding(14.dp)
                        )
                    }
                }
            }

            // Affected Person Identity
            Text("Affected Person Identity", style = MaterialTheme.typography.titleMedium, color = DeepNavy)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                AffectedPersonIdentity.entries.forEach { identityOption ->
                    val selected = affectedIdentity == identityOption
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = if (selected) CarrierTealContainer else SurfaceLowest,
                        border = BorderStroke(if (selected) 2.dp else 1.dp, if (selected) DeepNavy else OutlineHairline),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("bystander_id_${identityOption.name}")
                            .clickable { affectedIdentity = identityOption }
                    ) {
                        Text(
                            text = identityOption.label,
                            style = MaterialTheme.typography.labelMedium,
                            color = DeepNavy,
                            modifier = Modifier.padding(12.dp)
                        )
                    }
                }
            }

            // Approximate People Affected
            Text("Approximate People Affected", style = MaterialTheme.typography.titleMedium, color = DeepNavy)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                AffectedCountRange.entries.forEach { countOption ->
                    val selected = affectedCount == countOption
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = if (selected) CarrierTealContainer else SurfaceLowest,
                        border = BorderStroke(if (selected) 2.dp else 1.dp, if (selected) DeepNavy else OutlineHairline),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("bystander_count_${countOption.name}")
                            .clickable { affectedCount = countOption }
                    ) {
                        Text(
                            text = countOption.label,
                            style = MaterialTheme.typography.labelMedium,
                            color = DeepNavy,
                            modifier = Modifier.padding(10.dp)
                        )
                    }
                }
            }

            // Optional Observation & User-Provided Landmark
            OutlinedTextField(
                value = notes,
                onValueChange = { notes = it },
                label = { Text("Optional details (supplied by unverified reporter)") },
                placeholder = { Text("e.g., Person unconscious near highway overpass") },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("bystander_notes_input")
            )

            OutlinedTextField(
                value = userLocationNote,
                onValueChange = { userLocationNote = it },
                label = { Text("User-provided landmark (optional)") },
                placeholder = { Text("e.g., Near bus stand gate 2") },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("bystander_location_note_input")
            )

            // Factual Location Card
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = SurfaceLowest,
                border = BorderStroke(1.dp, OutlineHairline),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(Icons.Filled.LocationOn, contentDescription = null, tint = DeepNavy)
                            Text("Location Availability", style = MaterialTheme.typography.titleSmall, color = DeepNavy)
                        }
                        val badgeLabel = when {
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
                                text = badgeLabel,
                                style = MaterialTheme.typography.labelMedium,
                                color = if (currentLocationFix != null) OnSuccessContainer else OnWarningContainer,
                                modifier = Modifier
                                    .padding(horizontal = 10.dp, vertical = 4.dp)
                                    .testTag("bystander_location_badge")
                            )
                        }
                    }

                    if (currentLocationFix != null) {
                        Text(
                            text = String.format(
                                Locale.US,
                                "%.5f, %.5f (±%.0f m) · Fix %s",
                                currentLocationFix.lat,
                                currentLocationFix.lon,
                                currentLocationFix.accM,
                                timeFormatter.format(Date(currentLocationFix.fixTimeMs))
                            ),
                            style = MonoMediumStyle,
                            color = DeepNavy
                        )
                    } else {
                        Text(
                            text = locationUnavailableReason ?: "Location unavailable — report still saves locally without coordinates.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (!readiness.hasFineLocation) {
                            OutlinedButton(
                                onClick = onRequestLocationPermission,
                                modifier = Modifier.testTag("bystander_grant_location_button")
                            ) {
                                Text("Grant location permission")
                            }
                        }
                    }
                }
            }
        }
    }
}
