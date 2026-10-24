package fr.yvespetit.androiddatv.streaming

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Streaming linear resampling with a carried boundary sample (no per-buffer drift). */
internal class MonoPcmResampler(private val inputRate: Int, private val outputRate: Int, private val channels: Int) {
    init { require(inputRate > 0 && outputRate > 0 && channels > 0) }
    private var previous: Float? = null
    private var position = 0.0
    fun convert(pcm: ByteArray): ByteArray {
        val frames = pcm.size / (2 * channels)
        if (frames == 0) return byteArrayOf()
        val samples = FloatArray(frames + if (previous == null) 0 else 1)
        val offset = if (previous == null) 0 else 1
        if (offset == 1) samples[0] = checkNotNull(previous)
        val buffer = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
        for (frame in 0 until frames) {
            var sum = 0L
            repeat(channels) { sum += buffer.short }
            samples[offset + frame] = sum.toFloat() / channels
        }
        val output = ArrayList<Short>()
        val step = inputRate.toDouble() / outputRate
        while (position < samples.lastIndex) {
            val index = position.toInt()
            val fraction = (position - index).toFloat()
            output += (samples[index] * (1 - fraction) + samples[index + 1] * fraction).toInt().coerceIn(-32768,32767).toShort()
            position += step
        }
        position -= samples.lastIndex
        previous = samples.last()
        return ByteBuffer.allocate(output.size * 2).order(ByteOrder.LITTLE_ENDIAN).apply { output.forEach(::putShort) }.array()
    }
}
