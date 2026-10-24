package fr.yvespetit.androiddatv

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import java.util.Locale
import kotlin.math.abs
import kotlin.math.round

internal fun boundedRfZoomOffset(offset: Offset, scale: Float, size: IntSize): Offset {
    if (scale <= 1f) return Offset.Zero
    val horizontal = (size.width * (scale - 1) / 2).coerceAtLeast(0f)
    val vertical = (size.height * (scale - 1) / 2).coerceAtLeast(0f)
    return Offset(offset.x.coerceIn(-horizontal,horizontal),offset.y.coerceIn(-vertical,vertical))
}
internal fun receivedFpsLabel(rate: Double?): String = when {
    rate == null || !rate.isFinite() -> "— fps"
    abs(rate - round(rate)) < .05 -> String.format(Locale.FRANCE,"%.0f fps",rate)
    else -> String.format(Locale.FRANCE,"%.2f fps",rate)
}
