package fr.yvespetit.dvbs2rx.iio

/** Matrice LDPC DVB-S2, trame normale, taux 4/5 (ETSI EN 302 307, table B.8). */
internal object Dvbs2LdpcRate45 {
    const val FRAME_BITS = 64_800
    const val DATA_BITS = 51_840
    const val PARITY_BITS = FRAME_BITS - DATA_BITS
    private const val GROUP_BITS = 360
    private const val Q = 36

    data class Syndrome(val failedChecks: Int, val totalChecks: Int = PARITY_BITS)

    data class DecodeResult(
        val llr: FloatArray,
        val failedChecks: Int,
        val iterations: Int,
        val converged: Boolean,
        val native: Boolean = false,
    )

    private data class TannerGraph(
        val checkOffsets: IntArray,
        val variables: IntArray,
    )

    private val graph: TannerGraph by lazy(::buildGraph)

    fun decodeOnDevice(
        llr: FloatArray,
        maxIterations: Int = 30,
        normalization: Float = 0.80f,
    ): DecodeResult {
        require(llr.size == FRAME_BITS)
        require(maxIterations >= 0)
        require(normalization > 0f && normalization <= 1f)
        return NativeLdpcRate45.decode(llr, graph.checkOffsets, graph.variables,
            maxIterations, normalization)
            ?: decodeLayered(llr, maxIterations, normalization)
    }

    /**
     * Calcule H.c sur les décisions dures. Un LLR positif représente 0 et un
     * LLR négatif représente 1. Une XFECFRAME valide donne zéro contrôle faux.
     */
    fun syndrome(llr: FloatArray): Syndrome {
        require(llr.size == FRAME_BITS)
        // Le graphe de Tanner est déjà construit pour min-sum. Son parcours
        // évite les divisions modulo et l'allocation d'un accumulateur à
        // chaque contrôle du syndrome (une fois par itération LDPC).
        val offsets = graph.checkOffsets
        val variables = graph.variables
        NativeLdpcRate45.syndrome(llr, offsets, variables)?.let { return Syndrome(it) }
        return syndromeKotlin(llr)
    }

    internal fun syndromeKotlin(llr: FloatArray): Syndrome {
        require(llr.size == FRAME_BITS)
        val offsets = graph.checkOffsets
        val variables = graph.variables
        var failed = 0
        for (check in 0 until PARITY_BITS) {
            var parity = 0
            for (edge in offsets[check] until offsets[check + 1]) {
                if (llr[variables[edge]] < 0f) parity = parity xor 1
            }
            failed += parity
        }
        return Syndrome(failed)
    }

    /**
     * Décodeur normalized min-sum pour la trame normale 4/5.
     *
     * Les messages sont regroupés par nœud de contrôle afin de ne parcourir
     * la matrice creuse qu'une fois par demi-itération. Le meilleur état est
     * conservé si les dernières itérations divergent.
     */
    fun decode(llr: FloatArray, maxIterations: Int = 30): DecodeResult {
        require(llr.size == FRAME_BITS)
        require(maxIterations >= 0)
        val initial = syndrome(llr).failedChecks
        if (initial == 0 || maxIterations == 0) {
            return DecodeResult(llr.copyOf(), initial, 0, initial == 0)
        }

        val checkOffsets = graph.checkOffsets
        val variables = graph.variables
        val checkToVariable = FloatArray(variables.size)
        val variableToCheck = FloatArray(variables.size) { edge -> llr[variables[edge]] }
        val posterior = llr.copyOf()
        var bestLlr = llr.copyOf()
        var bestFailed = initial
        var completedIterations = 0
        val normalization = 0.80f

        for (iteration in 1..maxIterations) {
            for (check in 0 until PARITY_BITS) {
                val start = checkOffsets[check]
                val end = checkOffsets[check + 1]
                var totalSign = 1
                var minimum = Float.POSITIVE_INFINITY
                var secondMinimum = Float.POSITIVE_INFINITY
                var minimumEdge = -1
                for (edge in start until end) {
                    val value = variableToCheck[edge]
                    if (value < 0f) totalSign = -totalSign
                    val magnitude = kotlin.math.abs(value)
                    if (magnitude < minimum) {
                        secondMinimum = minimum
                        minimum = magnitude
                        minimumEdge = edge
                    } else if (magnitude < secondMinimum) {
                        secondMinimum = magnitude
                    }
                }
                for (edge in start until end) {
                    val inputSign = if (variableToCheck[edge] < 0f) -1 else 1
                    val magnitude = if (edge == minimumEdge) secondMinimum else minimum
                    checkToVariable[edge] =
                        (normalization * totalSign * inputSign * magnitude).coerceIn(-64f, 64f)
                }
            }

            llr.copyInto(posterior)
            for (edge in variables.indices) {
                val variableIndex = variables[edge]
                posterior[variableIndex] += checkToVariable[edge]
            }
            for (edge in variables.indices) {
                variableToCheck[edge] =
                    (posterior[variables[edge]] - checkToVariable[edge]).coerceIn(-64f, 64f)
            }

            completedIterations = iteration
            val failed = syndrome(posterior).failedChecks
            if (failed < bestFailed) {
                bestFailed = failed
                bestLlr = posterior.copyOf()
            }
            if (failed == 0) {
                return DecodeResult(posterior.copyOf(), 0, iteration, true)
            }
            // Une trame réellement corrigeable chute vite vers zéro. Si même
            // après douze tours le meilleur syndrome n'a pas été divisé par
            // deux, les autres tours occupent le décodeur sans bénéfice utile.
            if (iteration >= 12 && bestFailed * 2 >= initial) break
        }
        return DecodeResult(bestLlr, bestFailed, completedIterations, false)
    }

    /** Min-sum « layered » : chaque contrôle met aussitôt à jour les LLR
     * postérieurs, que les contrôles suivants utilisent dans le même tour. */
    fun decodeLayered(
        llr: FloatArray,
        maxIterations: Int = 30,
        normalization: Float = 0.80f,
    ): DecodeResult {
        require(llr.size == FRAME_BITS)
        require(maxIterations >= 0)
        require(normalization > 0f && normalization <= 1f)
        val initial = syndrome(llr).failedChecks
        if (initial == 0 || maxIterations == 0) {
            return DecodeResult(llr.copyOf(), initial, 0, initial == 0)
        }

        val offsets = graph.checkOffsets
        val variables = graph.variables
        val checkToVariable = FloatArray(variables.size)
        val extrinsic = FloatArray(variables.size)
        val posterior = llr.copyOf()
        var bestLlr = llr.copyOf()
        var bestFailed = initial

        for (iteration in 1..maxIterations) {
            for (check in 0 until PARITY_BITS) {
                val start = offsets[check]
                val end = offsets[check + 1]
                var totalSign = 1
                var minimum = Float.POSITIVE_INFINITY
                var secondMinimum = Float.POSITIVE_INFINITY
                var minimumEdge = -1
                for (edge in start until end) {
                    val value = (posterior[variables[edge]] - checkToVariable[edge])
                        .coerceIn(-64f, 64f)
                    extrinsic[edge] = value
                    if (value < 0f) totalSign = -totalSign
                    val magnitude = kotlin.math.abs(value)
                    if (magnitude < minimum) {
                        secondMinimum = minimum
                        minimum = magnitude
                        minimumEdge = edge
                    } else if (magnitude < secondMinimum) {
                        secondMinimum = magnitude
                    }
                }
                for (edge in start until end) {
                    val sign = if (extrinsic[edge] < 0f) -1 else 1
                    val magnitude = if (edge == minimumEdge) secondMinimum else minimum
                    val updated = (normalization * totalSign * sign * magnitude)
                        .coerceIn(-64f, 64f)
                    val variable = variables[edge]
                    posterior[variable] += updated - checkToVariable[edge]
                    checkToVariable[edge] = updated
                }
            }

            val failed = syndrome(posterior).failedChecks
            if (failed < bestFailed) {
                bestFailed = failed
                bestLlr = posterior.copyOf()
            }
            if (failed == 0) return DecodeResult(posterior.copyOf(), 0, iteration, true)
            if (iteration >= 12 && bestFailed * 2 >= initial) {
                return DecodeResult(bestLlr, bestFailed, iteration, false)
            }
        }
        return DecodeResult(bestLlr, bestFailed, maxIterations, false)
    }

    private fun buildGraph(): TannerGraph {
        val degrees = IntArray(PARITY_BITS)
        fun count(check: Int) {
            degrees[check]++
        }
        for (group in seeds.indices) {
            for (withinGroup in 0 until GROUP_BITS) {
                count((group % Q + withinGroup * Q) % PARITY_BITS)
                for (seed in seeds[group]) {
                    count((seed + withinGroup * Q) % PARITY_BITS)
                }
            }
        }
        for (check in 0 until PARITY_BITS) {
            count(check)
            if (check > 0) count(check)
        }

        val offsets = IntArray(PARITY_BITS + 1)
        for (check in 0 until PARITY_BITS) {
            offsets[check + 1] = offsets[check] + degrees[check]
        }
        val variables = IntArray(offsets.last())
        val cursors = offsets.copyOf()
        fun add(check: Int, variableIndex: Int) {
            variables[cursors[check]++] = variableIndex
        }
        for (group in seeds.indices) {
            val base = group * GROUP_BITS
            for (withinGroup in 0 until GROUP_BITS) {
                val variableIndex = base + withinGroup
                add((group % Q + withinGroup * Q) % PARITY_BITS, variableIndex)
                for (seed in seeds[group]) {
                    add((seed + withinGroup * Q) % PARITY_BITS, variableIndex)
                }
            }
        }
        for (check in 0 until PARITY_BITS) {
            add(check, DATA_BITS + check)
            if (check > 0) add(check, DATA_BITS + check - 1)
        }
        return TannerGraph(offsets, variables)
    }

    private val seeds: Array<IntArray> = parseSeeds(
        """
        149 11212 5575 6360 12559 8108 8505 408 10026 12828
        5237 490 10677 4998 3869 3734 3092 3509 7703 10305
        8742 5553 2820 7085 12116 10485 564 7795 2972 2157
        2699 4304 8350 712 2841 3250 4731 10105 517 7516
        12067 1351 11992 12191 11267 5161 537 6166 4246 2363
        6828 7107 2127 3724 5743 11040 10756 4073 1011 3422
        11259 1216 9526 1466 10816 940 3744 2815 11506 11573
        4549 11507 1118 1274 11751 5207 7854 12803 4047 6484
        8430 4115 9440 413 4455 2262 7915 12402 8579 7052
        3885 9126 5665 4505 2343 253 4707 3742 4166 1556
        1704 8936 6775 8639 8179 7954 8234 7850 8883 8713
        11716 4344 9087 11264 2274 8832 9147 11930 6054 5455
        7323 3970 10329 2170 8262 3854 2087 12899 9497 11700
        4418 1467 2490 5841 817 11453 533 11217 11962 5251
        1541 4525 7976 3457 9536 7725 3788 2982 6307 5997
        11484 2739 4023 12107 6516 551 2572 6628 8150 9852
        6070 1761 4627 6534 7913 3730 11866 1813 12306 8249
        12441 5489 8748 7837 7660 2102 11341 2936 6712 11977
        10155 4210
        1010 10483
        8900 10250
        10243 12278
        7070 4397
        12271 3887
        11980 6836
        9514 4356
        7137 10281
        11881 2526
        1969 11477
        3044 10921
        2236 8724
        9104 6340
        7342 8582
        11675 10405
        6467 12775
        3186 12198
        9621 11445
        7486 5611
        4319 4879
        2196 344
        7527 6650
        10693 2440
        6755 2706
        5144 5998
        11043 8033
        4846 4435
        4157 9228
        12270 6562
        11954 7592
        7420 2592
        8810 9636
        689 5430
        920 1304
        1253 11934
        9559 6016
        312 7589
        4439 4197
        4002 9555
        12232 7779
        1494 8782
        10749 3969
        4368 3479
        6316 5342
        2455 3493
        12157 7405
        6598 11495
        11805 4455
        9625 2090
        4731 2321
        3578 2608
        8504 1849
        4027 1151
        5647 4935
        4219 1870
        10968 8054
        6970 5447
        3217 5638
        8972 669
        5618 12472
        1457 1280
        8868 3883
        8866 1224
        8371 5972
        266 4405
        3706 3244
        6039 5844
        7200 3283
        1502 11282
        12318 2202
        4523 965
        9587 7011
        2552 2051
        12045 10306
        11070 5104
        6627 6906
        9889 2121
        829 9701
        2201 1819
        6689 12925
        2139 8757
        12004 5948
        8704 3191
        8171 10933
        6297 7116
        616 7146
        5142 9761
        10377 8138
        7616 5811
        7285 9863
        7764 10867
        12343 9019
        4414 8331
        3464 642
        6960 2039
        786 3021
        710 2086
        7423 5601
        8120 4885
        12385 11990
        9739 10034
        424 10162
        1347 7597
        1450 112
        7965 8478
        8945 7397
        6590 8316
        6838 9011
        6174 9410
        255 113
        6197 5835
        12902 3844
        4377 3505
        5478 8672
        4453 2132
        9724 1380
        12131 11526
        12323 9511
        8231 1752
        497 9022
        9288 3080
        2481 7515
        2696 268
        4023 12341
        7108 5553
        """.trimIndent(),
    )

    private fun parseSeeds(text: String): Array<IntArray> {
        val rows = text.lineSequence()
            .filter { it.isNotBlank() }
            .map { line -> line.trim().split(Regex("\\s+")).map(String::toInt).toIntArray() }
            .toList()
            .toTypedArray()
        check(rows.size == DATA_BITS / GROUP_BITS) { "Table LDPC 4/5 incomplète: ${rows.size} lignes" }
        return rows
    }
}
