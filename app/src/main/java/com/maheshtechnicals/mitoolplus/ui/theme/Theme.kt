package com.maheshtechnicals.mitoolplus.ui.theme

import android.graphics.Color as AndroidColor
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.LocalActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.ui.unit.dp
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.graphics.Color

private val DarkColorScheme = darkColorScheme(
    primary = MiOrange,
    onPrimary = Color.White,
    primaryContainer = MiOrangeContainerDark,
    onPrimaryContainer = MiOrangeLight,
    secondary = MiCyanBright,
    onSecondary = Color(0xFF062030),
    secondaryContainer = MiCyanContainerDark,
    onSecondaryContainer = MiCyanBright,
    background = DarkBackground,
    onBackground = DarkTextPrimary,
    surface = DarkSurface,
    onSurface = DarkTextPrimary,
    surfaceVariant = DarkSurfaceVariant,
    onSurfaceVariant = DarkTextSecondary,
    surfaceContainerLowest = DarkBackground,
    surfaceContainerLow = DarkSurface,
    surfaceContainer = DarkSurface,
    surfaceContainerHigh = DarkSurfaceHigh,
    surfaceContainerHighest = DarkSurfaceHigh,
    surfaceTint = Color.Transparent,
    outlineVariant = DarkOutline,
    outline = DarkOutline,
    error = StatusDangerBright,
    onError = Color.White,
    errorContainer = StatusDangerContainer,
    onErrorContainer = Color(0xFFFCA5A5)
)

private val LightColorScheme = lightColorScheme(
    primary = MiOrange,
    onPrimary = Color.White,
    primaryContainer = MiOrangeContainerLight,
    onPrimaryContainer = Color(0xFF7A2E00),
    secondary = Color(0xFF0284C7),
    onSecondary = Color.White,
    secondaryContainer = MiCyanContainerLight,
    onSecondaryContainer = Color(0xFF075985),
    background = LightBackground,
    onBackground = LightTextPrimary,
    surface = LightSurface,
    onSurface = LightTextPrimary,
    surfaceVariant = LightSurfaceVariant,
    onSurfaceVariant = LightTextSecondary,
    surfaceContainerLowest = LightSurface,
    surfaceContainerLow = LightSurface,
    surfaceContainer = LightSurface,
    surfaceContainerHigh = LightSurface,
    surfaceContainerHighest = LightSurfaceVariant,
    surfaceTint = Color.Transparent,
    outlineVariant = LightOutline,
    outline = LightOutline,
    error = Color(0xFFB91C1C),
    onError = Color.White
)

/** Shared layout tokens so every screen uses the same spacing, radii and control heights. */
object Dimens {
    val ScreenPadding = 16.dp
    val CardPadding = 14.dp
    val SectionGap = 12.dp
    val ItemGap = 8.dp
    val CardRadius = 16.dp
    val ControlRadius = 12.dp
    val ButtonHeight = 44.dp
    val IconSm = 16.dp
    val IconMd = 20.dp
    val IconTile = 40.dp
    /** Max content width so phones in landscape, foldables and tablets don't stretch the layout. */
    val MaxContentWidth = 640.dp
}

private val MiToolShapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(12.dp),
    large = RoundedCornerShape(16.dp),
    extraLarge = RoundedCornerShape(16.dp)
)

enum class AppThemeMode { SYSTEM, DARK, LIGHT }

@Composable
fun MiToolTheme(
    themeMode: AppThemeMode = AppThemeMode.DARK,
    content: @Composable () -> Unit
) {
    val darkTheme = when (themeMode) {
        AppThemeMode.SYSTEM -> isSystemInDarkTheme()
        AppThemeMode.DARK -> true
        AppThemeMode.LIGHT -> false
    }

    if (useLightPalette == darkTheme) useLightPalette = !darkTheme   // set before any child reads the colours
    val colorScheme = if (darkTheme) DarkColorScheme else LightColorScheme
    // System bar icons follow the APP theme, not the system one. enableEdgeToEdge keeps the detector and applies it again
    // after rotation; setting the flags by hand left dark icons on a dark bar there, and on Android 8-9 white navigation
    // buttons on a white bar.
    val activity = LocalActivity.current as? ComponentActivity
    if (activity != null) {
        // Keyed on the configuration too: after rotation the activity re-applies the style it started with, and this
        // must run again after that.
        DisposableEffect(activity, darkTheme, LocalConfiguration.current) {
            activity.enableEdgeToEdge(
                statusBarStyle = SystemBarStyle.auto(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT) { darkTheme },
                navigationBarStyle = SystemBarStyle.auto(
                    AndroidColor.argb(0xe6, 0xFF, 0xFF, 0xFF),
                    AndroidColor.argb(0x80, 0x1b, 0x1b, 0x1b)
                ) { darkTheme }
            )
            onDispose { }
        }
    }

    MaterialTheme(
        colorScheme = colorScheme,
        typography = MiToolTypography,
        shapes = MiToolShapes,
        content = content
    )
}
