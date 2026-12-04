package com.monsoonmesh.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val MonsoonBg = Color(0xFF070D16)
val MonsoonSurface = Color(0xFF0F1726)
val MonsoonSurfaceVariant = Color(0xFF162235)
val MonsoonCyan = Color(0xFF38BDF8)
val MonsoonSosRed = Color(0xFFF87171)
val MonsoonSafeGreen = Color(0xFF4ADE80)
val MonsoonAmber = Color(0xFFFBBF24)
val MonsoonTextPrimary = Color(0xFFF1F5F9)
val MonsoonTextMuted = Color(0xFF94A3B8)

private val DarkEmergencyPalette = darkColorScheme(
    primary = MonsoonCyan,
    onPrimary = Color(0xFF041524),
    secondary = MonsoonAmber,
    onSecondary = Color(0xFF201500),
    tertiary = MonsoonSafeGreen,
    error = MonsoonSosRed,
    onError = Color(0xFF2C0606),
    background = MonsoonBg,
    onBackground = MonsoonTextPrimary,
    surface = MonsoonSurface,
    onSurface = MonsoonTextPrimary,
    surfaceVariant = MonsoonSurfaceVariant,
    onSurfaceVariant = MonsoonTextMuted
)

@Composable
fun MonsoonMeshTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = DarkEmergencyPalette,
        content = content
    )
}
