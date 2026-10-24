package fr.yvespetit.androiddatv.streaming

import java.util.ArrayDeque
import kotlin.math.abs
import kotlin.math.max

data class TsPidAnalysis(val pid: Int, val role: String, val packetsPerSecond: Double,
    val bitrate: Double, val share: Double, val continuityErrors: Long)
data class TsClockPoint(val seconds: Double, val videoMilliseconds: Double?, val audioMilliseconds: Double?)
data class TsAnalysis(val totalBitrate: Double = 0.0, val packetRate: Double = 0.0,
    val pids: List<TsPidAnalysis> = emptyList(), val history: List<TsClockPoint> = emptyList(),
    val videoMilliseconds: Double? = null, val audioMilliseconds: Double? = null,
    val audioCodec: String? = null, val audioSampleRate: Int? = null, val aacBitrate: Double? = null)

/** Same sampling, packet-clock extrapolation and 60-second PID average as iOS. */
internal class TsAnalysisTracker {
    private val counts = mutableMapOf<Int, Long>()
    private val errors = mutableMapOf<Int, Long>()
    private data class Sample(val time: Double, val pids: List<TsPidAnalysis>, val clock: TsClockPoint)
    private val samples = ArrayDeque<Sample>()
    private data class AacFrame(val pts: Long, val bytes: Int, val duration: Double)
    private val aac = ArrayDeque<AacFrame>()
    private var packetIndex = 0L
    private var pcr: Long? = null
    private var pcrIndex = 0L
    private var ticksPerPacket: Double? = null
    private var videoDelta: Double? = null
    private var audioDelta: Double? = null
    private var audioCodec: String? = null
    private var audioSampleRate: Int? = null
    val receivedAudioCodec: String? get() = audioCodec
    fun resetAudio() { audioCodec = null; audioSampleRate = null; audioDelta = null; aac.clear() }

    fun packet(pid: Int) { packetIndex++; counts[pid] = (counts[pid] ?: 0) + 1 }
    fun continuityError(pid: Int) { errors[pid] = (errors[pid] ?: 0) + 1 }
    fun resetClock() { pcr = null; ticksPerPacket = null; videoDelta = null; audioDelta = null }
    fun pcr(value: Long) {
        pcr?.let { previous ->
            val measured = ((value - previous + PCR_MODULUS) % PCR_MODULUS).toDouble() /
                (packetIndex - pcrIndex).coerceAtLeast(1)
            if (measured > 0 && measured < 27_000_000) {
                ticksPerPacket = ticksPerPacket?.let { it * .75 + measured * .25 } ?: measured
            }
        }
        pcr = value; pcrIndex = packetIndex
    }
    fun pts(value90k: Long, video: Boolean) {
        val base = pcr ?: return
        val extrapolated = (base + (packetIndex - pcrIndex) * (ticksPerPacket ?: 0.0)) % PCR_MODULUS
        var delta = value90k * 300.0 - extrapolated
        if (delta > PCR_MODULUS / 2) delta -= PCR_MODULUS
        if (delta < -PCR_MODULUS / 2) delta += PCR_MODULUS
        if (video) videoDelta = delta / 27_000 else audioDelta = delta / 27_000
    }
    fun audio(codec: String, sampleRate: Int, ptsUs: Long?, payloadBytes: Int, samplesPerFrame: Int) {
        if (audioCodec != codec || audioSampleRate != sampleRate) aac.clear()
        audioCodec = codec; audioSampleRate = sampleRate
        if (codec != "AAC" || ptsUs == null) return
        if (aac.peekLast()?.pts?.let { ptsUs < it } == true) aac.clear()
        aac.addLast(AacFrame(ptsUs, payloadBytes, samplesPerFrame.toDouble() / sampleRate))
        while (aac.peekFirst()?.pts?.let { it < ptsUs - 10_000_000 } == true) aac.removeFirst()
        while (aac.size > 2048) aac.removeFirst()
    }
    fun snapshot(nowSeconds: Double, elapsedSeconds: Double, role: (Int) -> String): TsAnalysis {
        val seconds = elapsedSeconds.coerceAtLeast(.001)
        val total = counts.values.sum()
        val current = counts.map { (pid, count) -> TsPidAnalysis(pid, role(pid), count / seconds,
            count * 1504.0 / seconds, if (total > 0) count.toDouble() / total else 0.0, errors[pid] ?: 0) }
        counts.clear()
        val clock = TsClockPoint(nowSeconds, videoDelta, audioDelta)
        samples.addLast(Sample(nowSeconds, current, clock))
        while (samples.peekFirst()?.time?.let { it < nowSeconds - 60 } == true) samples.removeFirst()
        val totals = mutableMapOf<Int, TsPidAnalysis>()
        samples.forEach { sample -> sample.pids.forEach { item ->
            val old = totals[item.pid]
            totals[item.pid] = item.copy(bitrate = item.bitrate + (old?.bitrate ?: 0.0),
                packetsPerSecond = item.packetsPerSecond + (old?.packetsPerSecond ?: 0.0),
                continuityErrors = max(item.continuityErrors, old?.continuityErrors ?: 0))
        } }
        val sum = totals.values.sumOf { it.bitrate }
        val average = totals.values.map { it.copy(bitrate = it.bitrate / samples.size,
            packetsPerSecond = it.packetsPerSecond / samples.size, share = if (sum > 0) it.bitrate / sum else 0.0) }
            .sortedWith(compareByDescending<TsPidAnalysis> { it.share }.thenBy { it.pid })
        val aacRate = if (aac.size >= 5) {
            val duration = (aac.last.pts - aac.first.pts) / 1_000_000.0 + aac.last.duration
            if (duration > 0) aac.sumOf { it.bytes } * 8.0 / duration else null
        } else null
        return TsAnalysis(total * 1504.0 / seconds, total / seconds, average, samples.map { it.clock },
            videoDelta, audioDelta, audioCodec, audioSampleRate, aacRate)
    }
    companion object { const val PCR_MODULUS = (1L shl 33) * 300 }
}

internal fun tsClockRange(values: List<Double>): ClosedFloatingPointRange<Double> {
    val finite = values.filter { it.isFinite() }
    if (finite.isEmpty()) return -1.0..1.0
    val minimum = finite.min(); val maximum = finite.max()
    val padding = max(max((maximum - minimum) * .1, max(abs(maximum), abs(minimum)) * .01), 1.0)
    return (minimum - padding)..(maximum + padding)
}
