package fr.yvespetit.androiddatv.streaming

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HevcAnnexBTest {
    @Test
    fun `converts length prefixed NAL units to Annex B`() {
        val lengthPrefixed = bytes(
            0, 0, 0, 3, 0x26, 0x01, 0xAA,
            0, 0, 0, 2, 0x02, 0xBB,
        )
        assertArrayEquals(
            bytes(
                0, 0, 0, 1, 0x26, 0x01, 0xAA,
                0, 0, 0, 1, 0x02, 0xBB,
            ),
            HevcAnnexB.toAnnexB(lengthPrefixed),
        )
    }

    @Test
    fun `keeps an Annex B sample unchanged`() {
        val annexB = bytes(0, 0, 0, 1, 0x26, 0x01, 0xAA)
        assertArrayEquals(annexB, HevcAnnexB.toAnnexB(annexB))
    }

    @Test
    fun `prepends AUD and parameter sets to a key frame`() {
        val parameterSets = bytes(
            0, 0, 0, 1, 0x40, 0x01, 0x01,
            0, 0, 0, 1, 0x42, 0x01, 0x02,
            0, 0, 0, 1, 0x44, 0x01, 0x03,
        )
        val sample = bytes(0, 0, 0, 2, 0x26, 0x01)
        val accessUnit = HevcAnnexB.makeAccessUnit(
            encodedSample = sample,
            keyFrame = true,
            parameterSets = parameterSets,
        )

        assertTrue(accessUnit.copyOfRange(0, 7).contentEquals(bytes(0, 0, 0, 1, 0x46, 0x01, 0x10)))
        assertTrue(HevcAnnexB.containsParameterSets(accessUnit))
        assertTrue(accessUnit.containsSequence(bytes(0, 0, 0, 1, 0x26, 0x01)))
    }

    @Test
    fun `does not duplicate parameter sets already carried by a key frame`() {
        val sample = bytes(
            0, 0, 0, 1, 0x40, 0x01,
            0, 0, 0, 1, 0x42, 0x01,
            0, 0, 0, 1, 0x44, 0x01,
            0, 0, 0, 1, 0x26, 0x01,
        )
        val externalParameterSets = bytes(0, 0, 0, 1, 0x40, 0x01, 0x7F)
        val accessUnit = HevcAnnexB.makeAccessUnit(
            encodedSample = sample,
            keyFrame = true,
            parameterSets = externalParameterSets,
        )

        assertTrue(HevcAnnexB.containsParameterSets(accessUnit))
        assertFalse(accessUnit.containsSequence(externalParameterSets))
    }

    private fun ByteArray.containsSequence(sequence: ByteArray): Boolean =
        sequence.size <= size && (0..size - sequence.size).any { offset ->
            sequence.indices.all { index -> this[offset + index] == sequence[index] }
        }

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }
}
