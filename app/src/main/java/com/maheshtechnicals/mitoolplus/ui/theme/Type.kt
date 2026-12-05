package com.maheshtechnicals.mitoolplus.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

private fun ts(weight: FontWeight, size: Int, line: Int, spacing: Double = 0.0) = TextStyle(
    fontFamily = FontFamily.SansSerif,
    fontWeight = weight,
    fontSize = size.sp,
    lineHeight = line.sp,
    letterSpacing = spacing.sp
)

/**
 * Compact, standard type scale. Body copy is 13-14sp, titles 15-17sp, screen titles 20sp.
 * Nothing in the app should need to exceed these sizes except the splash.
 */
val MiToolTypography = Typography(
    displaySmall = ts(FontWeight.Bold, 26, 32, -0.3),
    headlineMedium = ts(FontWeight.Bold, 20, 26, -0.2),
    headlineSmall = ts(FontWeight.SemiBold, 18, 24),
    titleLarge = ts(FontWeight.SemiBold, 17, 22),
    titleMedium = ts(FontWeight.SemiBold, 14, 20),
    titleSmall = ts(FontWeight.SemiBold, 13, 18),
    bodyLarge = ts(FontWeight.Normal, 14, 20),
    bodyMedium = ts(FontWeight.Normal, 13, 18),
    bodySmall = ts(FontWeight.Normal, 12, 16),
    labelLarge = ts(FontWeight.SemiBold, 13, 18),
    labelMedium = ts(FontWeight.Medium, 11, 14, 0.2),
    labelSmall = ts(FontWeight.Medium, 10, 13, 0.3)
)
