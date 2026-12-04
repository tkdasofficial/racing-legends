package com.example.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable

private val RacingDarkColorScheme = darkColorScheme(
    primary = AeroCyan,
    onPrimary = CockpitAbyss,
    secondary = TelemetrySilver,
    onSecondary = CockpitAbyss,
    tertiary = ApexRed,
    background = CockpitAbyss,
    onBackground = TungstenWhite,
    surface = CarbonPanelSolid,
    onSurface = TungstenWhite,
    surfaceVariant = CarbonPanel,
    onSurfaceVariant = TelemetryMuted,
    error = ApexRed
)

@Composable
fun RacingLegendsTheme(
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = RacingDarkColorScheme,
        typography = Typography,
        content = content
    )
}
