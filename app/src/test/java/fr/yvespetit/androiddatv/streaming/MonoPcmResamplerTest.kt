package fr.yvespetit.androiddatv.streaming

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class MonoPcmResamplerTest {
    private fun pcm(values: ShortArray) = ByteBuffer.allocate(values.size * 2).order(ByteOrder.LITTLE_ENDIAN).apply { values.forEach(::putShort) }.array()
    @Test fun stereoIsMixedToMonoWithoutClipping() {
        val resampler = MonoPcmResampler(24000,24000,2)
        val result = ByteBuffer.wrap(resampler.convert(pcm(shortArrayOf(30000,-30000,1000,3000,-32768,-32768)))).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0,result.short.toInt()); assertEquals(2000,result.short.toInt())
    }
    @Test fun packetBoundariesDoNotChangeOutputOrAccumulateRounding() {
        val input = ShortArray(44100) { (it % 1000).toShort() }
        val whole = MonoPcmResampler(44100,24000,1).convert(pcm(input))
        val chunks = MonoPcmResampler(44100,24000,1)
        val output = java.io.ByteArrayOutputStream()
        input.asList().chunked(113).forEach { output.write(chunks.convert(pcm(it.toShortArray()))) }
        assertArrayEquals(whole,output.toByteArray())
        assertTrue(kotlin.math.abs(whole.size / 2 - 24000) <= 1)
    }
    @Test fun emptyInputIsHarmless() { assertEquals(0,MonoPcmResampler(48000,24000,2).convert(byteArrayOf()).size) }
}
