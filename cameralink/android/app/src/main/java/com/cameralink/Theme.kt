package com.cameralink

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val Blue = Color(0xFF2F7BFF)
val BlueDark = Color(0xFF1D5FE0)
val Bg = Color(0xFF0B0D12)
val Panel = Color(0xFF151922)
val Panel2 = Color(0xFF1D2230)
val Line = Color(0xFF2A3142)
val TextMuted = Color(0xFF8B94A8)
val Green = Color(0xFF2EE59D)
val Amber = Color(0xFFFFB02E)
val Red = Color(0xFFFF4D5E)

private val Scheme = darkColorScheme(
    primary = Blue,
    onPrimary = Color.White,
    background = Bg,
    onBackground = Color(0xFFEEF1F8),
    surface = Panel,
    onSurface = Color(0xFFEEF1F8),
    surfaceVariant = Panel2,
    onSurfaceVariant = TextMuted,
    outline = Line,
    error = Red,
)

@Composable
fun CameraLinkTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = Scheme, content = content)
}
