package com.example.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

private val VidCraftDarkColorScheme = darkColorScheme(
    primary = VioletPrimary,
    onPrimary = NavyVoid,
    primaryContainer = VioletContainer,
    onPrimaryContainer = TextPrimary,
    secondary = CyanAccent,
    onSecondary = NavyVoid,
    secondaryContainer = CyanContainer,
    onSecondaryContainer = TextPrimary,
    tertiary = RoseAccent,
    onTertiary = NavyVoid,
    tertiaryContainer = RoseContainer,
    onTertiaryContainer = TextPrimary,
    background = NavyVoid,
    onBackground = TextPrimary,
    surface = NavyDeep,
    onSurface = TextPrimary,
    surfaceVariant = NavySurfaceElevated,
    onSurfaceVariant = TextSecondary,
    surfaceContainerLowest = NavyVoid,
    surfaceContainerLow = NavyDeep,
    surfaceContainer = NavySurface,
    surfaceContainerHigh = NavySurfaceElevated,
    surfaceContainerHighest = PurpleTwilight,
    outline = OutlineSubtle,
    outlineVariant = OutlineBright,
    error = CoralError,
    onError = NavyVoid,
    errorContainer = ErrorContainerDark,
    onErrorContainer = TextPrimary
)

val VidCraftShapes = Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(28.dp)
)

@Immutable
data class VidCraftExtendedColors(
    val backdropBrush: Brush,
    val cardGradientBrush: Brush,
    val primaryActionBrush: Brush,
    val glowBorderBrush: Brush,
    val success: Color,
    val warning: Color,
    val mutedText: Color
)

val LocalVidCraftColors = staticCompositionLocalOf {
    VidCraftExtendedColors(
        backdropBrush = Brush.verticalGradient(listOf(NavyVoid, NavyDeep, PurpleDeepGlow)),
        cardGradientBrush = Brush.linearGradient(listOf(NavySurface, PurpleTwilight)),
        primaryActionBrush = Brush.horizontalGradient(listOf(VioletBright, CyanAccent)),
        glowBorderBrush = Brush.linearGradient(listOf(VioletPrimary, CyanAccent, RoseAccent)),
        success = EmeraldSuccess,
        warning = AmberWarning,
        mutedText = TextMuted
    )
}

@Composable
fun VidCraftTheme(
    content: @Composable () -> Unit
) {
    val extendedColors = VidCraftExtendedColors(
        backdropBrush = Brush.verticalGradient(
            colors = listOf(NavyVoid, NavyDeep, PurpleDeepGlow.copy(alpha = 0.65f), NavyVoid)
        ),
        cardGradientBrush = Brush.linearGradient(
            colors = listOf(NavySurface, NavySurfaceElevated, PurpleTwilight.copy(alpha = 0.85f))
        ),
        primaryActionBrush = Brush.horizontalGradient(
            colors = listOf(VioletBright, VioletPrimary, CyanAccent)
        ),
        glowBorderBrush = Brush.linearGradient(
            colors = listOf(VioletBright.copy(alpha = 0.7f), CyanAccent.copy(alpha = 0.7f))
        ),
        success = EmeraldSuccess,
        warning = AmberWarning,
        mutedText = TextMuted
    )

    CompositionLocalProvider(LocalVidCraftColors provides extendedColors) {
        MaterialTheme(
            colorScheme = VidCraftDarkColorScheme,
            typography = VidCraftTypography,
            shapes = VidCraftShapes,
            content = content
        )
    }
}
