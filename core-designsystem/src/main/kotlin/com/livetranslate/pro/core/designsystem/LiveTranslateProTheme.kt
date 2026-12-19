package com.livetranslate.pro.core.designsystem

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

object LtpColors {
    // Deep graphite-blue instrument aesthetic
    val GraphiteBg = Color(0xFF0A101D)
    val GraphiteSurface = Color(0xFF11192B)
    val GraphiteSurfaceElevated = Color(0xFF18243D)
    val GraphiteBorder = Color(0xFF253554)
    val CyanAccent = Color(0xFF00D2FF)
    val CyanMuted = Color(0xFF0A3A4A)
    val AmberAccent = Color(0xFFFFB020)
    val AmberMuted = Color(0xFF3D2D0E)
    val EmeraldOk = Color(0xFF22D397)
    val CrimsonAlert = Color(0xFFFF4D6A)
    val TextPrimaryDark = Color(0xFFF3F7FF)
    val TextSecondaryDark = Color(0xFF94A3B8)

    // Clean light instrument theme
    val LightBg = Color(0xFFF3F6FB)
    val LightSurface = Color(0xFFFFFFFF)
    val LightSurfaceElevated = Color(0xFFE9EFF8)
    val LightCyanPrimary = Color(0xFF007EA7)
    val LightAmberSecondary = Color(0xFFB46900)
    val TextPrimaryLight = Color(0xFF0F172A)
    val TextSecondaryLight = Color(0xFF475569)
}

private val DarkInstrumentScheme = darkColorScheme(
    primary = LtpColors.CyanAccent,
    onPrimary = Color(0xFF001F28),
    primaryContainer = LtpColors.CyanMuted,
    onPrimaryContainer = LtpColors.CyanAccent,
    secondary = LtpColors.AmberAccent,
    onSecondary = Color(0xFF261900),
    secondaryContainer = LtpColors.AmberMuted,
    onSecondaryContainer = LtpColors.AmberAccent,
    tertiary = LtpColors.EmeraldOk,
    background = LtpColors.GraphiteBg,
    onBackground = LtpColors.TextPrimaryDark,
    surface = LtpColors.GraphiteSurface,
    onSurface = LtpColors.TextPrimaryDark,
    surfaceVariant = LtpColors.GraphiteSurfaceElevated,
    onSurfaceVariant = LtpColors.TextSecondaryDark,
    outline = LtpColors.GraphiteBorder,
    error = LtpColors.CrimsonAlert,
    onError = Color.White
)

private val LightInstrumentScheme = lightColorScheme(
    primary = LtpColors.LightCyanPrimary,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFD6F3FF),
    onPrimaryContainer = Color(0xFF003547),
    secondary = LtpColors.LightAmberSecondary,
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFFFECC7),
    onSecondaryContainer = Color(0xFF3E2400),
    tertiary = Color(0xFF0F8B62),
    background = LtpColors.LightBg,
    onBackground = LtpColors.TextPrimaryLight,
    surface = LtpColors.LightSurface,
    onSurface = LtpColors.TextPrimaryLight,
    surfaceVariant = LtpColors.LightSurfaceElevated,
    onSurfaceVariant = LtpColors.TextSecondaryLight,
    outline = Color(0xFFCBD5E1),
    error = Color(0xFFDC2626),
    onError = Color.White
)

private val InstrumentTypography = Typography(
    headlineMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 24.sp,
        lineHeight = 30.sp,
        letterSpacing = (-0.3).sp
    ),
    titleLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 20.sp,
        lineHeight = 26.sp
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 16.sp,
        lineHeight = 22.sp
    ),
    bodyLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 16.sp,
        lineHeight = 23.sp
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp
    ),
    labelLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 13.sp,
        letterSpacing = 0.2.sp
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.1.sp
    )
)

@Composable
fun LiveTranslateProTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkInstrumentScheme else LightInstrumentScheme,
        typography = InstrumentTypography,
        content = content
    )
}
