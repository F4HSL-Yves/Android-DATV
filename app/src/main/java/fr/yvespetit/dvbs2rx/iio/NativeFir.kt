package fr.yvespetit.dvbs2rx.iio

/** Filtre IQ natif ARM64 ; le filtrage Kotlin reste disponible en repli. */
internal object NativeFir {
    private val available by lazy {
        try {
            System.loadLibrary("dvbs2_ldpc")
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        }
    }

    fun filter(re: DoubleArray, im: DoubleArray, taps: DoubleArray): Pair<DoubleArray, DoubleArray>? {
        if (!available || re.size != im.size) return null
        val outRe = DoubleArray(re.size)
        val outIm = DoubleArray(re.size)
        if (!filterNative(re, im, taps, outRe, outIm, true)) return null
        return outRe to outIm
    }

    internal fun filterScalar(re: DoubleArray, im: DoubleArray, taps: DoubleArray): Pair<DoubleArray, DoubleArray>? {
        if (!available || re.size != im.size) return null
        val outRe = DoubleArray(re.size)
        val outIm = DoubleArray(re.size)
        if (!filterNative(re, im, taps, outRe, outIm, false)) return null
        return outRe to outIm
    }

    fun filterKotlin(input: DoubleArray, taps: DoubleArray): DoubleArray {
        val output = DoubleArray(input.size)
        for (index in input.indices) {
            var sum = 0.0
            val firstTap = maxOf(0, taps.size - 1 - index)
            for (tap in firstTap until taps.size) {
                sum += taps[tap] * input[index - (taps.size - 1 - tap)]
            }
            output[index] = sum
        }
        return output
    }

    private external fun filterNative(
        re: DoubleArray,
        im: DoubleArray,
        taps: DoubleArray,
        outRe: DoubleArray,
        outIm: DoubleArray,
        useNeon: Boolean,
    ): Boolean
}
