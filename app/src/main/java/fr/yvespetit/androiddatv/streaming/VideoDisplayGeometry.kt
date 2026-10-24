package fr.yvespetit.androiddatv.streaming

/** Visible picture dimensions, including non-square pixels used by some DVB streams. */
internal fun videoDisplayAspectRatio(
    width: Int,
    height: Int,
    pixelWidth: Int = 1,
    pixelHeight: Int = 1,
): Float {
    if (width <= 0 || height <= 0) return 16f / 9f
    val pixelRatio = if (pixelWidth > 0 && pixelHeight > 0) {
        pixelWidth.toDouble() / pixelHeight
    } else 1.0
    return (width.toDouble() / height * pixelRatio).toFloat()
}
