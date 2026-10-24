package fr.yvespetit.dvbs2rx.iio

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/** Extrait et désembrouille une XFECFRAME DVB-S2 QPSK (Gold code n=0). */
internal object Dvbs2FecFrameExtractor {
    private const val HEADER_SYMBOLS = 90
    private const val SLOT_SYMBOLS = 90
    private const val PILOT_SYMBOLS = 36
    private const val GOLD_PERIOD = 262_143
    private const val GOLD_OFFSET = 131_072
    private const val MAX_SCRAMBLED_SYMBOLS = 66_420
    private val preferredGoldCodes = intArrayOf(0, 10_949, 21_898, 32_847, 43_796, 54_745, 65_694)
    private val rotationsByCode = preferredGoldCodes.associateWith(::buildRotations)
    private val rotations = requireNotNull(rotationsByCode[0])
    private val swappedRotations = ByteArray(rotations.size) { index ->
        when (rotations[index].toInt()) {
            1 -> 2
            2 -> 1
            else -> rotations[index]
        }
    }

    fun extract(re: DoubleArray, im: DoubleArray, header: PlHeaderInfo): FecFrameInfo? {
        if (header.modcod !in 1..11) return null
        val frameLength = header.frameLengthSymbols ?: return null
        val measuredPreviousStart = header.adjacentSofSymbolIndex
            ?.takeIf { it < header.symbolIndex && header.adjacentSofCorrelation != null &&
                header.adjacentSofCorrelation >= 0.72 }
        val frameStart = listOfNotNull(
            header.symbolIndex,
            measuredPreviousStart,
            header.symbolIndex - frameLength,
            header.symbolIndex + frameLength,
        ).firstOrNull { it >= 0 && it + frameLength <= re.size } ?: return null
        return extractAt(re, im, header, frameStart)
    }

    /** Décode exactement la PLFRAME du SOF fourni, sans repli sur sa voisine. */
    fun extractAt(re: DoubleArray, im: DoubleArray, header: PlHeaderInfo): FecFrameInfo? {
        val frameLength = header.frameLengthSymbols ?: return null
        val frameStart = header.symbolIndex
        if (header.modcod !in 1..11 || frameStart < 0 ||
            frameStart + frameLength > re.size || re.size != im.size
        ) return null
        return extractAt(re, im, header, frameStart)
    }

    private fun extractAt(
        re: DoubleArray,
        im: DoubleArray,
        header: PlHeaderInfo,
        frameStart: Int,
    ): FecFrameInfo? {
        val extractionStartedNs = System.nanoTime()
        val fecBits = if (header.shortFrame) 16_200 else 64_800
        val dataSymbols = fecBits / 2
        val descrambledRe = DoubleArray(dataSymbols)
        val descrambledIm = DoubleArray(dataSymbols)
        val phaseRe = cos(-header.sofPhaseRadians)
        val phaseIm = sin(-header.sofPhaseRadians)
        var dataIndex = 0
        val slots = dataSymbols / SLOT_SYMBOLS
        for (slot in 0 until slots) {
            val pilotsBefore = if (header.pilots) slot / 16 else 0
            val physicalBase = slot * SLOT_SYMBOLS + pilotsBefore * PILOT_SYMBOLS
            for (withinSlot in 0 until SLOT_SYMBOLS) {
                val scramblingIndex = physicalBase + withinSlot
                val source = frameStart + HEADER_SYMBOLS + scramblingIndex
                var valueRe = re[source] * phaseRe - im[source] * phaseIm
                var valueIm = re[source] * phaseIm + im[source] * phaseRe
                when (rotations[scramblingIndex].toInt()) {
                    1 -> { val old = valueRe; valueRe = valueIm; valueIm = -old }
                    2 -> { valueRe = -valueRe; valueIm = -valueIm }
                    3 -> { val old = valueRe; valueRe = -valueIm; valueIm = old }
                }
                descrambledRe[dataIndex] = valueRe
                descrambledIm[dataIndex] = valueIm
                dataIndex++
            }
        }
        var axisSum = 0.0
        for (index in 0 until dataIndex) {
            axisSum += (abs(descrambledRe[index]) + abs(descrambledIm[index])) / 2.0
        }
        val axis = axisSum / max(dataIndex, 1)
        if (axis < 1e-9) return null
        var errorPower = 0.0
        for (index in 0 until dataIndex) {
            val idealRe = if (descrambledRe[index] >= 0.0) axis else -axis
            val idealIm = if (descrambledIm[index] >= 0.0) axis else -axis
            val errorRe = descrambledRe[index] - idealRe
            val errorIm = descrambledIm[index] - idealIm
            errorPower += errorRe * errorRe + errorIm * errorIm
        }
        val noisePerAxis = max(errorPower / (dataIndex * 2.0), axis * axis * 1e-4)
        val llrScale = 2.0 * axis / noisePerAxis
        val llr = FloatArray(fecBits)
        fillLlrs(llr, descrambledRe, descrambledIm, llrScale)
        var mapping: String? = null
        var mappingMs: Double? = null
        var ldpcDecodeMs: Double? = null
        var decodedFailedChecks: Int? = null
        var decodeIterations: Int? = null
        var decodeConverged = false
        var ldpcBackend: String? = null
        var bch: Dvbs2BchNormalRate45.Check? = null
        var bbFrame: BbFrameInfo? = null
        var ldpc = if (!header.shortFrame && header.modcod == 8) {
            Dvbs2LdpcRate45.syndrome(llr)
        } else null

        // Le SOF fixe la phase porteuse mais ne suffit pas à prouver la
        // convention exacte du mapper ni celle des deux bits du Gold code.
        // Le syndrome LDPC permet de lever ces ambiguïtés sans heuristique RF.
        if (ldpc != null) {
            val mappingStartedNs = System.nanoTime()
            var bestLlr = llr.copyOf()
            var best = requireNotNull(ldpc)
            var bestName = "Gold AB · -phase · IQ"
            val candidate = FloatArray(fecBits)
            // Le SOF et le mapper standard réduisent normalement l'ambiguïté
            // à quatre signes globaux. La recherche complète reste disponible
            // si ces quatre essais ont un syndrome de type aléatoire.
            for (invertMask in 1..3) {
                transformLlrs(
                    destination = candidate,
                    sourceRe = descrambledRe,
                    sourceIm = descrambledIm,
                    llrScale = llrScale,
                    candidateRotations = rotations,
                    reversePhase = false,
                    swapIq = false,
                    invertMask = invertMask,
                    pilots = header.pilots,
                )
                val result = Dvbs2LdpcRate45.syndrome(candidate)
                if (result.failedChecks < best.failedChecks) {
                    best = result
                    bestLlr = candidate.copyOf()
                    bestName = "Gold AB · -phase · IQ · inv$invertMask"
                }
            }
            if (best.failedChecks * 10 >= best.totalChecks * 3) {
                for (goldSwap in listOf(false, true)) {
                    val candidateRotations = if (goldSwap) swappedRotations else rotations
                    for (reversePhase in listOf(false, true)) {
                        for (swapIq in listOf(false, true)) {
                            for (invertMask in 0..3) {
                                transformLlrs(
                                    destination = candidate,
                                    sourceRe = descrambledRe,
                                    sourceIm = descrambledIm,
                                    llrScale = llrScale,
                                    candidateRotations = candidateRotations,
                                    reversePhase = reversePhase,
                                    swapIq = swapIq,
                                    invertMask = invertMask,
                                    pilots = header.pilots,
                                )
                                val result = Dvbs2LdpcRate45.syndrome(candidate)
                                if (result.failedChecks < best.failedChecks) {
                                    best = result
                                    bestLlr = candidate.copyOf()
                                    bestName = buildString {
                                        append(if (goldSwap) "Gold BA" else "Gold AB")
                                        append(if (reversePhase) " · +phase" else " · -phase")
                                        append(if (swapIq) " · QI" else " · IQ")
                                        if (invertMask != 0) append(" · inv$invertMask")
                                    }
                                }
                            }
                        }
                    }
                }
            }
            // Les séquences préférentielles DVB-S2X sont aussi utilisées par
            // certains modulateurs DVB-S2. Le PLHEADER ne transporte pas leur
            // index : seul le syndrome permet de les distinguer sans réglage
            // préalable. On conserve ici la convention standard et l'on teste
            // les huit ambiguïtés globales I/Q pour chaque index non nul.
            if (best.failedChecks * 10 >= best.totalChecks * 3) {
                for (goldCode in preferredGoldCodes.drop(1)) {
                    val candidateRotations = requireNotNull(rotationsByCode[goldCode])
                    for (swapIq in listOf(false, true)) {
                        for (invertMask in 0..3) {
                            transformLlrs(
                                destination = candidate,
                                sourceRe = descrambledRe,
                                sourceIm = descrambledIm,
                                llrScale = llrScale,
                                candidateRotations = candidateRotations,
                                reversePhase = false,
                                swapIq = swapIq,
                                invertMask = invertMask,
                                pilots = header.pilots,
                            )
                            val result = Dvbs2LdpcRate45.syndrome(candidate)
                            if (result.failedChecks < best.failedChecks) {
                                best = result
                                bestLlr = candidate.copyOf()
                                bestName = buildString {
                                    append("Gold n=")
                                    append(goldCode)
                                    append(if (swapIq) " · QI" else " · IQ")
                                    if (invertMask != 0) append(" · inv$invertMask")
                                }
                            }
                        }
                    }
                }
            }
            bestLlr.copyInto(llr)
            ldpc = best
            mapping = bestName
            mappingMs = (System.nanoTime() - mappingStartedNs) / 1_000_000.0
            // Un syndrome voisin de 50 % après toutes les hypothèses de
            // mapping est indiscernable d'une trame aléatoire. Trente tours
            // de min-sum ne peuvent pas créer un verrouillage à partir de là.
            if (shouldAttemptLdpcDecode(best.failedChecks, best.totalChecks)) {
                val ldpcStartedNs = System.nanoTime()
                val decoded = Dvbs2LdpcRate45.decodeOnDevice(llr)
                ldpcBackend = if (decoded.native) "natif" else "Kotlin"
                ldpcDecodeMs = (System.nanoTime() - ldpcStartedNs) / 1_000_000.0
                decoded.llr.copyInto(llr)
                decodedFailedChecks = decoded.failedChecks
                decodeIterations = decoded.iterations
                decodeConverged = decoded.converged
                if (decoded.converged) {
                    bch = Dvbs2BchNormalRate45.check(llr)
                    if (bch.valid) bbFrame = Dvbs2BasebandFrame.parse(llr)
                }
            } else {
                decodedFailedChecks = best.failedChecks
                decodeIterations = 0
                ldpcDecodeMs = 0.0
            }
        }
        var ones = 0
        var absoluteSum = 0.0
        for (value in llr) {
            if (value < 0f) ones++
            absoluteSum += abs(value.toDouble())
        }
        return FecFrameInfo(
            llr = llr,
            frameStartSymbol = frameStart,
            meanAbsoluteLlr = absoluteSum / fecBits,
            hardOneBits = ones,
            ldpcFailedChecks = ldpc?.failedChecks,
            ldpcTotalChecks = ldpc?.totalChecks,
            ldpcMapping = mapping,
            ldpcDecodedFailedChecks = decodedFailedChecks,
            ldpcIterations = decodeIterations,
            ldpcConverged = decodeConverged,
            bchFailedRemainderBits = bch?.failedRemainderBits,
            bchValid = bch?.valid == true,
            bbFrame = bbFrame,
            mappingMs = mappingMs,
            ldpcDecodeMs = ldpcDecodeMs,
            ldpcBackend = ldpcBackend,
            totalExtractMs = (System.nanoTime() - extractionStartedNs) / 1_000_000.0,
        )
    }

    internal fun shouldAttemptLdpcDecode(failedChecks: Int, totalChecks: Int): Boolean =
        failedChecks * 20 < totalChecks * 9

    private fun fillLlrs(
        destination: FloatArray,
        re: DoubleArray,
        im: DoubleArray,
        llrScale: Double,
    ) {
        for (index in re.indices) {
            destination[index * 2] = (re[index] * llrScale).coerceIn(-32.0, 32.0).toFloat()
            destination[index * 2 + 1] = (im[index] * llrScale).coerceIn(-32.0, 32.0).toFloat()
        }
    }

    /** Transforme la sortie du désembrouilleur historique vers une variante. */
    private fun transformLlrs(
        destination: FloatArray,
        sourceRe: DoubleArray,
        sourceIm: DoubleArray,
        llrScale: Double,
        candidateRotations: ByteArray,
        reversePhase: Boolean,
        swapIq: Boolean,
        invertMask: Int,
        pilots: Boolean,
    ) {
        for (index in sourceRe.indices) {
            val slot = index / SLOT_SYMBOLS
            val withinSlot = index % SLOT_SYMBOLS
            val pilotsBefore = if (pilots) slot / 16 else 0
            val scramblingIndex = slot * SLOT_SYMBOLS + pilotsBefore * PILOT_SYMBOLS + withinSlot
            val current = rotations[scramblingIndex].toInt()
            val candidate = candidateRotations[scramblingIndex].toInt()
            val delta = if (reversePhase) current + candidate else current - candidate
            var outRe: Double
            var outIm: Double
            when ((delta % 4 + 4) % 4) {
                1 -> { outRe = -sourceIm[index]; outIm = sourceRe[index] }
                2 -> { outRe = -sourceRe[index]; outIm = -sourceIm[index] }
                3 -> { outRe = sourceIm[index]; outIm = -sourceRe[index] }
                else -> { outRe = sourceRe[index]; outIm = sourceIm[index] }
            }
            if (swapIq) {
                val temporary = outRe
                outRe = outIm
                outIm = temporary
            }
            if (invertMask and 1 != 0) outRe = -outRe
            if (invertMask and 2 != 0) outIm = -outIm
            destination[index * 2] = (outRe * llrScale).coerceIn(-32.0, 32.0).toFloat()
            destination[index * 2 + 1] = (outIm * llrScale).coerceIn(-32.0, 32.0).toFloat()
        }
    }

    private fun buildRotations(goldCode: Int): ByteArray {
        val x = ByteArray(GOLD_PERIOD)
        val y = ByteArray(GOLD_PERIOD) { 1 }
        x[0] = 1
        for (index in 0 until GOLD_PERIOD - 18) {
            x[index + 18] = (x[index + 7].toInt() xor x[index].toInt()).toByte()
            y[index + 18] = (y[index + 10].toInt() xor y[index + 7].toInt() xor
                y[index + 5].toInt() xor y[index].toInt()).toByte()
        }
        val z = ByteArray(GOLD_PERIOD) { index ->
            (x[(index + goldCode) % GOLD_PERIOD].toInt() xor y[index].toInt()).toByte()
        }
        return ByteArray(MAX_SCRAMBLED_SYMBOLS) { index ->
            (2 * z[(index + GOLD_OFFSET) % GOLD_PERIOD] + z[index]).toByte()
        }
    }
}
