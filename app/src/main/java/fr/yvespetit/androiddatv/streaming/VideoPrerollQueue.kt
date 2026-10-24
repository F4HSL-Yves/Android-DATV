package fr.yvespetit.androiddatv.streaming

import java.util.ArrayDeque

/** Compressed jitter reserve, bounded independently of frame rate and TS bitrate. */
internal class VideoPrerollQueue {
    private val units = ArrayDeque<ReceivedVideoAccessUnit>()
    var byteCount = 0L
        private set
    val size: Int get() = units.size
    fun isNotEmpty(): Boolean = units.isNotEmpty()
    fun first(): ReceivedVideoAccessUnit = units.first()
    fun addLast(unit: ReceivedVideoAccessUnit) { units.addLast(unit); byteCount += unit.annexB.size }
    fun removeFirst(): ReceivedVideoAccessUnit = units.removeFirst().also { byteCount -= it.annexB.size }
    fun clear() { units.clear(); byteCount = 0 }

    fun canAppend(unit: ReceivedVideoAccessUnit): Boolean {
        if(size >= 1200 || byteCount + unit.annexB.size > 32L * 1024 * 1024) return false
        val firstTime = units.peekFirst()?.let { it.dtsMicroseconds ?: it.ptsMicroseconds }
        val nextTime = unit.dtsMicroseconds ?: unit.ptsMicroseconds
        return firstTime == null || nextTime == null || nextTime - firstTime <= 10_000_000L
    }
}
