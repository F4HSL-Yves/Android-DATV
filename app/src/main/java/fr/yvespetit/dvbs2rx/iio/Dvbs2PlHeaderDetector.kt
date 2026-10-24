package fr.yvespetit.dvbs2rx.iio

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/** Détection et décodage du PLHEADER DVB-S2 défini par ETSI EN 302 307-1 §5.5.2. */
internal object Dvbs2PlHeaderDetector {
    private const val HEADER_SYMBOLS = 90
    private const val SOF_SYMBOLS = 26
    private const val SOF_VALUE = 0x18D2E82
    private const val MIN_SOF_CORRELATION = 0.72
    private const val ADJACENT_SOF_SEARCH_RADIUS = 8
    private const val MIN_CONSECUTIVE_SOF_CORRELATION = 0.80
    private const val PLS_SCRAMBLER =
        "0111000110011101100000111100100101010011010000100010110111111010"

    private val generatorRows = arrayOf(
        "01010101010101010101010101010101",
        "00110011001100110011001100110011",
        "00001111000011110000111100001111",
        "00000000111111110000000011111111",
        "00000000000000001111111111111111",
        "11111111111111111111111111111111",
    )
    private val sofBits = IntArray(SOF_SYMBOLS) { index ->
        (SOF_VALUE ushr (SOF_SYMBOLS - 1 - index)) and 1
    }
    private val sofReference = piOverTwoBpskReference(sofBits)
    private val codewords = Array(128) { value -> encodePls(value) }

    fun detect(re: DoubleArray, im: DoubleArray): PlHeaderInfo? {
        if (re.size != im.size || re.size < HEADER_SYMBOLS) return null
        var bestStart = -1
        var bestNormalizedPower = 0.0
        for (start in 0..re.size - HEADER_SYMBOLS) {
            // La comparaison des corrélations ne nécessite ni racine carrée,
            // ni atan2, ni allocation d'objet pour chaque position explorée.
            val normalizedPower = sofNormalizedPowerAt(re, im, start)
            if (normalizedPower > bestNormalizedPower) {
                bestNormalizedPower = normalizedPower
                bestStart = start
            }
        }
        val bestCorrelation = sqrt(bestNormalizedPower / SOF_SYMBOLS)
        if (bestStart < 0 || bestCorrelation < MIN_SOF_CORRELATION) return null
        val bestPhase = sofMatchAt(re, im, bestStart).phase

        val phaseRe = cos(-bestPhase)
        val phaseIm = sin(-bestPhase)
        val softBits = DoubleArray(64)
        for (offset in 0 until 64) {
            val symbolIndex = bestStart + SOF_SYMBOLS + offset
            val correctedRe = re[symbolIndex] * phaseRe - im[symbolIndex] * phaseIm
            val correctedIm = re[symbolIndex] * phaseIm + im[symbolIndex] * phaseRe
            val referencePhase = if (offset % 2 == 0) PI / 4.0 else 3.0 * PI / 4.0
            softBits[offset] = correctedRe * cos(referencePhase) + correctedIm * sin(referencePhase)
        }

        var bestValue = 0
        var bestScore = Double.NEGATIVE_INFINITY
        for (value in codewords.indices) {
            var score = 0.0
            for (index in 0 until 64) {
                score += softBits[index] * if (codewords[value][index] == 0) 1.0 else -1.0
            }
            if (score > bestScore) {
                bestScore = score
                bestValue = value
            }
        }
        var errors = 0
        for (index in 0 until 64) {
            val hardBit = if (softBits[index] >= 0.0) 0 else 1
            if (hardBit != codewords[bestValue][index]) errors++
        }
        val modcod = bestValue ushr 2
        val shortFrame = (bestValue and 0b10) != 0
        val pilots = (bestValue and 0b1) != 0
        val frameLength = frameLengthSymbols(modcod, shortFrame, pilots)
        val adjacentMatch = frameLength?.let { length ->
            listOf(bestStart - length, bestStart + length)
                .flatMap { expected ->
                    (expected - ADJACENT_SOF_SEARCH_RADIUS..expected + ADJACENT_SOF_SEARCH_RADIUS).toList()
                }
                .filter { it >= 0 && it + SOF_SYMBOLS <= re.size }
                .map { index -> IndexedSofMatch(index, sofMatchAt(re, im, index)) }
                .maxByOrNull { it.match.correlation }
        }
        return PlHeaderInfo(
            symbolIndex = bestStart,
            sofCorrelation = bestCorrelation,
            modcod = modcod,
            shortFrame = shortFrame,
            pilots = pilots,
            bitErrors = errors,
            frameLengthSymbols = frameLength,
            adjacentSofCorrelation = adjacentMatch?.match?.correlation,
            adjacentSofSymbolIndex = adjacentMatch?.index,
            adjacentSofPhaseRadians = adjacentMatch?.match?.phase,
            sofPhaseRadians = bestPhase,
        )
    }

    /** SOF successifs au même MODCOD, de part et d'autre du verrou principal. */
    internal fun consecutiveHeaders(
        re: DoubleArray,
        im: DoubleArray,
        primary: PlHeaderInfo,
    ): List<PlHeaderInfo> {
        val frameLength = primary.frameLengthSymbols ?: return listOf(primary)
        val result = ArrayList<PlHeaderInfo>()
        result += primary
        for (direction in intArrayOf(-1, 1)) {
            var expected = primary.symbolIndex + direction * frameLength
            while (expected >= 0 && expected + HEADER_SYMBOLS <= re.size) {
                var bestIndex = -1
                var bestMatch: SofMatch? = null
                for (index in (expected - ADJACENT_SOF_SEARCH_RADIUS)..
                    (expected + ADJACENT_SOF_SEARCH_RADIUS)) {
                    if (index < 0 || index + HEADER_SYMBOLS > re.size) continue
                    val match = sofMatchAt(re, im, index)
                    if (bestMatch == null || match.correlation > bestMatch.correlation) {
                        bestMatch = match
                        bestIndex = index
                    }
                }
                val match = bestMatch ?: break
                if (match.correlation < MIN_CONSECUTIVE_SOF_CORRELATION) break
                result += primary.copy(
                    symbolIndex = bestIndex,
                    sofCorrelation = match.correlation,
                    sofPhaseRadians = match.phase,
                    adjacentSofCorrelation = null,
                    adjacentSofSymbolIndex = null,
                    adjacentSofPhaseRadians = null,
                )
                expected = bestIndex + direction * frameLength
            }
        }
        return result.sortedBy(PlHeaderInfo::symbolIndex)
    }

    /** Longueur totale PLHEADER + XFECFRAME + éventuels blocs pilotes. */
    internal fun frameLengthSymbols(modcod: Int, shortFrame: Boolean, pilots: Boolean): Int? {
        val bitsPerSymbol = when (modcod) {
            in 1..11 -> 2
            in 12..17 -> 3
            in 18..23 -> 4
            in 24..28 -> 5
            else -> return null
        }
        val fecFrameBits = if (shortFrame) 16_200 else 64_800
        val dataSymbols = fecFrameBits / bitsPerSymbol
        if (dataSymbols % 90 != 0) return null
        val slots = dataSymbols / 90
        val pilotBlocks = if (pilots) (slots - 1) / 16 else 0
        return HEADER_SYMBOLS + dataSymbols + pilotBlocks * 36
    }

    internal fun buildHeaderBits(modcod: Int, shortFrame: Boolean, pilots: Boolean): IntArray {
        require(modcod in 0..31)
        val value = (modcod shl 2) or (if (shortFrame) 2 else 0) or (if (pilots) 1 else 0)
        return sofBits + codewords[value]
    }

    internal fun modulateHeader(bits: IntArray): Pair<DoubleArray, DoubleArray> {
        val reference = piOverTwoBpskReference(bits)
        return DoubleArray(bits.size) { reference[it * 2] } to
            DoubleArray(bits.size) { reference[it * 2 + 1] }
    }

    private fun encodePls(value: Int): IntArray {
        val information = IntArray(7) { index -> (value ushr (6 - index)) and 1 }
        val encoded32 = IntArray(32)
        for (column in 0 until 32) {
            var bit = 0
            for (row in 0 until 6) {
                if (generatorRows[row][column] == '1') bit = bit xor information[row]
            }
            encoded32[column] = bit
        }
        val encoded64 = IntArray(64)
        for (index in 0 until 32) {
            encoded64[index * 2] = encoded32[index]
            encoded64[index * 2 + 1] = encoded32[index] xor information[6]
        }
        for (index in encoded64.indices) {
            encoded64[index] = encoded64[index] xor (PLS_SCRAMBLER[index] - '0')
        }
        return encoded64
    }

    private fun piOverTwoBpskReference(bits: IntArray): DoubleArray {
        val scale = 1.0 / sqrt(2.0)
        return DoubleArray(bits.size * 2).also { result ->
            for (index in bits.indices) {
                val sign = if (bits[index] == 0) 1.0 else -1.0
                if (index % 2 == 0) {
                    result[index * 2] = scale * sign
                    result[index * 2 + 1] = scale * sign
                } else {
                    result[index * 2] = -scale * sign
                    result[index * 2 + 1] = scale * sign
                }
            }
        }
    }

    private data class SofMatch(val correlation: Double, val phase: Double)
    private data class IndexedSofMatch(val index: Int, val match: SofMatch)

    private fun sofNormalizedPowerAt(re: DoubleArray, im: DoubleArray, start: Int): Double {
        var correlationRe = 0.0
        var correlationIm = 0.0
        var receivedEnergy = 0.0
        for (offset in 0 until SOF_SYMBOLS) {
            val receivedRe = re[start + offset]
            val receivedIm = im[start + offset]
            val referenceRe = sofReference[offset * 2]
            val referenceIm = sofReference[offset * 2 + 1]
            correlationRe += receivedRe * referenceRe + receivedIm * referenceIm
            correlationIm += receivedIm * referenceRe - receivedRe * referenceIm
            receivedEnergy += receivedRe * receivedRe + receivedIm * receivedIm
        }
        return (correlationRe * correlationRe + correlationIm * correlationIm) /
            max(receivedEnergy, 1e-12 / SOF_SYMBOLS)
    }

    private fun sofMatchAt(re: DoubleArray, im: DoubleArray, start: Int): SofMatch {
        var correlationRe = 0.0
        var correlationIm = 0.0
        var receivedEnergy = 0.0
        for (offset in 0 until SOF_SYMBOLS) {
            val receivedRe = re[start + offset]
            val receivedIm = im[start + offset]
            val referenceRe = sofReference[offset * 2]
            val referenceIm = sofReference[offset * 2 + 1]
            correlationRe += receivedRe * referenceRe + receivedIm * referenceIm
            correlationIm += receivedIm * referenceRe - receivedRe * referenceIm
            receivedEnergy += receivedRe * receivedRe + receivedIm * receivedIm
        }
        return SofMatch(
            correlation = sqrt(correlationRe * correlationRe + correlationIm * correlationIm) /
                sqrt(max(receivedEnergy * SOF_SYMBOLS, 1e-12)),
            phase = kotlin.math.atan2(correlationIm, correlationRe),
        )
    }
}
