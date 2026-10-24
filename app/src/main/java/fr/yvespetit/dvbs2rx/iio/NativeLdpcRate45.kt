package fr.yvespetit.dvbs2rx.iio

/** Pont JNI vers le décodeur natif du téléphone ; nul si la bibliothèque manque. */
internal object NativeLdpcRate45 {
    private val available by lazy {
        try {
            System.loadLibrary("dvbs2_ldpc")
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        }
    }

    fun decode(
        llr: FloatArray,
        offsets: IntArray,
        variables: IntArray,
        maxIterations: Int,
        normalization: Float = 0.80f,
    ): Dvbs2LdpcRate45.DecodeResult? {
        if (!available) return null
        val output = FloatArray(llr.size)
        val stats = IntArray(2)
        if (!decodeNative(llr, offsets, variables, maxIterations, normalization, output, stats)) return null
        return Dvbs2LdpcRate45.DecodeResult(output, stats[0], stats[1], stats[0] == 0, native = true)
    }

    fun syndrome(llr: FloatArray, offsets: IntArray, variables: IntArray): Int? {
        if (!available) return null
        return syndromeNative(llr, offsets, variables).takeIf { it >= 0 }
    }

    private external fun syndromeNative(
        llr: FloatArray,
        offsets: IntArray,
        variables: IntArray,
    ): Int

    private external fun decodeNative(
        llr: FloatArray,
        offsets: IntArray,
        variables: IntArray,
        maxIterations: Int,
        normalization: Float,
        output: FloatArray,
        stats: IntArray,
    ): Boolean
}
