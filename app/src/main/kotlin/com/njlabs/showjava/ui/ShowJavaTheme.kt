package com.njlabs.showjava.ui

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal val ShowJavaAccent = Color(0xFFF5B83D)

private val ink = Color(0xFF1D2226)
private val paper = Color(0xFFFAF9F6)
private val amberContainer = Color(0xFFFFE3AE)
private val onAmberContainer = Color(0xFF3D2A00)
private val darkAmberContainer = Color(0xFF5A4100)

private val light = lightColorScheme(
    primary = ink,
    onPrimary = Color.White,
    primaryContainer = amberContainer,
    onPrimaryContainer = onAmberContainer,
    inversePrimary = ShowJavaAccent,
    secondary = Color(0xFF6E767C),
    onSecondary = Color.White,
    secondaryContainer = amberContainer,
    onSecondaryContainer = onAmberContainer,
    tertiary = ink,
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFEFEEEA),
    onTertiaryContainer = ink,
    background = paper,
    onBackground = Color(0xFF1B1C1E),
    surface = Color.White,
    onSurface = Color(0xFF1B1C1E),
    onSurfaceVariant = Color(0xFF45474A),
    surfaceVariant = Color(0xFFEFEEEA),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = paper,
    surfaceContainer = Color(0xFFEFEEEA),
    surfaceContainerHigh = Color(0xFFE3E2DD),
    surfaceContainerHighest = Color(0xFFD3D2CD),
    surfaceTint = ink,
    outline = Color(0xFF75777A),
    outlineVariant = Color(0xFFE3E2DD),
    error = Color(0xFFBA1A1A),
    onError = Color.White,
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002),
)

private val dark = darkColorScheme(
    primary = Color(0xFFECEDEA),
    onPrimary = ink,
    primaryContainer = darkAmberContainer,
    onPrimaryContainer = amberContainer,
    inversePrimary = ink,
    secondary = Color(0xFFC4C6C9),
    onSecondary = ink,
    secondaryContainer = darkAmberContainer,
    onSecondaryContainer = amberContainer,
    tertiary = Color(0xFFECEDEA),
    onTertiary = ink,
    tertiaryContainer = Color(0xFF202427),
    onTertiaryContainer = Color(0xFFECEDEA),
    background = Color(0xFF121416),
    onBackground = Color(0xFFE3E3E0),
    surface = Color(0xFF1B1E21),
    onSurface = Color(0xFFE3E3E0),
    onSurfaceVariant = Color(0xFFC4C6C9),
    surfaceVariant = Color(0xFF2A2E32),
    surfaceContainerLowest = Color(0xFF0B0D0F),
    surfaceContainerLow = Color(0xFF171A1D),
    surfaceContainer = Color(0xFF202427),
    surfaceContainerHigh = Color(0xFF2A2E32),
    surfaceContainerHighest = Color(0xFF33373B),
    surfaceTint = Color(0xFFECEDEA),
    outline = Color(0xFF8E9195),
    outlineVariant = Color(0xFF33373B),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF5C1816),
    onErrorContainer = Color(0xFFFFDAD6),
)

private val materialTypography = Typography()
private val typography = materialTypography.copy(
    headlineLarge = materialTypography.headlineLarge.copy(fontWeight = FontWeight.Normal, letterSpacing = (-0.5).sp),
    headlineMedium = materialTypography.headlineMedium.copy(fontWeight = FontWeight.Normal, letterSpacing = (-0.3).sp),
    headlineSmall = materialTypography.headlineSmall.copy(fontWeight = FontWeight.Medium, letterSpacing = 0.sp),
    titleLarge = materialTypography.titleLarge.copy(fontWeight = FontWeight.Medium),
    titleMedium = materialTypography.titleMedium.copy(letterSpacing = 0.sp),
    titleSmall = materialTypography.titleSmall.copy(letterSpacing = 0.sp),
    labelLarge = materialTypography.labelLarge.copy(letterSpacing = 0.sp),
)
private val shapes = Shapes(
    extraSmall = RoundedCornerShape(4.dp),
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(12.dp),
    large = RoundedCornerShape(16.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

@Composable
internal fun ShowJavaTheme(useDark: Boolean, content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (useDark) dark else light,
        typography = typography,
        shapes = shapes,
        content = content,
    )
}
