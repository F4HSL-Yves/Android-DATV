package fr.yvespetit.dvbs2rx.iio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** Poursuite Costas et MER d'une trame QPSK, avec repli Kotlin. */
internal object NativeQpskCarrier {
    private const val SETTLING = 48
    private const val ALPHA = 0.045
    private const val BETA = 0.0008

    data class Result(
        val re: DoubleArray,
        val im: DoubleArray,
        val merDb: Double,
        val trackedRadiansPerSymbol: Double,
        val points: FloatArray,
        val native: Boolean,
    )

    private val available by lazy {
        try {
            System.loadLibrary("dvbs2_ldpc")
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        }
    }

    fun process(re: DoubleArray, im: DoubleArray, count: Int, maxOutputPoints: Int): Result? {
        require(count in 0..min(re.size, im.size))
        if (count <= SETTLING || maxOutputPoints <= SETTLING) return null
        if (available) {
            val outRe = DoubleArray(count)
            val outIm = DoubleArray(count)
            val stats = DoubleArray(2)
            if (processNative(re, im, count, outRe, outIm, stats)) {
                return Result(outRe, outIm, stats[0], stats[1],
                    displayPoints(outRe, outIm, maxOutputPoints), true)
            }
        }
        return processKotlin(re, im, count, maxOutputPoints)
    }

    internal fun processKotlin(re: DoubleArray, im: DoubleArray, count: Int, maxOutputPoints: Int): Result? {
        require(count in 0..min(re.size, im.size))
        if (count <= SETTLING || maxOutputPoints <= SETTLING) return null
        var fourthReSum = 0.0
        var fourthImSum = 0.0
        for (index in 0 until count) {
            val squaredRe = re[index] * re[index] - im[index] * im[index]
            val squaredIm = 2.0 * re[index] * im[index]
            fourthReSum += squaredRe * squaredRe - squaredIm * squaredIm
            fourthImSum += 2.0 * squaredRe * squaredIm
        }
        val carrierPhase = (atan2(fourthImSum, fourthReSum) - PI) / 4.0
        val outRe = DoubleArray(count)
        val outIm = DoubleArray(count)
        var rotationRe = cos(-carrierPhase)
        var rotationIm = sin(-carrierPhase)
        var loopFrequency = 0.0
        var trackedFrequencySum = 0.0
        for (index in 0 until count) {
            val valueRe = re[index] * rotationRe - im[index] * rotationIm
            val valueIm = re[index] * rotationIm + im[index] * rotationRe
            outRe[index] = valueRe
            outIm[index] = valueIm
            val denominator = abs(valueRe) + abs(valueIm) + 1e-9
            val error = (sign(valueRe) * valueIm - sign(valueIm) * valueRe) / denominator
            loopFrequency += BETA * error
            val phaseStep = -(loopFrequency + ALPHA * error)
            val phaseStepSquared = phaseStep * phaseStep
            val stepRe: Double
            val stepIm: Double
            if (abs(phaseStep) < 0.2) {
                stepRe = 1.0 - phaseStepSquared / 2.0 + phaseStepSquared * phaseStepSquared / 24.0
                stepIm = phaseStep * (1.0 - phaseStepSquared / 6.0 +
                    phaseStepSquared * phaseStepSquared / 120.0)
            } else {
                stepRe = cos(phaseStep)
                stepIm = sin(phaseStep)
            }
            val nextRotationRe = rotationRe * stepRe - rotationIm * stepIm
            rotationIm = rotationRe * stepIm + rotationIm * stepRe
            rotationRe = nextRotationRe
            if ((index and 1023) == 1023) {
                val inverseMagnitude = 1.0 / sqrt(rotationRe * rotationRe + rotationIm * rotationIm)
                rotationRe *= inverseMagnitude
                rotationIm *= inverseMagnitude
            }
            if (index >= SETTLING) trackedFrequencySum += loopFrequency
        }
        val usefulCount = count - SETTLING
        val axis = axis(outRe, outIm)
        if (axis < 1e-6) return null
        var errorPower = 0.0
        for (index in SETTLING until count) {
            val errorRe = outRe[index] - sign(outRe[index]) * axis
            val errorIm = outIm[index] - sign(outIm[index]) * axis
            errorPower += errorRe * errorRe + errorIm * errorIm
        }
        val signalPower = usefulCount * 2.0 * axis * axis
        val mer = 10.0 * log10(signalPower / max(errorPower, 1e-12))
        return Result(outRe, outIm, mer, trackedFrequencySum / usefulCount,
            displayPoints(outRe, outIm, maxOutputPoints), false)
    }

    private fun axis(re: DoubleArray, im: DoubleArray): Double {
        var sum = 0.0
        for (index in SETTLING until re.size) sum += (abs(re[index]) + abs(im[index])) / 2.0
        return sum / (re.size - SETTLING)
    }

    private fun displayPoints(re: DoubleArray, im: DoubleArray, maxOutputPoints: Int): FloatArray {
        val usefulCount = re.size - SETTLING
        val displayedCount = min(usefulCount, maxOutputPoints - SETTLING)
        val stride = max(1, usefulCount / displayedCount)
        val axis = axis(re, im)
        val points = FloatArray(displayedCount * 2)
        for (displayed in 0 until displayedCount) {
            val index = SETTLING + displayed * stride
            points[displayed * 2] = (re[index] / (axis * 2.2)).toFloat().coerceIn(-1f, 1f)
            points[displayed * 2 + 1] = (im[index] / (axis * 2.2)).toFloat().coerceIn(-1f, 1f)
        }
        return points
    }

    private fun sign(value: Double): Double = if (value >= 0.0) 1.0 else -1.0

    private external fun processNative(
        re: DoubleArray,
        im: DoubleArray,
        count: Int,
        outRe: DoubleArray,
        outIm: DoubleArray,
        stats: DoubleArray,
    ): Boolean
}
