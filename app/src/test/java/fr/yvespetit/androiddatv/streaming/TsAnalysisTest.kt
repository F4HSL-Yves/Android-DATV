package fr.yvespetit.androiddatv.streaming

import org.junit.Assert.*
import org.junit.Test

class TsAnalysisTest {
    @Test fun `PID averages include absent samples and expire after sixty seconds`() {
        val tracker = TsAnalysisTracker()
        repeat(10) { tracker.packet(257) }
        repeat(2) { tracker.packet(8191) }
        tracker.continuityError(257)
        val first = tracker.snapshot(1.0,1.0) { if(it == 257) "Vidéo HEVC" else "Paquets nuls" }
        assertEquals(18048.0,first.totalBitrate,.001)
        assertEquals(10.0,first.pids.first().packetsPerSecond,.001)
        assertEquals(1L,first.pids.first().continuityErrors)
        val second = tracker.snapshot(2.0,1.0) { "Autre" }
        assertEquals(5.0,second.pids.first().packetsPerSecond,.001)
        assertEquals(10.0 / 12,second.pids.first().share,.001)
        assertTrue(tracker.snapshot(63.0,1.0) { "Autre" }.pids.isEmpty())
    }
    @Test fun `PCR extrapolation uses packet position and wraps at 33 bits`() {
        val tracker = TsAnalysisTracker()
        tracker.packet(259); tracker.pcr(TsAnalysisTracker.PCR_MODULUS - 270_000)
        tracker.packet(259); tracker.pcr(0)
        tracker.packet(257); tracker.pts(1800,video = true)
        tracker.pts(450,video = false)
        val snapshot = tracker.snapshot(1.0,1.0) { "PCR" }
        assertEquals(10.0,snapshot.videoMilliseconds!!,.001)
        assertEquals(-5.0,snapshot.audioMilliseconds!!,.001)
        tracker.resetClock(); tracker.pts(900,video = true)
        assertNull(tracker.snapshot(2.0,1.0) { "PCR" }.videoMilliseconds)
    }
    @Test fun `AAC useful bitrate counts payload over stream time not arrival time`() {
        val tracker = TsAnalysisTracker()
        repeat(10) { tracker.audio("AAC",24000,it * 42666L,128,1024) }
        val snapshot = tracker.snapshot(1.0,1.0) { "Audio AAC" }
        assertEquals(24000.0,snapshot.aacBitrate!!,1.0)
        assertEquals(24000,snapshot.audioSampleRate)
        tracker.audio("MP2",48000,0,128,1152)
        assertNull(tracker.snapshot(2.0,1.0) { "Audio MP2" }.aacBitrate)
    }
    @Test fun `clock axes match iOS independent padding`() {
        assertEquals(-1.0,tsClockRange(emptyList()).start,.001)
        assertEquals(390.0,tsClockRange(listOf(400.0,500.0)).start,.001)
        assertEquals(510.0,tsClockRange(listOf(400.0,500.0)).endInclusive,.001)
    }
    @Test fun `inspector analyses real muxed PID packets and PCR`() {
        val muxer = MpegTsMuxer(400000,ptsPcrDelaySeconds = 1.1)
        muxer.pushVideo(EncodedVideoAccessUnit(byteArrayOf(0,0,0,1,0x26),0.0,true))
        muxer.pushVideo(EncodedVideoAccessUnit(byteArrayOf(0,0,0,1,0x02),.1,false))
        val inspector = MpegTsInspector()
        // Discover PMT/PCR before supplying another PES timestamp.
        repeat(8) { inspector.consume(muxer.nextDatagram()) }
        muxer.pushVideo(EncodedVideoAccessUnit(byteArrayOf(0,0,0,1,0x02),.3,false))
        repeat(22) { inspector.consume(muxer.nextDatagram()) }
        val analysis = inspector.takeAnalysis(1.0,1.0)
        assertEquals(210.0,analysis.packetRate,.001)
        assertTrue(analysis.pids.any { it.role == "PAT" })
        assertTrue(analysis.pids.any { it.role == "Vidéo HEVC + PCR" })
        assertNotNull(analysis.videoMilliseconds)
        inspector.reset()
        assertTrue(inspector.takeAnalysis(2.0,1.0).pids.isEmpty())
    }
}
