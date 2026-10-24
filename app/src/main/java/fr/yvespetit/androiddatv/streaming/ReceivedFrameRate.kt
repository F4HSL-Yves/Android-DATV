package fr.yvespetit.androiddatv.streaming

import kotlin.math.abs

/** iOS: 60 unique PTS, at least 12 samples, elapsed time rather than median gaps. */
internal class ReceivedFrameRate {
    private val timestamps = ArrayList<Long>(60)
    var value: Double? = null
        private set
    fun reset() { timestamps.clear(); value = null }
    fun note(ptsUs: Long?) {
        if (ptsUs == null) return
        if (timestamps.lastOrNull()?.let { abs(ptsUs - it) > 2_000_000 } == true) reset()
        if (ptsUs in timestamps) return
        timestamps.add(ptsUs)
        if (timestamps.size > 60) timestamps.removeAt(0)
        if (timestamps.size < 12) return
        val span = timestamps.max() - timestamps.min()
        if (span > 0) {
            val rate = (timestamps.size - 1) * 1_000_000.0 / span
            if (rate in 1.0..120.0) value = rate
        }
    }
}
