package fr.yvespetit.dvbs2rx.iio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/** Récupération Mueller & Müller, avec chemin natif ARM64 et repli Kotlin. */
internal object NativeQpskTiming {
    private const val TIMING_ALPHA = 0.025
    private const val TIMING_BETA = 0.00002
    private const val MAX_TIMING_RATE_ERROR = 0.005

    data class Result(val count: Int, val native: Boolean)

    private val available by lazy {
        try {
            System.loadLibrary("dvbs2_ldpc")
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        }
    }

    fun recover(
        re: DoubleArray,
        im: DoubleArray,
        start: Double,
        nominalStep: Double,
        sampledRe: DoubleArray,
        sampledIm: DoubleArray,
        initialCount: Int,
    ): Result {
        require(re.size == im.size && sampledRe.size == sampledIm.size)
        require(initialCount in 0..sampledRe.size)
        if (available) {
            val count = recoverNative(re, im, start, nominalStep,
                sampledRe, sampledIm, initialCount)
            if (count >= 0) return Result(count, true)
        }
        return Result(recoverKotlin(re, im, start, nominalStep,
            sampledRe, sampledIm, initialCount), false)
    }

    internal fun recoverKotlin(
        re: DoubleArray,
        im: DoubleArray,
        start: Double,
        nominalStep: Double,
        sampledRe: DoubleArray,
        sampledIm: DoubleArray,
        initialCount: Int,
    ): Int {
        val probeCount = min(initialCount, 2_048)
        var previousFourthRe = 0.0
        var previousFourthIm = 0.0
        var crossRe = 0.0
        var crossIm = 0.0
        for (index in 0 until probeCount) {
            val squaredRe = sampledRe[index] * sampledRe[index] - sampledIm[index] * sampledIm[index]
            val squaredIm = 2.0 * sampledRe[index] * sampledIm[index]
            val fourthRe = squaredRe * squaredRe - squaredIm * squaredIm
            val fourthIm = 2.0 * squaredRe * squaredIm
            if (index > 0) {
                crossRe += fourthRe * previousFourthRe + fourthIm * previousFourthIm
                crossIm += fourthIm * previousFourthRe - fourthRe * previousFourthIm
            }
            previousFourthRe = fourthRe
            previousFourthIm = fourthIm
        }
        val residual = atan2(crossIm, crossRe) / 4.0
        var fourthSumRe = 0.0
        var fourthSumIm = 0.0
        for (index in 0 until probeCount) {
            val phase = -residual * index
            val c = cos(phase)
            val s = sin(phase)
            val valueRe = sampledRe[index] * c - sampledIm[index] * s
            val valueIm = sampledRe[index] * s + sampledIm[index] * c
            val squaredRe = valueRe * valueRe - valueIm * valueIm
            val squaredIm = 2.0 * valueRe * valueIm
            fourthSumRe += squaredRe * squaredRe - squaredIm * squaredIm
            fourthSumIm += 2.0 * squaredRe * squaredIm
        }
        val carrierPhase = (atan2(fourthSumIm, fourthSumRe) - PI) / 4.0

        var position = start
        var omega = nominalStep
        val minOmega = nominalStep * (1.0 - MAX_TIMING_RATE_ERROR)
        val maxOmega = nominalStep * (1.0 + MAX_TIMING_RATE_ERROR)
        var previousRe = 0.0
        var previousIm = 0.0
        var previousDecisionRe = 0.0
        var previousDecisionIm = 0.0
        var rotationRe = cos(-carrierPhase)
        var rotationIm = sin(-carrierPhase)
        val rotationStepRe = cos(-residual)
        val rotationStepIm = sin(-residual)
        var count = 0
        while (count < sampledRe.size && position + 1.0 < re.size) {
            val sampleIndex = position.toInt()
            val fraction = position - sampleIndex
            val rawRe = re[sampleIndex] * (1.0 - fraction) + re[sampleIndex + 1] * fraction
            val rawIm = im[sampleIndex] * (1.0 - fraction) + im[sampleIndex + 1] * fraction
            sampledRe[count] = rawRe
            sampledIm[count] = rawIm

            val valueRe = rawRe * rotationRe - rawIm * rotationIm
            val valueIm = rawRe * rotationIm + rawIm * rotationRe
            val decisionRe = sign(valueRe)
            val decisionIm = sign(valueIm)
            var error = 0.0
            if (count > 0) {
                error = previousDecisionRe * valueRe - decisionRe * previousRe +
                    previousDecisionIm * valueIm - decisionIm * previousIm
                error /= abs(valueRe) + abs(valueIm) + abs(previousRe) + abs(previousIm) + 1e-9
                omega = (omega + TIMING_BETA * error).coerceIn(minOmega, maxOmega)
            }
            position += omega + TIMING_ALPHA * error
            previousRe = valueRe
            previousIm = valueIm
            previousDecisionRe = decisionRe
            previousDecisionIm = decisionIm
            val nextRotationRe = rotationRe * rotationStepRe - rotationIm * rotationStepIm
            rotationIm = rotationRe * rotationStepIm + rotationIm * rotationStepRe
            rotationRe = nextRotationRe
            count++
        }
        return count
    }

    private fun sign(value: Double): Double = if (value >= 0.0) 1.0 else -1.0

    private external fun recoverNative(
        re: DoubleArray,
        im: DoubleArray,
        start: Double,
        nominalStep: Double,
        sampledRe: DoubleArray,
        sampledIm: DoubleArray,
        initialCount: Int,
    ): Int
}
