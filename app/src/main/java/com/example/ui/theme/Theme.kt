package com.example.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp

private val MiCameraDarkColorScheme = darkColorScheme(
    primary = GoogleTvFocusBlue,
    onPrimary = PureWhite,
    secondary = LiveGreen,
    onSecondary = OledCanvas,
    tertiary = ReconnectingAmber,
    background = OledCanvas,
    onBackground = CinemaTextPrimary,
    surface = OledSurface,
    onSurface = CinemaTextPrimary,
    surfaceVariant = OledSurfaceElevated,
    onSurfaceVariant = CinemaTextSecondary,
    error = ErrorRed,
    onError = PureWhite,
)

private val MiCameraShapes = Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

@Composable
fun MiCameraTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = MiCameraDarkColorScheme,
        typography = MiCameraTypography,
        shapes = MiCameraShapes,
        content = content,
    )
}
