package fr.yvespetit.androiddatv

import android.net.Uri

internal enum class PreviewVideoSource(val title: String) { Camera("Caméra"), File("Fichiers"), Photos("Photos") }
internal enum class PreviewAudioSource(val title: String) {
    Soundtrack("Bande son"), Microphone("Micro"), Classic("Classic"), Jazz("Jazz");
    val radioUrl: String? get() = when (this) {
        Classic -> "https://stream.srg-ssr.ch/srgssr/rsc_de/aac/96"
        Jazz -> "https://stream.srg-ssr.ch/srgssr/rsj/aac/96"
        else -> null
    }
}
internal data class PreviewMedia(
    val uri: Uri,
    val name: String,
    val isVideo: Boolean,
    val hasAudio: Boolean,
    val width: Int,
    val height: Int,
    val rotation: Int = 0,
)
internal data class PreviewCameraSettings(
    val front: Boolean = false,
    val zoom: Float = 1f,
    val exposure: Int = 0,
    val autoFocus: Boolean = true,
    val autoExposure: Boolean = true,
    val autoWhiteBalance: Boolean = true,
    val torch: Boolean = false,
)
internal data class PreviewCameraLimits(
    val zoomMax: Float = 1f,
    val exposureMin: Int = 0,
    val exposureMax: Int = 0,
    val exposureStep: Float = 0f,
    val focus: Boolean = false,
    val exposureLock: Boolean = false,
    val whiteBalanceLock: Boolean = false,
    val torch: Boolean = false,
)

/** Normalized inset coordinates, shared by the preview and the TS compositor. */
internal fun clampOverlayCenter(value: Float, size: Float): Float =
    value.coerceIn(size / 2f, 1f - size / 2f)

/** Producer matrices can rotate the buffer; preserve its physical proportions. */
internal fun transformedCameraAspect(width: Int, height: Int, matrix: FloatArray, rotation: Int): Float {
    val producerSwapsAxes = kotlin.math.abs(matrix[1]) > kotlin.math.abs(matrix[0])
    val displaySwapsAxes = rotation % 180 != 0
    return if(producerSwapsAxes xor displaySwapsAxes) height.toFloat() / width
        else width.toFloat() / height
}
