package fr.yvespetit.androiddatv.streaming

import org.junit.Assert.*
import org.junit.Test

class ReceivedFrameRateTest {
    @Test fun `cadence is derived from timestamps independent of reception bursts`() {
        val rate = ReceivedFrameRate()
        repeat(60) { rate.note(it * 20_000L) }
        assertEquals(50.0,rate.value!!,.001)
    }
    @Test fun `alternating gaps use elapsed window rather than median`() {
        val rate = ReceivedFrameRate()
        repeat(59) { rate.note(it / 2 * 100_000L + if(it % 2 == 1) 33_333 else 0) }
        assertEquals(20.0,rate.value!!,.001)
        repeat(10) { rate.note(2_900_000L) }
        assertEquals(20.0,rate.value!!,.001)
    }
    @Test fun `discontinuous timestamps clear the old station cadence`() {
        val rate = ReceivedFrameRate()
        repeat(20) { rate.note(it * 20_000L) }
        rate.note(8_000_000)
        assertNull(rate.value)
        repeat(20) { rate.note(8_000_000 + it * 40_000L) }
        assertEquals(25.0,rate.value!!,.001)
        rate.reset()
        assertNull(rate.value)
    }
}
