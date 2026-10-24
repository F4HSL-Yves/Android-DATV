package fr.yvespetit.androiddatv.streaming

import org.junit.Assert.assertEquals
import org.junit.Test

class AdtsHeaderTest {
    @Test
    fun `encodes all DATV sample rates as AAC LC mono`() {
        val datvRates = listOf(8_000, 11_025, 12_000, 16_000, 22_050, 24_000, 32_000, 44_100, 48_000)
        datvRates.forEach { sampleRate ->
            val payloadSize = 417
            val header = AdtsHeader.create(payloadSize, sampleRate)
            assertEquals(7, header.size)
            assertEquals(0xFF, header[0].unsigned())
            assertEquals(0xF1, header[1].unsigned())
            assertEquals(1, (header[2].unsigned() shr 6) and 0x03) // AAC-LC profile.
            assertEquals(AdtsHeader.supportedSampleRates.indexOf(sampleRate), (header[2].unsigned() shr 2) and 0x0F)
            val channels = ((header[2].unsigned() and 1) shl 2) or (header[3].unsigned() shr 6)
            assertEquals(1, channels)
            val frameLength = ((header[3].unsigned() and 0x03) shl 11) or
                (header[4].unsigned() shl 3) or (header[5].unsigned() shr 5)
            assertEquals(payloadSize + 7, frameLength)
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun `rejects a sample rate that ADTS cannot represent`() {
        AdtsHeader.create(payloadSize = 100, sampleRate = 10_000)
    }

    private fun Byte.unsigned(): Int = toInt() and 0xFF
}
