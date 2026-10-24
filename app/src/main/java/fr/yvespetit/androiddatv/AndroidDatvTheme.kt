package fr.yvespetit.androiddatv

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

val DatvBlue = Color(0xFF0A84FF)
val DatvGreen = Color(0xFF30D158)
val DatvRed = Color(0xFFFF453A)

private val DatvDarkColors = darkColorScheme(
    primary = DatvBlue,
    onPrimary = Color.White,
    secondary = DatvGreen,
    error = DatvRed,
    background = Color(0xFF050506),
    onBackground = Color(0xFFF2F2F7),
    surface = Color(0xFF1C1C1E),
    onSurface = Color(0xFFF2F2F7),
    surfaceVariant = Color(0xFF2C2C2E),
    onSurfaceVariant = Color(0xFFD1D1D6),
    outline = Color(0xFF636366),
)

private val DatvShapes = Shapes(
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(18.dp),
)

@Composable
fun AndroidDatvTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = DatvDarkColors,
        shapes = DatvShapes,
        content = content,
    )
}
