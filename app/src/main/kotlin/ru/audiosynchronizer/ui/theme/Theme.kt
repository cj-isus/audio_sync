package ru.audiosynchronizer.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val Ink = Color(0xFF0C161A)
val Surface = Color(0xFF17272C)
val Panel = Color(0xFF203338)
val Line = Color(0xFF2C4047)
val Paper = Color(0xFFF4F4ED)
val Muted = Color(0xFFA8BBC0)
val Amber = Color(0xFFFFC17E)
val Copper = Color(0xFF332B23)
val Mint = Color(0xFF87E2CD)
val Pine = Color(0xFF17342F)
val Coral = Color(0xFFFFB49F)

private val colors = darkColorScheme(
    primary = Mint, onPrimary = Ink, primaryContainer = Pine, onPrimaryContainer = Mint,
    secondary = Amber, onSecondary = Ink, secondaryContainer = Copper, onSecondaryContainer = Amber,
    background = Ink, onBackground = Paper, surface = Surface, onSurface = Paper,
    surfaceVariant = Panel, onSurfaceVariant = Muted, outline = Muted, outlineVariant = Line,
    error = Coral, onError = Ink, surfaceContainer = Surface, surfaceContainerHigh = Panel
)

@Composable
fun AudioSynchronizerTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = colors, content = content)
}
