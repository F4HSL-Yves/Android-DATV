package fr.yvespetit.androiddatv.streaming

import org.junit.Assert.assertArrayEquals
import org.junit.Test

class LongmyndAudioDecoderTest {
    @Test
    fun `strips the ADTS header before feeding the AAC decoder`() {
        val payload = byteArrayOf(11, 22, 33, 44)
        val frame = AdtsHeader.create(payload.size, 24_000) + payload

        assertArrayEquals(payload, LongmyndAudioDecoder.stripAdtsHeader(frame))
    }

    @Test
    fun `creates AAC LC configuration for 24 kHz mono`() {
        assertArrayEquals(
            byteArrayOf(0x13, 0x08),
            LongmyndAudioDecoder.aacAudioSpecificConfig(24_000, 1),
        )
    }
}
