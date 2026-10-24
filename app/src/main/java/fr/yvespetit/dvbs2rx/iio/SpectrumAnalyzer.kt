package fr.yvespetit.dvbs2rx.iio

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

internal object SpectrumAnalyzer {
    const val FFT_SIZE = 2_048

    data class Detection(
        val noiseFloorDb: Float,
        val peakAboveNoiseDb: Float,
        val signal: DetectedSignal?,
    )

    fun analyze(iq: ByteArray, littleEndian: Boolean): FloatArray {
        require(iq.size >= FFT_SIZE * 4) { "Bloc IQ trop court pour la FFT." }
        val re = DoubleArray(FFT_SIZE)
        val im = DoubleArray(FFT_SIZE)
        val samples = ByteBuffer.wrap(iq)
            .order(if (littleEndian) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN)
            .asShortBuffer()

        for (index in 0 until FFT_SIZE) {
            val window = 0.5 - 0.5 * cos(2.0 * PI * index / (FFT_SIZE - 1))
            re[index] = samples.get().toDouble() / 2048.0 * window
            im[index] = samples.get().toDouble() / 2048.0 * window
        }
        fft(re, im)

        return FloatArray(FFT_SIZE) { outputIndex ->
            val fftIndex = (outputIndex + FFT_SIZE / 2) % FFT_SIZE
            val magnitude = sqrt(re[fftIndex] * re[fftIndex] + im[fftIndex] * im[fftIndex])
            (20.0 * log10(max(magnitude / (FFT_SIZE / 2.0), 1e-9))).toFloat()
        }
    }

    fun analyzeCs8(iq: ByteArray): FloatArray {
        require(iq.size >= FFT_SIZE * 2) { "Bloc IQ CS8 trop court pour la FFT." }
        val re = DoubleArray(FFT_SIZE)
        val im = DoubleArray(FFT_SIZE)
        for (index in 0 until FFT_SIZE) {
            val window = 0.5 - 0.5 * cos(2.0 * PI * index / (FFT_SIZE - 1))
            re[index] = iq[index * 2].toDouble() / 128.0 * window
            im[index] = iq[index * 2 + 1].toDouble() / 128.0 * window
        }
        fft(re, im)
        return FloatArray(FFT_SIZE) { outputIndex ->
            val fftIndex = (outputIndex + FFT_SIZE / 2) % FFT_SIZE
            val magnitude = sqrt(re[fftIndex] * re[fftIndex] + im[fftIndex] * im[fftIndex])
            (20.0 * log10(max(magnitude / (FFT_SIZE / 2.0), 1e-9))).toFloat()
        }
    }

    fun detectSignal(
        binsDb: FloatArray,
        centerFrequencyHz: Long,
        sampleRateHz: Long,
        compensatePassband: Boolean = true,
    ): Detection {
        require(binsDb.isNotEmpty())
        val smoothed = FloatArray(binsDb.size)
        val radius = 4
        for (index in binsDb.indices) {
            var linearSum = 0.0
            var count = 0
            for (neighbor in maxOf(0, index - radius)..minOf(binsDb.lastIndex, index + radius)) {
                linearSum += Math.pow(10.0, binsDb[neighbor] / 10.0)
                count++
            }
            smoothed[index] = (10.0 * log10(linearSum / count)).toFloat()
        }

        val rawSorted = smoothed.copyOf().apply { sort() }
        // Une porteuse SR1500 occupe 72 % d'une acquisition à 2,5 MS/s.
        // Le 55e percentile se trouve alors dans le signal ; le 20e reste
        // représentatif des zones de bruit disponibles sur les deux côtés.
        val rawNoiseFloor = rawSorted[(rawSorted.size * 20) / 100]
        val flattened = if (compensatePassband) {
            removePassbandShape(smoothed, sampleRateHz)
        } else {
            smoothed
        }
        val sorted = flattened.copyOf().apply { sort() }
        val noiseFloor = sorted[(sorted.size * 20) / 100]
        val peakAboveNoise = (flattened.maxOrNull() ?: noiseFloor) - noiseFloor
        val matchedSignal = detectStandardRateSignal(
            binsDb = flattened,
            noiseFloorDb = noiseFloor,
            peakAboveNoiseDb = peakAboveNoise,
            centerFrequencyHz = centerFrequencyHz,
            sampleRateHz = sampleRateHz,
        )
        if (matchedSignal != null) {
            return Detection(rawNoiseFloor, peakAboveNoise, matchedSignal)
        }
        val threshold = noiseFloor + DETECTION_THRESHOLD_DB
        val minimumBins = maxOf(48, binsDb.size / 64)
        var bestStart = -1
        var bestEnd = -1
        var bestScore = 0.0
        var index = 0
        while (index < flattened.size) {
            if (flattened[index] < threshold) {
                index++
                continue
            }
            val start = index
            var lastAboveThreshold = index
            var gap = 0
            var score = 0.0
            while (index < flattened.size) {
                if (flattened[index] >= threshold) {
                    score += flattened[index] - threshold
                    lastAboveThreshold = index
                    gap = 0
                } else {
                    gap++
                    if (gap > MAX_GAP_BINS) break
                }
                index++
            }
            val end = lastAboveThreshold
            if (end - start + 1 >= minimumBins && score > bestScore) {
                bestStart = start
                bestEnd = end
                bestScore = score
            }
        }

        if (bestStart < 0) return Detection(rawNoiseFloor, peakAboveNoise, null)
        val peak = flattened.slice(bestStart..bestEnd).maxOrNull() ?: noiseFloor
        if (peak - noiseFloor < MINIMUM_SNR_DB) {
            return Detection(rawNoiseFloor, peakAboveNoise, null)
        }

        val binWidth = sampleRateHz.toDouble() / binsDb.size
        val noiseLinear = Math.pow(10.0, noiseFloor / 10.0)
        val excessPower = DoubleArray(bestEnd - bestStart + 1) { offset ->
            max(0.0, Math.pow(10.0, flattened[bestStart + offset] / 10.0) - noiseLinear)
        }
        val totalExcessPower = excessPower.sum()
        var occupiedStart = bestStart
        var occupiedEnd = bestEnd
        if (totalExcessPower > 0.0) {
            val tailPower = totalExcessPower * OCCUPIED_POWER_TAIL
            var accumulated = 0.0
            for (offset in excessPower.indices) {
                accumulated += excessPower[offset]
                if (accumulated >= tailPower) {
                    occupiedStart = bestStart + offset
                    break
                }
            }
            accumulated = 0.0
            for (offset in excessPower.indices.reversed()) {
                accumulated += excessPower[offset]
                if (accumulated >= tailPower) {
                    occupiedEnd = bestStart + offset
                    break
                }
            }
        }
        var weightedIndex = 0.0
        var weightSum = 0.0
        for (bin in occupiedStart..occupiedEnd) {
            val weight = max(0.0, Math.pow(10.0, flattened[bin] / 10.0) - noiseLinear)
            weightedIndex += bin * weight
            weightSum += weight
        }
        val centerBin = if (weightSum > 0.0) {
            weightedIndex / weightSum
        } else {
            (occupiedStart + occupiedEnd) / 2.0
        }
        val signalCenter = centerFrequencyHz + (centerBin - binsDb.size / 2.0) * binWidth
        if (kotlin.math.abs(signalCenter - centerFrequencyHz) > CENTER_SEARCH_RANGE_HZ) {
            return Detection(rawNoiseFloor, peakAboveNoise, null)
        }
        val bandwidth = (occupiedEnd - occupiedStart + 1) * binWidth
        val rawSymbolRate = bandwidth / ASSUMED_ROLLOFF_FACTOR
        return Detection(
            noiseFloorDb = rawNoiseFloor,
            peakAboveNoiseDb = peakAboveNoise,
            signal = DetectedSignal(
                centerFrequencyHz = signalCenter,
                bandwidthHz = bandwidth,
                estimatedSymbolRate = nearestStandardSymbolRate(rawSymbolRate),
                snrDb = peak - noiseFloor,
            ),
        )
    }

    private fun removePassbandShape(binsDb: FloatArray, sampleRateHz: Long): FloatArray {
        // La réponse analogique AD9361 n'est pas purement parabolique ; le
        // quatrième ordre conserve une bonne estimation même avec le centre
        // largement exclu pour protéger une porteuse DVB-S2 large.
        val degree = 4
        val terms = degree + 1
        val matrix = Array(terms) { DoubleArray(terms) }
        val vector = DoubleArray(terms)
        val largestPlausibleSymbolRate = STANDARD_SYMBOL_RATES
            .filter { it * ASSUMED_ROLLOFF_FACTOR <= sampleRateHz * 0.8 }
            .maxOrNull() ?: STANDARD_SYMBOL_RATES.first()
        val protectedHalfWidthHz = maxOf(
            MINIMUM_PASSBAND_FIT_EXCLUSION_HZ,
            largestPlausibleSymbolRate * ASSUMED_ROLLOFF_FACTOR / 2.0,
        )
        val excludedBins = (protectedHalfWidthHz * binsDb.size / sampleRateHz)
            .toInt()
            .coerceAtMost(binsDb.size * 45 / 100)
        var points = 0
        for (index in binsDb.indices) {
            if (kotlin.math.abs(index - binsDb.size / 2) <= excludedBins) continue
            val x = (index - binsDb.size / 2.0) / (binsDb.size / 2.0)
            val powers = DoubleArray(terms * 2)
            powers[0] = 1.0
            for (power in 1 until powers.size) powers[power] = powers[power - 1] * x
            for (row in 0 until terms) {
                vector[row] += binsDb[index] * powers[row]
                for (column in 0 until terms) matrix[row][column] += powers[row + column]
            }
            points++
        }
        if (points < terms * 2) return binsDb.copyOf()
        val coefficients = solveLinearSystem(matrix, vector) ?: return binsDb.copyOf()
        return FloatArray(binsDb.size) { index ->
            val x = (index - binsDb.size / 2.0) / (binsDb.size / 2.0)
            var baseline = 0.0
            var xPower = 1.0
            for (coefficient in coefficients) {
                baseline += coefficient * xPower
                xPower *= x
            }
            (binsDb[index] - baseline).toFloat()
        }
    }

    private fun solveLinearSystem(matrix: Array<DoubleArray>, vector: DoubleArray): DoubleArray? {
        val size = vector.size
        for (pivot in 0 until size) {
            var best = pivot
            for (row in pivot + 1 until size) {
                if (kotlin.math.abs(matrix[row][pivot]) > kotlin.math.abs(matrix[best][pivot])) best = row
            }
            if (kotlin.math.abs(matrix[best][pivot]) < 1e-12) return null
            val rowSwap = matrix[pivot]
            matrix[pivot] = matrix[best]
            matrix[best] = rowSwap
            val valueSwap = vector[pivot]
            vector[pivot] = vector[best]
            vector[best] = valueSwap
            val divisor = matrix[pivot][pivot]
            for (column in pivot until size) matrix[pivot][column] /= divisor
            vector[pivot] /= divisor
            for (row in 0 until size) {
                if (row == pivot) continue
                val factor = matrix[row][pivot]
                for (column in pivot until size) matrix[row][column] -= factor * matrix[pivot][column]
                vector[row] -= factor * vector[pivot]
            }
        }
        return vector
    }

    /**
     * A weak DVB carrier does not always form one uninterrupted area above the
     * per-bin threshold. Match the integrated energy against the occupied
     * widths of the usual DATV symbol rates and compare it with both flanks.
     */
    private fun detectStandardRateSignal(
        binsDb: FloatArray,
        noiseFloorDb: Float,
        peakAboveNoiseDb: Float,
        centerFrequencyHz: Long,
        sampleRateHz: Long,
    ): DetectedSignal? {
        if (peakAboveNoiseDb < MINIMUM_SNR_DB) return null

        val power = DoubleArray(binsDb.size) { Math.pow(10.0, binsDb[it] / 10.0) }
        val prefix = DoubleArray(power.size + 1)
        for (index in power.indices) prefix[index + 1] = prefix[index] + power[index]
        fun mean(start: Int, endExclusive: Int): Double =
            (prefix[endExclusive] - prefix[start]) / (endExclusive - start)

        val binWidth = sampleRateHz.toDouble() / binsDb.size
        // The entered frequency is the carrier being tested. Limiting the
        // matched search around it prevents the AD9361 pass-band shoulders
        // from being mistaken for a wider DVB carrier.
        val maximumCenterOffsetBins = (CENTER_SEARCH_RANGE_HZ / binWidth)
            .toInt()
            .coerceAtMost(binsDb.size / 4)
        var bestContrastDb = Double.NEGATIVE_INFINITY
        var bestCenterBin = -1.0
        var bestSymbolRate = 0.0
        var bestWidthBins = 0

        for (symbolRate in STANDARD_SYMBOL_RATES) {
            val widthBins = (symbolRate * ASSUMED_ROLLOFF_FACTOR / binWidth).toInt()
                .coerceAtLeast(16)
            if (widthBins >= binsDb.size * 4 / 5) continue
            val guardBins = maxOf(4, widthBins / 16)
            val availableFlankBins = (binsDb.size - widthBins) / 2 - guardBins
            if (availableFlankBins < 16) continue
            val flankBins = minOf(maxOf(16, widthBins / 2), availableFlankBins)
            val firstStart = flankBins + guardBins
            val lastStart = binsDb.size - widthBins - flankBins - guardBins
            if (firstStart > lastStart) continue

            var start = firstStart
            val step = maxOf(1, widthBins / 64)
            while (start <= lastStart) {
                val end = start + widthBins
                val candidateCenterBin = (start + end - 1) / 2.0
                if (kotlin.math.abs(candidateCenterBin - binsDb.size / 2.0) >
                    maximumCenterOffsetBins
                ) {
                    start += step
                    continue
                }
                val inside = mean(start, end)
                val left = mean(start - guardBins - flankBins, start - guardBins)
                val right = mean(end + guardBins, end + guardBins + flankBins)
                val outside = (left + right) / 2.0
                val contrastDb = 10.0 * log10(inside / outside)
                if (contrastDb > bestContrastDb) {
                    bestContrastDb = contrastDb
                    bestCenterBin = candidateCenterBin
                    bestSymbolRate = symbolRate
                    bestWidthBins = widthBins
                }
                start += step
            }
        }

        if (bestContrastDb < MATCHED_FILTER_THRESHOLD_DB || bestCenterBin < 0.0) return null
        return DetectedSignal(
            centerFrequencyHz = centerFrequencyHz +
                (bestCenterBin - binsDb.size / 2.0) * binWidth,
            bandwidthHz = bestWidthBins * binWidth,
            estimatedSymbolRate = bestSymbolRate,
            snrDb = peakAboveNoiseDb,
        )
    }

    private fun fft(re: DoubleArray, im: DoubleArray) {
        val size = re.size
        var j = 0
        for (i in 1 until size) {
            var bit = size shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val real = re[i]
                re[i] = re[j]
                re[j] = real
                val imaginary = im[i]
                im[i] = im[j]
                im[j] = imaginary
            }
        }

        var length = 2
        while (length <= size) {
            val angle = -2.0 * PI / length
            val stepReal = cos(angle)
            val stepImaginary = sin(angle)
            var start = 0
            while (start < size) {
                var twiddleReal = 1.0
                var twiddleImaginary = 0.0
                for (offset in 0 until length / 2) {
                    val even = start + offset
                    val odd = even + length / 2
                    val oddReal = re[odd] * twiddleReal - im[odd] * twiddleImaginary
                    val oddImaginary = re[odd] * twiddleImaginary + im[odd] * twiddleReal
                    re[odd] = re[even] - oddReal
                    im[odd] = im[even] - oddImaginary
                    re[even] += oddReal
                    im[even] += oddImaginary
                    val nextReal = twiddleReal * stepReal - twiddleImaginary * stepImaginary
                    twiddleImaginary = twiddleReal * stepImaginary + twiddleImaginary * stepReal
                    twiddleReal = nextReal
                }
                start += length
            }
            length = length shl 1
        }
    }

    private fun nearestStandardSymbolRate(measured: Double): Double {
        val nearest = STANDARD_SYMBOL_RATES.minBy { kotlin.math.abs(it - measured) }
        return if (kotlin.math.abs(nearest - measured) / nearest <= MAX_STANDARD_RATE_ERROR) {
            nearest
        } else {
            measured
        }
    }

    private const val DETECTION_THRESHOLD_DB = 2.5f
    private const val MINIMUM_SNR_DB = 3.0f
    private const val MAX_GAP_BINS = 12
    // Le profil DATV QO-100 et sa balise DVB-S2 utilisent un roll-off de 0,20.
    // Une fenêtre à 1,35 élargissait tous les candidats et favorisait SR1000
    // sur le cœur plus dense d'une porteuse SR1500.
    private const val ASSUMED_ROLLOFF_FACTOR = 1.20
    private const val OCCUPIED_POWER_TAIL = 0.005
    private const val MAX_STANDARD_RATE_ERROR = 0.22
    private const val MATCHED_FILTER_THRESHOLD_DB = 0.65
    private const val CENTER_SEARCH_RANGE_HZ = 75_000.0
    // Protection minimale autour de la fréquence accordée. La protection réelle
    // est élargie dynamiquement au plus grand SR tenant dans 80 % de la capture.
    private const val MINIMUM_PASSBAND_FIT_EXCLUSION_HZ = 450_000.0
    private val STANDARD_SYMBOL_RATES = doubleArrayOf(
        125_000.0,
        250_000.0,
        333_000.0,
        500_000.0,
        1_000_000.0,
        1_500_000.0,
        2_000_000.0,
    )
}
