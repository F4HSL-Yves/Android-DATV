package fr.yvespetit.androiddatv.streaming

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReturnPlaybackClockTest {
    @Test
    fun `audio pts gap is followed only when that pcm is presented`() {
        val clock = ReturnPlaybackClock()
        clock.noteAudioPcm(1_000_000, 0, 24_000)
        clock.noteAudioPcm(6_000_000, 24_000, 24_000)
        clock.updateAudioPresentation(1_000_000, 12_000, 24_000, 10_000_000_000)
        assertEquals(10_500_000_000L, clock.videoTargetHostTimeNanoseconds(2_000_000))
        clock.updateAudioPresentation(1_000_000, 36_000, 24_000, 11_000_000_000)
        assertEquals(11_000_000_000L, clock.videoTargetHostTimeNanoseconds(6_500_000))
    }

    @Test
    fun `backward pts restart does not keep first audio timestamp`() {
        val clock = ReturnPlaybackClock()
        clock.noteAudioPcm(20_000_000, 0, 48_000)
        clock.noteAudioPcm(1_000_000, 48_000, 48_000)
        clock.updateAudioPresentation(20_000_000, 72_000, 48_000, 10_000_000_000)
        assertEquals(10_000_000_000L, clock.videoTargetHostTimeNanoseconds(1_500_000))
    }

    @Test
    fun `pcm mapping is discarded on track replacement`() {
        val clock = ReturnPlaybackClock()
        clock.noteAudioPcm(20_000_000, 0, 24_000)
        clock.clearAudioPresentation()
        clock.noteAudioPcm(1_000_000, 0, 24_000)
        clock.updateAudioPresentation(1_000_000, 12_000, 24_000, 10_000_000_000)
        assertEquals(10_000_000_000L, clock.videoTargetHostTimeNanoseconds(1_500_000))
    }

    @Test
    fun `uses earliest audio pts as common origin`() {
        val clock = ReturnPlaybackClock()
        clock.noteAudioPts(1_000_000)
        clock.noteVideoPts(1_400_000)

        val anchor = clock.establishFromVideo(1_400_000, 10_000_000, 50_000_000)

        assertEquals(1_000_000, anchor.ptsMicroseconds)
        assertEquals(60_000_000, anchor.hostTimeNanoseconds)
        assertEquals(460_000_000L, clock.targetHostTimeNanoseconds(1_400_000) ?: -1L)
    }

    @Test
    fun `reset removes an established timeline`() {
        val clock = ReturnPlaybackClock()
        clock.noteAudioPts(2_000_000)
        clock.establishFromVideo(2_100_000, 1_000, 2_000)

        clock.reset()

        assertNull(clock.targetHostTimeNanoseconds(2_000_000))
    }

    @Test
    fun `video follows actual audio presentation rather than scheduled start`() {
        val clock = ReturnPlaybackClock()
        clock.noteAudioPts(1_000_000)
        clock.establishFromVideo(1_400_000, 10_000_000_000, 50_000_000)
        // 4800 PCM frames have actually played at 48 kHz, 230 ms later
        // than the nominal clock. Preserve this device-dependent latency.
        clock.updateAudioPresentation(1_000_000, 4_800, 48_000, 10_380_000_000)
        assertEquals(10_680_000_000L, clock.videoTargetHostTimeNanoseconds(1_400_000))
        assertEquals(10_050_000_000L, clock.targetHostTimeNanoseconds(1_000_000))
    }

    @Test
    fun `hardware clock is cleared on track change and stream reset`() {
        val clock = ReturnPlaybackClock()
        clock.establishFromVideo(1_000_000, 10_000_000_000, 0)
        clock.updateAudioPresentation(1_000_000, 4_410, 44_100, 10_200_000_000)
        assertEquals(10_300_000_000L, clock.videoTargetHostTimeNanoseconds(1_200_000))
        clock.clearAudioPresentation()
        assertEquals(10_200_000_000L, clock.videoTargetHostTimeNanoseconds(1_200_000))
        clock.updateAudioPresentation(1_000_000, 4_410, 44_100, 10_200_000_000)
        clock.reset()
        assertNull(clock.videoTargetHostTimeNanoseconds(1_200_000))
    }
}
