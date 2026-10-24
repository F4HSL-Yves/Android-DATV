package fr.yvespetit.androiddatv

import org.junit.Assert.*
import org.junit.Test

class AudioSampleRatesTest {
    @Test fun discreteRatesArePreferred() {
        assertEquals(listOf(24000, 48000), readAudioSampleRates(
            { intArrayOf(48000, 24000, 48000) }, { error("Ranges should not be read") }))
    }
    @Test fun frameworkNullPointerFallsBackToRanges() {
        val rates = readAudioSampleRates({ throw NullPointerException("null array") }, { listOf(8000..48000) })
        assertTrue(24000 in rates)
        assertEquals(8000, rates.first())
        assertEquals(48000, rates.last())
        assertFalse(96000 in rates)
    }
    @Test fun nullAndEmptyListsFallBack() {
        assertEquals(listOf(44100), readAudioSampleRates({ null }, { listOf(44100..44100) }))
        assertEquals(listOf(44100), readAudioSampleRates({ intArrayOf() }, { listOf(44100..44100) }))
    }
    @Test fun brokenRangesDoNotCrash() {
        assertEquals(emptyList<Int>(), readAudioSampleRates({ throw NullPointerException() }, { throw IllegalArgumentException() }))
    }
}
