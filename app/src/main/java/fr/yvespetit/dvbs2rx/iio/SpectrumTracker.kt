package fr.yvespetit.dvbs2rx.iio

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow

internal class SpectrumTracker(
    private val calibrationFrameCount: Int = DEFAULT_CALIBRATION_FRAMES,
) {
    data class Result(
        val binsDb: FloatArray,
        val noiseFloorDb: Float,
        val peakAboveNoiseDb: Float,
        val signal: DetectedSignal?,
    )

    private var averagedPower: DoubleArray? = null
    private var trackedSignal: DetectedSignal? = null
    private var missingFrames = 0
    private var pendingRate = 0.0
    private var pendingRateFrames = 0
    private var calibrationFramesSeen = 0
    private var passbandReferenceDb: FloatArray? = null

    fun update(rawBinsDb: FloatArray, centerFrequencyHz: Long, sampleRateHz: Long): Result {
        val power = averagedPower?.takeIf { it.size == rawBinsDb.size }
            ?: DoubleArray(rawBinsDb.size) { index -> 10.0.pow(rawBinsDb[index] / 10.0) }
                .also { averagedPower = it }
        rawBinsDb.indices.forEach { index ->
            val currentPower = 10.0.pow(rawBinsDb[index] / 10.0)
            power[index] = power[index] * (1.0 - SPECTRUM_ALPHA) + currentPower * SPECTRUM_ALPHA
        }
        val averagedBins = FloatArray(power.size) { index ->
            (10.0 * log10(max(power[index], 1e-18))).toFloat()
        }
        val rawNoiseFloor = averagedBins.copyOf().apply { sort() }[averagedBins.size * 55 / 100]
        if (calibrationFrameCount > 0 && passbandReferenceDb == null) {
            calibrationFramesSeen++
            if (calibrationFramesSeen >= calibrationFrameCount) {
                passbandReferenceDb = averagedBins.copyOf()
            }
            return Result(
                binsDb = averagedBins,
                noiseFloorDb = rawNoiseFloor,
                peakAboveNoiseDb = 0f,
                signal = null,
            )
        }
        val reference = passbandReferenceDb
        val detectionBins = if (reference != null && reference.size == averagedBins.size) {
            FloatArray(averagedBins.size) { index -> averagedBins[index] - reference[index] }
        } else {
            averagedBins
        }
        val detection = SpectrumAnalyzer.detectSignal(
            detectionBins,
            centerFrequencyHz,
            sampleRateHz,
            compensatePassband = reference == null,
        )
        val candidate = detection.signal
        val previous = trackedSignal

        if (candidate == null) {
            missingFrames++
            if (missingFrames > HOLD_FRAMES) trackedSignal = null
        } else if (previous == null) {
            trackedSignal = candidate
            missingFrames = 0
            resetPendingRate()
        } else {
            val maximumJump = max(120_000.0, previous.bandwidthHz)
            if (abs(candidate.centerFrequencyHz - previous.centerFrequencyHz) <= maximumJump) {
                missingFrames = 0
                val stableRate = stableRate(previous.estimatedSymbolRate, candidate.estimatedSymbolRate)
                trackedSignal = DetectedSignal(
                    centerFrequencyHz = blend(previous.centerFrequencyHz, candidate.centerFrequencyHz, SIGNAL_ALPHA),
                    bandwidthHz = blend(previous.bandwidthHz, candidate.bandwidthHz, SIGNAL_ALPHA),
                    estimatedSymbolRate = stableRate,
                    snrDb = blend(previous.snrDb.toDouble(), candidate.snrDb.toDouble(), SIGNAL_ALPHA).toFloat(),
                )
            } else {
                missingFrames++
                if (missingFrames > HOLD_FRAMES) {
                    trackedSignal = candidate
                    missingFrames = 0
                    resetPendingRate()
                }
            }
        }

        return Result(
            binsDb = averagedBins,
            noiseFloorDb = rawNoiseFloor,
            peakAboveNoiseDb = detection.peakAboveNoiseDb,
            signal = trackedSignal,
        )
    }

    private fun stableRate(previous: Double, candidate: Double): Double {
        if (abs(previous - candidate) / max(previous, 1.0) < 0.02) {
            resetPendingRate()
            return previous
        }
        if (abs(pendingRate - candidate) / max(candidate, 1.0) < 0.02) {
            pendingRateFrames++
        } else {
            pendingRate = candidate
            pendingRateFrames = 1
        }
        return if (pendingRateFrames >= RATE_CONFIRMATION_FRAMES) {
            resetPendingRate()
            candidate
        } else {
            previous
        }
    }

    private fun resetPendingRate() {
        pendingRate = 0.0
        pendingRateFrames = 0
    }

    private fun blend(previous: Double, current: Double, alpha: Double): Double =
        previous * (1.0 - alpha) + current * alpha

    companion object {
        private const val SPECTRUM_ALPHA = 0.18
        private const val SIGNAL_ALPHA = 0.20
        private const val HOLD_FRAMES = 24
        private const val RATE_CONFIRMATION_FRAMES = 5
        // Une référence apprise au démarrage contient aussi toute porteuse déjà
        // présente (cas normal pour une balise) et la soustrait ensuite du spectre.
        // La compensation polynomiale de SpectrumAnalyzer traite déjà la forme de
        // bande sans effacer les signaux RF fixes.
        private const val DEFAULT_CALIBRATION_FRAMES = 0
    }
}
