package app.callmeow.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val Ginger = Color(0xFFF2994A)
val GingerDeep = Color(0xFFD9782D)
val Cream = Color(0xFFFFF8F0)
val Ink = Color(0xFF2B2420)
val Night = Color(0xFF17130F)
val NightCard = Color(0xFF231E19)
val Mint = Color(0xFF3CB97A)
val Berry = Color(0xFFE5484D)

private val Light = lightColorScheme(
    primary = Ginger,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFFFE3C7),
    onPrimaryContainer = Ink,
    secondary = Color(0xFF8C6E58),
    background = Cream,
    onBackground = Ink,
    surface = Cream,
    onSurface = Ink,
    surfaceVariant = Color(0xFFF6EADC),
    onSurfaceVariant = Color(0xFF6E6158),
    surfaceContainer = Color(0xFFFBEFE2),
    surfaceContainerHigh = Color(0xFFF6E7D6),
    outline = Color(0xFFE2D3C3),
    error = Berry,
)

private val Dark = darkColorScheme(
    primary = Ginger,
    onPrimary = Color.White,
    primaryContainer = Color(0xFF4A3322),
    onPrimaryContainer = Color(0xFFFFE3C7),
    secondary = Color(0xFFCBB4A1),
    background = Night,
    onBackground = Color(0xFFF3EAE1),
    surface = Night,
    onSurface = Color(0xFFF3EAE1),
    surfaceVariant = NightCard,
    onSurfaceVariant = Color(0xFFB4A69A),
    surfaceContainer = NightCard,
    surfaceContainerHigh = Color(0xFF2C2620),
    outline = Color(0xFF3A322B),
    error = Berry,
)

@Composable
fun MeowTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) Dark else Light, content = content)
}
