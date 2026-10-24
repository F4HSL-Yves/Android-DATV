package fr.yvespetit.dvbs2rx.iio

import kotlin.math.abs

/** Évite de livrer deux fois une BBFRAME vue dans deux fenêtres IQ recouvrantes. */
internal class FramePositionDeduplicator(private val toleranceSamples: Long) {
    init { require(toleranceSamples > 0) }

    private val recent = ArrayDeque<Long>()

    fun accept(positionSamples: Long): Boolean {
        if (recent.any { abs(it - positionSamples) <= toleranceSamples }) return false
        recent.addLast(positionSamples)
        if (recent.size > 16) recent.removeFirst()
        return true
    }
}
