package fr.yvespetit.dvbs2rx.iio

/** Contrôle BCH(51840, 51648), t=12, d'une FECFRAME normale DVB-S2 4/5. */
internal object Dvbs2BchNormalRate45 {
    const val DATA_BITS = 51_648
    const val CODE_BITS = 51_840
    const val PARITY_BITS = CODE_BITS - DATA_BITS

    data class Check(val failedRemainderBits: Int, val valid: Boolean)

    internal val generator: BooleanArray by lazy {
        var product = booleanArrayOf(true)
        for (factorExponents in factors) {
            val factor = BooleanArray(17)
            for (exponent in factorExponents) factor[exponent] = true
            product = multiply(product, factor)
        }
        check(product.size == PARITY_BITS + 1)
        product
    }

    private val generatorMask: LongArray by lazy {
        LongArray(3).also { words ->
            for (degree in 0 until PARITY_BITS) {
                if (generator[degree]) {
                    val word = degree / 64
                    words[word] = words[word] or (1L shl (degree % 64))
                }
            }
        }
    }

    /** Les bits sont reçus dans l'ordre c0, c1… défini par EN 302 307-1. */
    fun check(llr: FloatArray): Check {
        require(llr.size >= CODE_BITS)
        // Registre polynomial de 192 bits, degré 0 dans le bit faible.
        // Le décalage entre trois Long remplace 192 mises à jour booléennes
        // pour chaque bit reçu, sans changer l'ordre des coefficients.
        val mask = generatorMask
        var low = 0L
        var middle = 0L
        var high = 0L
        for (index in 0 until CODE_BITS) {
            val feedback = (llr[index] < 0f) xor (high < 0L)
            high = (high shl 1) or (middle ushr 63)
            middle = (middle shl 1) or (low ushr 63)
            low = low shl 1
            if (feedback) {
                low = low xor mask[0]
                middle = middle xor mask[1]
                high = high xor mask[2]
            }
        }
        val failed = java.lang.Long.bitCount(low) +
            java.lang.Long.bitCount(middle) + java.lang.Long.bitCount(high)
        return Check(failed, failed == 0)
    }

    private fun multiply(left: BooleanArray, right: BooleanArray): BooleanArray {
        val result = BooleanArray(left.size + right.size - 1)
        for (leftIndex in left.indices) {
            if (!left[leftIndex]) continue
            for (rightIndex in right.indices) {
                if (right[rightIndex]) {
                    result[leftIndex + rightIndex] = !result[leftIndex + rightIndex]
                }
            }
        }
        return result
    }

    /** Table 6a, g1 à g12, ETSI EN 302 307-1. */
    private val factors = arrayOf(
        intArrayOf(0, 2, 3, 5, 16),
        intArrayOf(0, 1, 4, 5, 6, 8, 16),
        intArrayOf(0, 2, 3, 4, 5, 7, 8, 9, 10, 11, 16),
        intArrayOf(0, 2, 4, 6, 9, 11, 12, 14, 16),
        intArrayOf(0, 1, 2, 3, 5, 8, 9, 10, 11, 12, 16),
        intArrayOf(0, 2, 4, 5, 7, 8, 9, 10, 12, 13, 14, 15, 16),
        intArrayOf(0, 2, 5, 6, 8, 9, 10, 11, 13, 15, 16),
        intArrayOf(0, 1, 2, 5, 6, 8, 9, 12, 13, 14, 16),
        intArrayOf(0, 5, 7, 9, 10, 11, 16),
        intArrayOf(0, 1, 2, 5, 7, 8, 10, 12, 13, 14, 16),
        intArrayOf(0, 2, 3, 5, 9, 11, 12, 13, 16),
        intArrayOf(0, 1, 5, 6, 7, 9, 11, 12, 16),
    )
}
