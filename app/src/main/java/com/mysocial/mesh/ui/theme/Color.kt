package com.mysocial.mesh.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

data class FbColorScheme(
    val background: Color,
    val surface: Color,
    val surfaceElevated: Color,
    val border: Color,
    val divider: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textTertiary: Color,
    val blue: Color,
    val blueHover: Color,
    val blueLight: Color,
    val green: Color = Color(0xFF10B981),
    val greenLight: Color,
    val red: Color = Color(0xFFED4956),
    val redLight: Color,
    val amber: Color = Color(0xFFF77737),
    val amberLight: Color,
    val isDark: Boolean
)

val LightFbColorScheme = FbColorScheme(
    background = Color(0xFFF5F7FA),       // Calm Soft Neutral Canvas
    surface = Color(0xFFFFFFFF),          // Clean Elevated Tonal Surface
    surfaceElevated = Color(0xFFECEFF4),  // Subtle Neutral Pill / Chip Surface
    border = Color(0xFFE4E7EC),           // Soft Hairline Border
    divider = Color(0xFFEAECF0),          // Clean Separator
    textPrimary = Color(0xFF101828),      // Crisp Near-Black Ink
    textSecondary = Color(0xFF475467),    // Balanced Slate Secondary
    textTertiary = Color(0xFF667085),     // Calm Metadata Grey
    blue = Color(0xFF0095F6),             // Signature Action Blue
    blueHover = Color(0xFF1877F2),
    blueLight = Color(0xFFE6F4FF),        // Soft Ice Pill Tint
    green = Color(0xFF10B981),            // Crisp Mint Status
    greenLight = Color(0xFFE6F9F3),
    red = Color(0xFFF04438),              // Soft Coral Red (SOS / PTT)
    redLight = Color(0xFFFEECEB),
    amber = Color(0xFFF77737),            // Warm Sunset Amber
    amberLight = Color(0xFFFFF1EB),
    isDark = false
)

val DarkFbColorScheme = FbColorScheme(
    background = Color(0xFF0F1115),       // Deep Obsidian Canvas
    surface = Color(0xFF171A21),          // Calm Tonal Card Surface
    surfaceElevated = Color(0xFF21252F),  // Soft Elevated Pill / Chip
    border = Color(0xFF232730),           // Subtle Hairline Border
    divider = Color(0xFF232730),          // Subtle Hairline Separator
    textPrimary = Color(0xFFF2F4F7),      // Crisp Off-White
    textSecondary = Color(0xFF98A2B3),    // Muted Slate Secondary
    textTertiary = Color(0xFF667085),     // Calm Slate Metadata
    blue = Color(0xFF0095F6),             // Vibrant Action Blue
    blueHover = Color(0xFF60A5FA),
    blueLight = Color(0x260095F6),        // Soft Tonal Blue Pill
    green = Color(0xFF10B981),            // Mint Status Dot
    greenLight = Color(0x2410B981),
    red = Color(0xFFF04438),              // Soft Coral Red (SOS / PTT)
    redLight = Color(0x26F04438),
    amber = Color(0xFFF77737),
    amberLight = Color(0x26F77737),
    isDark = true
)

val AmoledFbColorScheme = FbColorScheme(
    background = Color(0xFF000000),       // Pure Pitch Black (OLED Zero Power)
    surface = Color(0xFF0E1014),          // Subtle OLED Tonal Card
    surfaceElevated = Color(0xFF181B22),  // Deep Elevated Action Chip / Pill
    border = Color(0xFF1F232C),           // Crisp Hairline Border
    divider = Color(0xFF1A1D24),          // Deep Hairline Separator
    textPrimary = Color(0xFFFFFFFF),      // High-Contrast Pure White
    textSecondary = Color(0xFFA0A8B8),    // Cool Light Slate
    textTertiary = Color(0xFF6B7280),     // Muted Metadata Grey
    blue = Color(0xFF0095F6),             // Action Blue
    blueHover = Color(0xFF60A5FA),
    blueLight = Color(0x260095F6),
    green = Color(0xFF10B981),
    greenLight = Color(0x2610B981),
    red = Color(0xFFF04438),
    redLight = Color(0x26F04438),
    amber = Color(0xFFF77737),
    amberLight = Color(0x26F77737),
    isDark = true
)

fun FbColorScheme.withAccent(accent: String): FbColorScheme {
    return when (accent) {
        "EMERALD" -> this.copy(
            blue = if (isDark) Color(0xFF10B981) else Color(0xFF059669),
            blueHover = if (isDark) Color(0xFF34D399) else Color(0xFF047857),
            blueLight = if (isDark) Color(0x2610B981) else Color(0xFFECFDF5)
        )
        "PURPLE" -> this.copy(
            blue = if (isDark) Color(0xFFA855F7) else Color(0xFF7C3AED),
            blueHover = if (isDark) Color(0xFFC084FC) else Color(0xFF6D28D9),
            blueLight = if (isDark) Color(0x26A855F7) else Color(0xFFF5F3FF)
        )
        "ROSE" -> this.copy(
            blue = if (isDark) Color(0xFFF43F5E) else Color(0xFFE11D48),
            blueHover = if (isDark) Color(0xFFFB7185) else Color(0xFFBE123C),
            blueLight = if (isDark) Color(0x26F43F5E) else Color(0xFFFFF1F2)
        )
        "AMBER" -> this.copy(
            blue = if (isDark) Color(0xFFF59E0B) else Color(0xFFD97706),
            blueHover = if (isDark) Color(0xFFFBBF24) else Color(0xFFB45309),
            blueLight = if (isDark) Color(0x26F59E0B) else Color(0xFFFEF3C7)
        )
        else -> this // Default Blue
    }
}

val LocalFbColors = staticCompositionLocalOf { DarkFbColorScheme }

// Dynamic Composable Color Accessors for seamless auto dark/light mode across entire app:
val FbBackground: Color
    @Composable get() = LocalFbColors.current.background

val FbSurface: Color
    @Composable get() = LocalFbColors.current.surface

val FbSurfaceElevated: Color
    @Composable get() = LocalFbColors.current.surfaceElevated

val FbBorder: Color
    @Composable get() = LocalFbColors.current.border

val FbDivider: Color
    @Composable get() = LocalFbColors.current.divider

val FbTextPrimary: Color
    @Composable get() = LocalFbColors.current.textPrimary

val FbTextSecondary: Color
    @Composable get() = LocalFbColors.current.textSecondary

val FbTextTertiary: Color
    @Composable get() = LocalFbColors.current.textTertiary

val FacebookBlue: Color
    @Composable get() = LocalFbColors.current.blue

val FacebookBlueHover: Color
    @Composable get() = LocalFbColors.current.blueHover

val FacebookBlueLight: Color
    @Composable get() = LocalFbColors.current.blueLight

// Accents & Badges (Standard dynamic or static colors)
val FbGreen: Color
    @Composable get() = LocalFbColors.current.green

val FbGreenLight: Color
    @Composable get() = LocalFbColors.current.greenLight

val FbRed: Color
    @Composable get() = LocalFbColors.current.red

val FbRedLight: Color
    @Composable get() = LocalFbColors.current.redLight

val FbAmber: Color
    @Composable get() = LocalFbColors.current.amber

val FbAmberLight: Color
    @Composable get() = LocalFbColors.current.amberLight

// Audience & Badge Colors
val BadgeNearbyBg: Color
    @Composable get() = LocalFbColors.current.blueLight

val BadgeNearbyText: Color
    @Composable get() = LocalFbColors.current.blue

val BadgeFriendsBg: Color
    @Composable get() = LocalFbColors.current.greenLight

val BadgeFriendsText: Color
    @Composable get() = LocalFbColors.current.green

val BadgeYouBg: Color
    @Composable get() = LocalFbColors.current.surfaceElevated

val BadgeYouText: Color
    @Composable get() = LocalFbColors.current.textSecondary

// Iconic Instagram Story Gradient
val InstagramStoryGradient = androidx.compose.ui.graphics.Brush.linearGradient(
    listOf(
        Color(0xFF833AB4), // Purple
        Color(0xFFC13584), // Magenta
        Color(0xFFE1306C), // Crimson
        Color(0xFFFD1D1D), // Red
        Color(0xFFF77737), // Warm Orange
        Color(0xFFFCAF45)  // Golden Yellow
    )
)
