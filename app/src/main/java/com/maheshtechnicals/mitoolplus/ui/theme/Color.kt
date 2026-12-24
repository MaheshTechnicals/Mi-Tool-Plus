package com.maheshtechnicals.mitoolplus.ui.theme

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color

// Brand Accent — Xiaomi-inspired Orange
val MiOrange = Color(0xFFFF6900)
val MiOrangeLight = Color(0xFFFF8F3D)
val MiOrangeContainerDark = Color(0xFF4A2000)
val MiOrangeContainerLight = Color(0xFFFFE4D1)

// Accent and status colours come in two shades. The bright ones are made for dark surfaces; on white they are close to
// unreadable (about 2:1), so the light theme uses darker ones (at least 4.5:1). MiToolTheme picks the shade (audit E16).
internal var useLightPalette by mutableStateOf(false)

// Secondary — Electric Cyan / Slate Blue
val MiCyanBright = Color(0xFF38BDF8)
val MiCyan: Color get() = if (useLightPalette) Color(0xFF0369A1) else MiCyanBright
val MiCyanContainerDark = Color(0xFF0C364D)
val MiCyanContainerLight = Color(0xFFD9F2FF)

// Semantic Status Colors
val StatusSuccessBright = Color(0xFF22C55E)
val StatusSuccess: Color get() = if (useLightPalette) Color(0xFF15803D) else StatusSuccessBright
val StatusSuccessContainer = Color(0xFF10331F)
val StatusWarningBright = Color(0xFFF59E0B)
val StatusWarning: Color get() = if (useLightPalette) Color(0xFFB45309) else StatusWarningBright
val StatusWarningContainer = Color(0xFF3B2806)
val StatusDangerBright = Color(0xFFEF4444)
val StatusDanger: Color get() = if (useLightPalette) Color(0xFFB91C1C) else StatusDangerBright
val StatusDangerContainer = Color(0xFF3F1317)

// Dark Mode Surfaces (Deep Obsidian / Carbon)
val DarkBackground = Color(0xFF0B0E14)
val DarkSurface = Color(0xFF121620)
val DarkSurfaceVariant = Color(0xFF1A202E)
val DarkSurfaceHigh = Color(0xFF232B3D)
val DarkOutline = Color(0xFF2E384D)
val DarkTextPrimary = Color(0xFFF3F6FC)
val DarkTextSecondary = Color(0xFF9AA5BC)

// Light Mode Surfaces (Crisp Porcelain)
val LightBackground = Color(0xFFF6F8FB)
val LightSurface = Color(0xFFFFFFFF)
val LightSurfaceVariant = Color(0xFFEDF1F7)
val LightOutline = Color(0xFFD5DCE8)
val LightTextPrimary = Color(0xFF111827)
val LightTextSecondary = Color(0xFF5A657B)
