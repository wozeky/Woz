package com.nuviorelay.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

object RelayColors {
    val Background = Color(0xFF0D1117)
    val Surface = Color(0xFF161B22)
    val SurfaceVariant = Color(0xFF1F2630)
    val Border = Color(0xFF2D3748)
    val CyanPrimary = Color(0xFF00D4FF)
    val CyanSecondary = Color(0xFF38BDF8)
    val CyanContainer = Color(0xFF0B2F3B)
    val TextPrimary = Color(0xFFF1F5F9)
    val TextSecondary = Color(0xFF94A3B8)
    val Success = Color(0xFF22C55E)
    val SuccessContainer = Color(0xFF0F2B1D)
    val Warning = Color(0xFFF59E0B)
    val WarningContainer = Color(0xFF33250A)
    val Error = Color(0xFFEF4444)
    val ErrorContainer = Color(0xFF351315)
}

private val DarkColorScheme = darkColorScheme(
    primary = RelayColors.CyanPrimary,
    onPrimary = Color(0xFF041A21),
    primaryContainer = RelayColors.CyanContainer,
    onPrimaryContainer = RelayColors.CyanPrimary,
    secondary = RelayColors.CyanSecondary,
    onSecondary = Color(0xFF041A21),
    secondaryContainer = RelayColors.SurfaceVariant,
    onSecondaryContainer = RelayColors.TextPrimary,
    background = RelayColors.Background,
    onBackground = RelayColors.TextPrimary,
    surface = RelayColors.Surface,
    onSurface = RelayColors.TextPrimary,
    surfaceVariant = RelayColors.SurfaceVariant,
    onSurfaceVariant = RelayColors.TextSecondary,
    outline = RelayColors.Border,
    error = RelayColors.Error,
    errorContainer = RelayColors.ErrorContainer,
    onError = Color.White
)

private val RelayTypography = Typography(
    headlineMedium = TextStyle(
        fontWeight = FontWeight.Bold,
        fontSize = 24.sp,
        lineHeight = 30.sp,
        color = RelayColors.TextPrimary
    ),
    titleLarge = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 18.sp,
        lineHeight = 24.sp,
        color = RelayColors.TextPrimary
    ),
    titleMedium = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 15.sp,
        lineHeight = 20.sp,
        color = RelayColors.TextPrimary
    ),
    bodyMedium = TextStyle(
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        color = RelayColors.TextPrimary
    ),
    bodySmall = TextStyle(
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        color = RelayColors.TextSecondary
    ),
    labelMedium = TextStyle(
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        color = RelayColors.TextSecondary
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Normal,
        fontSize = 11.sp,
        lineHeight = 15.sp,
        color = RelayColors.TextSecondary
    )
)

@Composable
fun NuvioRelayTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = DarkColorScheme,
        typography = RelayTypography,
        content = content
    )
}
