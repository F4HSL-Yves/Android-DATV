package fr.yvespetit.dvbs2rx.iio

import kotlin.math.abs
import kotlin.math.roundToInt

/** Diagnostics par position IQ absolue, indépendants des compteurs TS. */
internal class FrameReceptionDiagnostics(
    private val duplicateToleranceSamples: Long,
) {
    private data class SkippedWindow(val start: Long, val end: Long)

    private val seenFrames = FramePositionDeduplicator(duplicateToleranceSamples)
    private val skippedWindows = ArrayDeque<SkippedWindow>()
    private var previousFrameStart: Long? = null

    var noSofWindows = 0L
        private set
    var noCompleteFecWindows = 0L
        private set
    var attemptedFrames = 0L
        private set
    var validFrames = 0L
        private set
    var ldpcFailures = 0L
        private set
    var ldpcNotAttempted = 0L
        private set
    var ldpcNotConverged = 0L
        private set
    var ldpcStoppedAt12 = 0L
        private set
    var ldpcRan30 = 0L
        private set
    var bchFailures = 0L
        private set
    var bbHeaderFailures = 0L
        private set
    var missingFrames = 0L
        private set
    var missingInSkippedWindows = 0L
        private set
    val missingElsewhere: Long get() = missingFrames - missingInSkippedWindows

    fun snapshot() = FrameReceptionStats(
        noSofWindows = noSofWindows,
        noCompleteFecWindows = noCompleteFecWindows,
        attemptedFrames = attemptedFrames,
        validFrames = validFrames,
        ldpcFailures = ldpcFailures,
        ldpcNotAttempted = ldpcNotAttempted,
        ldpcNotConverged = ldpcNotConverged,
        ldpcStoppedAt12 = ldpcStoppedAt12,
        ldpcRan30 = ldpcRan30,
        bchFailures = bchFailures,
        bbHeaderFailures = bbHeaderFailures,
        missingFrames = missingFrames,
        missingInSkippedWindows = missingInSkippedWindows,
    )

    init { require(duplicateToleranceSamples > 0) }

    fun skippedWindow(startSample: Long, hopSamples: Long) {
        require(hopSamples > 0)
        skippedWindows.addLast(SkippedWindow(startSample, startSample + hopSamples))
    }

    fun analyzedWindow(hasSof: Boolean, hasCompleteFec: Boolean) {
        if (!hasSof) noSofWindows++
        else if (!hasCompleteFec) noCompleteFecWindows++
    }

    /** false si cette trame était déjà comptée dans une fenêtre précédente. */
    fun frame(positionSamples: Long, spacingSamples: Double, fec: FecFrameInfo): Boolean {
        if (!seenFrames.accept(positionSamples)) return false
        attemptedFrames++
        when {
            fec.bbFrame?.crcValid == true -> validFrames++
            !fec.ldpcConverged -> {
                ldpcFailures++
                if ((fec.ldpcIterations ?: 0) == 0) ldpcNotAttempted++
                else {
                    ldpcNotConverged++
                    if (fec.ldpcIterations == 12) ldpcStoppedAt12++
                    if (fec.ldpcIterations == 30) ldpcRan30++
                }
            }
            !fec.bchValid -> bchFailures++
            else -> bbHeaderFailures++
        }

        val previous = previousFrameStart
        if (previous != null && spacingSamples > 0.0 && positionSamples > previous) {
            val steps = ((positionSamples - previous) / spacingSamples).roundToInt()
            // Ne déduire des trames absentes que si les SOF restent alignés
            // sur le même rythme ; un changement de MODCOD/SR invalide cela.
            if (steps > 1 && steps <= 128 &&
                abs(positionSamples - previous - steps * spacingSamples) < spacingSamples * 0.15
            ) {
                for (step in 1 until steps) {
                    val expected = previous + (step * spacingSamples).toLong()
                    missingFrames++
                    if (skippedWindows.any { expected >= it.start && expected < it.end }) {
                        missingInSkippedWindows++
                    }
                }
            }
        }
        previousFrameStart = positionSamples
        while (skippedWindows.isNotEmpty() &&
            skippedWindows.first().end < positionSamples - 2 * spacingSamples
        ) skippedWindows.removeFirst()
        return true
    }
}
