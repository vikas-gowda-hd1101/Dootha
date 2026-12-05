package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Sos
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.example.core.ActiveSosState
import com.example.core.EmergencyOriginType
import com.example.core.LocalEmergencyHistoryItem
import com.example.ui.theme.AppBackground
import com.example.ui.theme.DeepNavy
import com.example.ui.theme.EmergencyRed
import com.example.ui.theme.EmergencyRedContainer
import com.example.ui.theme.MonoSmallStyle
import com.example.ui.theme.OnEmergencyRed
import com.example.ui.theme.OnEmergencyRedContainer
import com.example.ui.theme.OnWarningContainer
import com.example.ui.theme.OutlineHairline
import com.example.ui.theme.SurfaceLow
import com.example.ui.theme.SurfaceLowest
import com.example.ui.theme.WarningContainer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * M5-A/B local alert history screen showing active, cancelled, and expired SOS or
 * Bystander reports persisted locally on this phone without claiming remote delivery.
 */
@Composable
fun MyAlertsScreen(
    activeOwnSos: ActiveSosState?,
    history: List<LocalEmergencyHistoryItem>,
    onOpenActiveSos: () -> Unit,
    onNewSos: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val timeFmt = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }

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
                            modifier = Modifier.testTag("my_alerts_back_button")
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = "Back",
                                tint = DeepNavy
                            )
                        }
                        Column {
                            Text(
                                text = "My Alerts",
                                style = MaterialTheme.typography.titleLarge,
                                color = DeepNavy
                            )
                            Text(
                                text = "Locally saved SOS & bystander reports",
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
                        onClick = onNewSos,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = EmergencyRed,
                            contentColor = OnEmergencyRed
                        ),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp)
                            .height(50.dp)
                            .testTag("my_alerts_new_sos_button")
                    ) {
                        Icon(Icons.Filled.Sos, contentDescription = null)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("New SOS Request", style = MaterialTheme.typography.labelLarge)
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
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (activeOwnSos != null) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = EmergencyRedContainer,
                    border = BorderStroke(1.dp, EmergencyRed),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("my_alerts_active_card")
                        .clickable { onOpenActiveSos() }
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        val originLabel = if (activeOwnSos.originType == EmergencyOriginType.BYSTANDER_REPORT) {
                            "Bystander SOS · ${activeOwnSos.category.label}"
                        } else {
                            "Self SOS · ${activeOwnSos.category.label}"
                        }
                        Text(originLabel, style = MaterialTheme.typography.titleMedium, color = EmergencyRed)
                        Text(
                            text = activeOwnSos.lastConfirmedEvent ?: "Saved locally — open to view live delivery state",
                            style = MaterialTheme.typography.bodySmall,
                            color = OnEmergencyRedContainer
                        )
                    }
                }
            }

            if (history.isEmpty() && activeOwnSos == null) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = SurfaceLowest,
                    border = BorderStroke(1.dp, OutlineHairline),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "No locally saved SOS reports yet. Any emergency created on this phone stays visible here even offline.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .padding(16.dp)
                            .testTag("my_alerts_empty")
                    )
                }
            } else {
                history.forEach { item ->
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = SurfaceLowest,
                        border = BorderStroke(1.dp, OutlineHairline),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("my_alerts_item_${item.sosId}")
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                val prefix = if (item.originType == EmergencyOriginType.BYSTANDER_REPORT) {
                                    "Bystander Report"
                                } else {
                                    "Victim SOS"
                                }
                                Text(
                                    text = "$prefix · ${item.categoryLabel}",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = DeepNavy
                                )
                                Surface(
                                    shape = RoundedCornerShape(999.dp),
                                    color = if (item.expiredOrCancelled) SurfaceLow else WarningContainer
                                ) {
                                    Text(
                                        text = if (item.expiredOrCancelled) "Ended / Cancelled" else "Active",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (item.expiredOrCancelled) DeepNavy else OnWarningContainer,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                    )
                                }
                            }
                            Text(
                                text = item.statusLabel,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            val confirmedTs = item.lastConfirmedAtMs?.let { " (${timeFmt.format(Date(it))})" }.orEmpty()
                            Text(
                                text = "Last confirmed: ${item.lastConfirmedEvent}$confirmedTs",
                                style = MonoSmallStyle,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }
    }
}
