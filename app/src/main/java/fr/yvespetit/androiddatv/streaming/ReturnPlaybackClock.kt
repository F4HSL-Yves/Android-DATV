package fr.yvespetit.androiddatv.streaming

import java.util.ArrayDeque
import kotlin.math.abs

/**
 * Shared MPEG-TS presentation clock for the Longmynd audio and video paths.
 *
 * The first retained audio PTS may precede the first decodable video PTS.
 * Using that earliest PTS as the common origin preserves the A/V offset
 * authored by the broadcaster, just like iOS-DATV's render synchronizers.
 */
class ReturnPlaybackClock {
    data class Anchor(val ptsMicroseconds: Long, val hostTimeNanoseconds: Long)

    private var firstAudioPtsMicroseconds: Long? = null
    private var firstVideoPtsMicroseconds: Long? = null
    private var anchor: Anchor? = null
    private var audioAnchor: Anchor? = null
    private data class PcmAnchor(val framePosition: Long, val ptsMicroseconds: Long)
    private val pcmAnchors = ArrayDeque<PcmAnchor>()

    /** Map track sample positions to TS timestamps, including gaps/restarts.
     * Keep only discontinuities, not one object per audio frame. */
    @Synchronized
    fun noteAudioPcm(ptsMicroseconds: Long, framePosition: Long, sampleRate: Int) {
        if (sampleRate <= 0 || framePosition < 0) return
        val previous = pcmAnchors.peekLast()
        if (previous != null) {
            if (framePosition < previous.framePosition) return
            val expected = previous.ptsMicroseconds +
                (framePosition - previous.framePosition) * 1_000_000L / sampleRate
            if (abs(ptsMicroseconds - expected) <= 2_000L) return
            if (framePosition == previous.framePosition) pcmAnchors.removeLast()
        }
        pcmAnchors.addLast(PcmAnchor(framePosition, ptsMicroseconds))
    }

    /** Map actual PCM presentation (not queued PCM) back to the TS timeline. */
    @Synchronized
    fun updateAudioPresentation(firstPcmPtsMicroseconds: Long, framePosition: Long,
                                sampleRate: Int, hostTimeNanoseconds: Long) {
        if (sampleRate <= 0 || framePosition < 0) return
        while (pcmAnchors.size > 1 && pcmAnchors.elementAt(1).framePosition <= framePosition) {
            pcmAnchors.removeFirst()
        }
        val pcm = pcmAnchors.peekFirst()?.takeIf { it.framePosition <= framePosition }
        audioAnchor = Anchor(
            if (pcm != null) pcm.ptsMicroseconds +
                (framePosition - pcm.framePosition) * 1_000_000L / sampleRate
            else firstPcmPtsMicroseconds + framePosition * 1_000_000L / sampleRate,
            hostTimeNanoseconds,
        )
    }

    @Synchronized
    fun videoTargetHostTimeNanoseconds(ptsMicroseconds: Long): Long? {
        val timeline = audioAnchor ?: anchor ?: return null
        return timeline.hostTimeNanoseconds + (ptsMicroseconds - timeline.ptsMicroseconds) * 1_000L
    }

    @Synchronized
    fun clearAudioPresentation() { audioAnchor = null; pcmAnchors.clear() }

    @Synchronized
    fun hasAudioPresentation(): Boolean = audioAnchor != null

    @Synchronized
    fun noteAudioPts(ptsMicroseconds: Long?) {
        if (ptsMicroseconds != null && firstAudioPtsMicroseconds == null) {
            firstAudioPtsMicroseconds = ptsMicroseconds
        }
    }

    @Synchronized
    fun noteVideoPts(ptsMicroseconds: Long?) {
        if (ptsMicroseconds != null && firstVideoPtsMicroseconds == null) {
            firstVideoPtsMicroseconds = ptsMicroseconds
        }
    }

    @Synchronized
    fun establishFromVideo(
        videoPtsMicroseconds: Long,
        nowNanoseconds: Long,
        startLeadNanoseconds: Long,
    ): Anchor {
        anchor?.let { return it }
        noteVideoPts(videoPtsMicroseconds)
        val commonPts = listOfNotNull(firstAudioPtsMicroseconds, firstVideoPtsMicroseconds).min()
        return Anchor(commonPts, nowNanoseconds + startLeadNanoseconds).also { anchor = it }
    }

    @Synchronized
    fun targetHostTimeNanoseconds(ptsMicroseconds: Long?): Long? {
        val timeline = anchor ?: return null
        val pts = ptsMicroseconds ?: return timeline.hostTimeNanoseconds
        return timeline.hostTimeNanoseconds + (pts - timeline.ptsMicroseconds) * 1_000L
    }

    @Synchronized
    fun reset() {
        firstAudioPtsMicroseconds = null
        firstVideoPtsMicroseconds = null
        anchor = null
        audioAnchor = null
        pcmAnchors.clear()
    }
}
