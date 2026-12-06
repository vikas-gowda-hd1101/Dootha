package com.example.ui.screens

import android.content.Intent
import android.net.Uri
import androidx.core.net.toUri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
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
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Map
import androidx.compose.material.icons.filled.Navigation
import androidx.compose.material.icons.filled.Sos
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.core.HeldAlert
import com.example.core.LocationFix
import com.example.core.RadarMath
import com.example.ui.theme.AppBackground
import com.example.ui.theme.CarrierTeal
import com.example.ui.theme.DeepNavy
import com.example.ui.theme.EmergencyRed
import com.example.ui.theme.EmergencyRedContainer
import com.example.ui.theme.MonoMediumStyle
import com.example.ui.theme.MonoSmallStyle
import com.example.ui.theme.OnCarrierTeal
import com.example.ui.theme.OnEmergencyRed
import com.example.ui.theme.OnSuccessContainer
import com.example.ui.theme.OnWarningContainer
import com.example.ui.theme.OutlineHairline
import com.example.ui.theme.SuccessContainer
import com.example.ui.theme.SuccessGreen
import com.example.ui.theme.SurfaceLowest
import com.example.ui.theme.WarningContainer
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

@Composable
fun AlertScreen(
    alert: HeldAlert,
    carrierLocation: LocationFix?,
    headingDegrees: Float,
    onImGoing: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }

    LaunchedEffect(Unit) {
        while (true) {
            delay(1_000L)
            nowMs = System.currentTimeMillis()
        }
    }

    val distanceMeters: Double? = remember(alert.lat, alert.lon, carrierLocation?.lat, carrierLocation?.lon) {
        if (alert.lat != null && alert.lon != null && carrierLocation != null) {
            RadarMath.distanceMeters(carrierLocation.lat, carrierLocation.lon, alert.lat, alert.lon)
        } else {
            null
        }
    }

    val bearingToVictim: Float? = remember(alert.lat, alert.lon, carrierLocation?.lat, carrierLocation?.lon) {
        if (alert.lat != null && alert.lon != null && carrierLocation != null) {
            RadarMath.bearingDegrees(carrierLocation.lat, carrierLocation.lon, alert.lat, alert.lon)
        } else {
            null
        }
    }

    val relativeArrowAngle: Float? = bearingToVictim?.let { bearing ->
        RadarMath.relativeArrowAngle(bearing, headingDegrees)
    }

    val radarScaleMeters = RadarMath.selectRadarScaleMeters(distanceMeters)

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(AppBackground)
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Emergency Header Card
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = EmergencyRed,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("alert_header_card")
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
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = SurfaceLowest
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Sos,
                                contentDescription = null,
                                tint = EmergencyRed,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = "SOS",
                                style = MaterialTheme.typography.labelLarge,
                                color = EmergencyRed
                            )
                        }
                    }
                    Text(
                        text = "Sent ${RadarMath.formatElapsed(alert.sentMs, nowMs)}",
                        style = MonoMediumStyle,
                        color = OnEmergencyRed,
                        modifier = Modifier.testTag("alert_elapsed_time")
                    )
                }

                Text(
                    text = alert.victimName,
                    style = MaterialTheme.typography.displaySmall,
                    color = OnEmergencyRed,
                    modifier = Modifier.testTag("alert_victim_name")
                )

                if (alert.isBystanderReport) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = WarningContainer
                    ) {
                        Text(
                            text = "Bystander report · Unverified reporter (not victim)",
                            style = MaterialTheme.typography.labelMedium,
                            color = OnWarningContainer,
                            modifier = Modifier
                                .padding(horizontal = 10.dp, vertical = 4.dp)
                                .testTag("alert_bystander_badge")
                        )
                    }
                } else {
                    Text(
                        text = "Victim-originated SOS",
                        style = MaterialTheme.typography.labelMedium,
                        color = OnEmergencyRed.copy(alpha = 0.9f),
                        modifier = Modifier.testTag("alert_origin_type_label")
                    )
                }

                if (alert.payloadEncryptedForOthers) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = SurfaceLowest
                    ) {
                        Text(
                            text = "Encrypted payload · Private details hidden from carriers",
                            style = MaterialTheme.typography.labelSmall,
                            color = DeepNavy,
                            modifier = Modifier
                                .padding(horizontal = 10.dp, vertical = 4.dp)
                                .testTag("alert_encrypted_privacy_badge")
                        )
                    }
                }

                if (alert.hops > 0) {
                    Text(
                        text = "Relayed via ${alert.hops} nearby phone${if (alert.hops == 1) "" else "s"}",
                        style = MaterialTheme.typography.bodySmall,
                        color = OnEmergencyRed.copy(alpha = 0.9f)
                    )
                }
            }
        }

        // Coordinates & Fix Freshness Card
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = SurfaceLowest,
            border = BorderStroke(1.dp, OutlineHairline),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (alert.hasCoordinates) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = if (alert.live) SuccessContainer else WarningContainer,
                            modifier = Modifier.testTag("alert_fix_freshness_badge")
                        ) {
                            Text(
                                text = if (alert.live) "LIVE" else "LAST KNOWN",
                                style = MaterialTheme.typography.labelMedium,
                                color = if (alert.live) OnSuccessContainer else OnWarningContainer,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                            )
                        }
                        alert.fixTimeMs?.let { fixTime ->
                            val fmt = remember { java.text.SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }
                            Text(
                                text = "Fix ${fmt.format(java.util.Date(fixTime))} (${RadarMath.formatElapsed(fixTime, nowMs)})",
                                style = MonoSmallStyle,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.testTag("alert_fix_timestamp")
                            )
                        }
                    }

                    val accText = alert.accM?.let { String.format(Locale.US, " (±%.0f m)", it) }.orEmpty()
                    Text(
                        text = String.format(Locale.US, "%.6f, %.6f%s", alert.lat, alert.lon, accText),
                        style = MonoMediumStyle,
                        color = DeepNavy,
                        modifier = Modifier.testTag("alert_coordinates")
                    )
                } else {
                    Text(
                        text = "Location unavailable",
                        style = MaterialTheme.typography.titleMedium,
                        color = OnWarningContainer,
                        modifier = Modifier.testTag("alert_coordinates")
                    )
                    Text(
                        text = "Victim's phone could not obtain GPS coordinates yet.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        // Distance + Compass Direction Arrow + Offline Radar Canvas
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = SurfaceLowest,
            border = BorderStroke(1.dp, OutlineHairline),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text(
                            text = "Distance",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = distanceMeters?.let { RadarMath.formatDistance(it) } ?: "—",
                            style = MaterialTheme.typography.headlineLarge,
                            color = DeepNavy,
                            modifier = Modifier.testTag("alert_distance")
                        )
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Column(horizontalAlignment = Alignment.End) {
                            Text(
                                text = "Direction",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = bearingToVictim?.let { "${it.toInt()}°" } ?: "No fix",
                                style = MonoMediumStyle,
                                color = DeepNavy
                            )
                        }
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = EmergencyRedContainer,
                            modifier = Modifier.size(48.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.Filled.Navigation,
                                    contentDescription = "Direction to victim",
                                    tint = EmergencyRed,
                                    modifier = Modifier
                                        .size(26.dp)
                                        .rotate(relativeArrowAngle ?: 0f)
                                        .testTag("alert_direction_arrow")
                                )
                            }
                        }
                    }
                }

                // Offline Compose Canvas Radar Map
                OfflineRadarCanvas(
                    distanceMeters = distanceMeters,
                    relativeAngleDegrees = relativeArrowAngle,
                    scaleMeters = radarScaleMeters,
                    modifier = Modifier
                        .fillMaxWidth(0.84f)
                        .aspectRatio(1f)
                        .testTag("alert_radar_canvas")
                )

                Text(
                    text = "Offline radar · Outer ring ${radarScaleMeters} m · You are at center",
                    style = MonoSmallStyle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // Primary Actions: I'm going & Dismiss
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Button(
                onClick = onImGoing,
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (alert.carrierResponded) SuccessGreen else CarrierTeal,
                    contentColor = OnCarrierTeal
                ),
                modifier = Modifier
                    .weight(1f)
                    .height(54.dp)
                    .testTag("alert_going_button")
            ) {
                Icon(
                    imageVector = Icons.Filled.CheckCircle,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = if (alert.carrierResponded) "I'm going (Sent)" else "I'm going",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold
                )
            }

            OutlinedButton(
                onClick = onDismiss,
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, DeepNavy),
                modifier = Modifier
                    .weight(1f)
                    .height(54.dp)
                    .testTag("alert_dismiss_button")
            ) {
                Icon(
                    imageVector = Icons.Filled.Close,
                    contentDescription = null,
                    tint = DeepNavy,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = "Dismiss",
                    style = MaterialTheme.typography.titleSmall,
                    color = DeepNavy
                )
            }
        }

        // Secondary Footer: Open in Maps (needs internet)
        OutlinedButton(
            onClick = {
                val lat = alert.lat ?: return@OutlinedButton
                val lon = alert.lon ?: return@OutlinedButton
                val label = Uri.encode(alert.victimName)
                val uri = "geo:$lat,$lon?q=$lat,$lon($label)".toUri()
                val mapIntent = Intent(Intent.ACTION_VIEW, uri)
                runCatching { context.startActivity(mapIntent) }
            },
            enabled = alert.hasCoordinates,
            shape = RoundedCornerShape(12.dp),
            border = BorderStroke(1.dp, OutlineHairline),
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .testTag("alert_open_maps_button")
        ) {
            Icon(
                imageVector = Icons.Filled.Map,
                contentDescription = null,
                modifier = Modifier.size(18.dp)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text("Open in Maps (needs internet)")
        }
    }
}

@Composable
private fun OfflineRadarCanvas(
    distanceMeters: Double?,
    relativeAngleDegrees: Float?,
    scaleMeters: Int,
    modifier: Modifier = Modifier
) {
    val ringColor = OutlineHairline
    val axisColor = OutlineHairline.copy(alpha = 0.7f)
    val carrierColor = CarrierTeal
    val victimColor = EmergencyRed
    val victimHalo = EmergencyRed.copy(alpha = 0.22f)
    val bgTint = Color(0xFFF0F4F8)

    Canvas(modifier = modifier) {
        val radius = min(size.width, size.height) / 2f - 8f
        val center = Offset(size.width / 2f, size.height / 2f)

        // Subtle radar dial background
        drawCircle(color = bgTint, radius = radius, center = center)

        // Concentric distance rings (25%, 50%, 75%, 100% of auto-selected scale)
        val dash = PathEffect.dashPathEffect(floatArrayOf(8f, 6f), 0f)
        listOf(0.25f, 0.5f, 0.75f, 1.0f).forEachIndexed { idx, frac ->
            drawCircle(
                color = if (idx == 3) DeepNavy.copy(alpha = 0.35f) else ringColor,
                radius = radius * frac,
                center = center,
                style = Stroke(width = if (idx == 3) 2f else 1.5f, pathEffect = if (idx == 3) null else dash)
            )
        }

        // Crosshair axes
        drawLine(axisColor, Offset(center.x, center.y - radius), Offset(center.x, center.y + radius), strokeWidth = 1.5f)
        drawLine(axisColor, Offset(center.x - radius, center.y), Offset(center.x + radius, center.y), strokeWidth = 1.5f)

        // Carrier (you) at center
        drawCircle(color = carrierColor.copy(alpha = 0.2f), radius = 16f, center = center)
        drawCircle(color = carrierColor, radius = 8f, center = center)

        // Victim red dot when distance & relative angle are available
        if (distanceMeters != null && relativeAngleDegrees != null) {
            val clampedRatio = (distanceMeters / scaleMeters.toDouble()).coerceIn(0.08, 0.94).toFloat()
            val rad = Math.toRadians(relativeAngleDegrees.toDouble())
            // 0 deg = straight up (negative Y), 90 deg = right (positive X)
            val vx = center.x + (sin(rad) * radius * clampedRatio).toFloat()
            val vy = center.y - (cos(rad) * radius * clampedRatio).toFloat()
            val victimOffset = Offset(vx, vy)

            drawLine(
                color = victimColor.copy(alpha = 0.45f),
                start = center,
                end = victimOffset,
                strokeWidth = 2.5f
            )
            drawCircle(color = victimHalo, radius = 20f, center = victimOffset)
            drawCircle(color = victimColor, radius = 10f, center = victimOffset)
        }
    }
}
