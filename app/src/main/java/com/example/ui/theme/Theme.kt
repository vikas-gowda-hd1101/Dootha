package com.example.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp

private val DhootaLightColorScheme = lightColorScheme(
    primary = DeepNavy,
    onPrimary = OnDeepNavy,
    primaryContainer = DeepNavyContainer,
    onPrimaryContainer = OnDeepNavyContainer,
    secondary = CarrierTeal,
    onSecondary = OnCarrierTeal,
    secondaryContainer = CarrierTealContainer,
    onSecondaryContainer = OnCarrierTealContainer,
    tertiary = SuccessGreen,
    onTertiary = OnSuccessGreen,
    tertiaryContainer = SuccessContainer,
    onTertiaryContainer = OnSuccessContainer,
    error = EmergencyRed,
    onError = OnEmergencyRed,
    errorContainer = EmergencyRedContainer,
    onErrorContainer = OnEmergencyRedContainer,
    background = AppBackground,
    onBackground = OnSurfacePrimary,
    surface = AppBackground,
    onSurface = OnSurfacePrimary,
    surfaceVariant = SurfaceLow,
    onSurfaceVariant = OnSurfaceVariant,
    surfaceContainerLowest = SurfaceLowest,
    surfaceContainerLow = SurfaceLow,
    surfaceContainer = SurfaceContainer,
    surfaceContainerHigh = SurfaceHigh,
    outline = OutlinePrimary,
    outlineVariant = OutlineHairline
)

val DhootaShapes = Shapes(
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(12.dp),
    large = RoundedCornerShape(16.dp),
    extraLarge = RoundedCornerShape(24.dp)
)

@Composable
fun DhootaTheme(
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = DhootaLightColorScheme,
        typography = DhootaTypography,
        shapes = DhootaShapes,
        content = content
    )
}
