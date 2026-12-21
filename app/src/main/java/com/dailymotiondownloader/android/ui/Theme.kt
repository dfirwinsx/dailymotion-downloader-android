package com.dailymotiondownloader.android.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

// Palette mirrored from the Windows application's App.xaml.
val Bg = Color(0xFF0F1115)
val Panel = Color(0xFF141920)
val Card = Color(0xFF1A1F27)
val CardAlt = Color(0xFF232A35)
val Input = Color(0xFF10141A)
val Line = Color(0xFF2A313D)
val TextColor = Color(0xFFF3F5F8)
val Muted = Color(0xFF8E97A8)
val Accent = Color(0xFFE9B949)
val AccentHover = Color(0xFFF2C65D)
val AccentPressed = Color(0xFFCFA033)
val Danger = Color(0xFFE5484D)
val Success = Color(0xFF40D48D)
val Info = Color(0xFF5AA9FF)
val BodyText = Color(0xFFB9C2D0)

private val DarkScheme = darkColorScheme(
    primary = Accent,
    onPrimary = Color(0xFF111318),
    primaryContainer = Color(0xFF3A3020),
    onPrimaryContainer = Accent,
    secondary = CardAlt,
    onSecondary = TextColor,
    background = Bg,
    onBackground = TextColor,
    surface = Card,
    onSurface = TextColor,
    surfaceVariant = CardAlt,
    onSurfaceVariant = Muted,
    outline = Line,
    error = Danger,
    onError = Color(0xFF111318),
)

private val AppTypography = Typography(
    headlineSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 19.sp,
        lineHeight = 23.sp,
        color = TextColor,
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 17.sp,
        lineHeight = 21.sp,
        color = TextColor,
    ),
    titleSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 12.5.sp,
        lineHeight = 16.sp,
        color = TextColor,
    ),
    bodyLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        color = TextColor,
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        color = BodyText,
    ),
    bodySmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontSize = 11.sp,
        lineHeight = 15.sp,
        color = Muted,
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 10.sp,
        lineHeight = 12.sp,
        letterSpacing = 0.5.sp,
        color = Muted,
    ),
)

@Composable
fun DailymotionDownloaderTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = DarkScheme,
        typography = AppTypography,
        content = content,
    )
}
