package fr.yvespetit.dvbs2rx.iio

/** Découpe un flux IQ continu en fenêtres recouvrantes, même aux limites IIOD.
 * Le tableau remis au callback est réutilisé aussitôt après son retour. */
internal class IqWindowAssembler(
    private val bytesPerSample: Int,
    private val windowSamples: Int,
    private val overlapSamples: Int,
) {
    init {
        require(bytesPerSample > 0)
        require(windowSamples > 0)
        require(overlapSamples in 0 until windowSamples)
    }

    private val windowBytes = windowSamples * bytesPerSample
    private val overlapBytes = overlapSamples * bytesPerSample
    private val window = ByteArray(windowBytes)
    private var filledBytes = 0
    private var nextWindowStartSample = 0L

    fun accept(input: ByteArray, byteCount: Int, onWindow: (ByteArray, Long) -> Unit) {
        require(byteCount in 0..input.size && byteCount % bytesPerSample == 0)
        var offset = 0
        while (offset < byteCount) {
            val copied = minOf(windowBytes - filledBytes, byteCount - offset)
            input.copyInto(window, filledBytes, offset, offset + copied)
            filledBytes += copied
            offset += copied
            if (filledBytes == windowBytes) {
                onWindow(window, nextWindowStartSample)
                window.copyInto(window, 0, windowBytes - overlapBytes, windowBytes)
                filledBytes = overlapBytes
                nextWindowStartSample += windowSamples - overlapSamples
            }
        }
    }
}
