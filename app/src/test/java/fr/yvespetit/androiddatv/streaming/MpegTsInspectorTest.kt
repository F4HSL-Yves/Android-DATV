package fr.yvespetit.androiddatv.streaming

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MpegTsInspectorTest {
    @Test
    fun `discovers the streams produced by the DATV muxer`() {
        val muxer = MpegTsMuxer(400_000, ptsPcrDelaySeconds = 1.1)
        muxer.pushVideo(EncodedVideoAccessUnit(ByteArray(700), 0.0, true))
        muxer.pushAudio(EncodedAudioAccessUnit(ByteArray(80), 0.0))
        val inspector = MpegTsInspector()

        repeat(20) { inspector.consume(muxer.nextDatagram()) }

        val result = inspector.snapshot()
        assertTrue(result.packetCount > 0)
        assertEquals(0, result.syncErrors)
        assertEquals(0, result.continuityErrors)
        assertEquals(MpegTsMuxer.PMT_PID, result.pmtPid)
        assertEquals(MpegTsMuxer.VIDEO_PID, result.pcrPid)
        assertEquals(MpegTsMuxer.VIDEO_PID, result.videoPid)
        assertEquals("HEVC", result.videoCodec)
        assertEquals(MpegTsMuxer.AUDIO_PID, result.audioPid)
        assertEquals("AAC", result.audioCodec)
    }

    @Test
    fun `resynchronizes after bytes preceding a transport stream`() {
        val muxer = MpegTsMuxer(400_000, ptsPcrDelaySeconds = 1.1)
        val datagram = muxer.nextDatagram()
        val prefixed = byteArrayOf(1, 2, 3, 4, 5) + datagram
        val inspector = MpegTsInspector()

        inspector.consume(prefixed)

        assertEquals(1, inspector.syncErrors)
        assertEquals(7, inspector.packetCount)
    }

    @Test
    fun `reassembles Longmynd 510 byte UDP chunks across datagrams`() {
        val muxer = MpegTsMuxer(400_000, ptsPcrDelaySeconds = 1.1)
        muxer.pushVideo(EncodedVideoAccessUnit(byteArrayOf(0, 0, 0, 1, 0x26), 0.0, true))
        val stream = ByteArray(MpegTsMuxer.DATAGRAM_SIZE * 8)
        repeat(8) { index ->
            muxer.nextDatagram().copyInto(stream, index * MpegTsMuxer.DATAGRAM_SIZE)
        }
        val inspector = MpegTsInspector()

        var offset = 0
        while (offset < stream.size) {
            val count = minOf(510, stream.size - offset)
            inspector.consume(stream, offset, count)
            offset += count
        }

        assertEquals(stream.size / 188L, inspector.packetCount)
        assertEquals(0, inspector.syncErrors)
        assertEquals(MpegTsMuxer.PMT_PID, inspector.snapshot().pmtPid)
    }

    @Test
    fun `strips an RTP MPEG TS header`() {
        val payload = MpegTsMuxer(400_000, ptsPcrDelaySeconds = 1.1).nextDatagram()
        val rtp = ByteArray(12 + payload.size)
        rtp[0] = 0x80.toByte()
        rtp[1] = 33
        payload.copyInto(rtp, 12)
        val inspector = MpegTsInspector()

        inspector.consume(rtp)

        assertEquals(7, inspector.packetCount)
        assertEquals(0, inspector.syncErrors)
    }

    @Test
    fun `reports a continuity counter rupture`() {
        val pid = 321
        val first = payloadPacket(pid, continuity = 2)
        val second = payloadPacket(pid, continuity = 7)
        val inspector = MpegTsInspector()

        inspector.consume(first + second)

        assertEquals(1, inspector.continuityErrors)
    }

    @Test
    fun `reset forgets the previous service and continuity state`() {
        val muxer = MpegTsMuxer(400_000, ptsPcrDelaySeconds = 1.1)
        val inspector = MpegTsInspector()
        inspector.consume(muxer.nextDatagram())
        assertEquals(MpegTsMuxer.PMT_PID, inspector.snapshot().pmtPid)

        inspector.reset()

        val result = inspector.snapshot()
        assertEquals(0, result.packetCount)
        assertEquals(null, result.pmtPid)
        assertEquals(0, result.continuityErrors)
    }

    @Test
    fun `reassembles a HEVC PES access unit with its PTS`() {
        val firstFrame = byteArrayOf(0, 0, 0, 1, 0x26, 1, 2, 3, 4)
        val secondFrame = byteArrayOf(0, 0, 0, 1, 0x02, 5, 6)
        val received = mutableListOf<ReceivedVideoAccessUnit>()
        val inspector = MpegTsInspector(received::add)
        val muxer = MpegTsMuxer(400_000, ptsPcrDelaySeconds = 1.1)
        // Discover PAT/PMT before the first PES, as a live receiver does after
        // locking to the periodically repeated service tables.
        inspector.consume(muxer.nextDatagram())
        muxer.pushVideo(EncodedVideoAccessUnit(firstFrame, 10.0, true))
        muxer.pushVideo(EncodedVideoAccessUnit(secondFrame, 10.04, false))

        repeat(40) { inspector.consume(muxer.nextDatagram()) }

        assertTrue(received.isNotEmpty())
        assertEquals("HEVC", received.first().codec)
        assertTrue(received.first().annexB.contentEquals(firstFrame))
        assertEquals(1_100_000L, received.first().ptsMicroseconds)
    }

    @Test
    fun `extracts complete AAC ADTS frames from audio PES`() {
        val firstPayload = ByteArray(73) { index -> (index + 1).toByte() }
        val secondPayload = ByteArray(61) { index -> (index + 90).toByte() }
        val firstFrame = AdtsHeader.create(firstPayload.size, 24_000) + firstPayload
        val secondFrame = AdtsHeader.create(secondPayload.size, 24_000) + secondPayload
        val received = mutableListOf<ReceivedAudioAccessUnit>()
        val inspector = MpegTsInspector(onAudioAccessUnit = received::add)
        val muxer = MpegTsMuxer(400_000, ptsPcrDelaySeconds = 1.1)
        inspector.consume(muxer.nextDatagram())
        muxer.pushAudio(EncodedAudioAccessUnit(firstFrame, 2.0, sampleRate = 24_000))
        muxer.pushAudio(EncodedAudioAccessUnit(secondFrame, 2.05, sampleRate = 24_000))

        repeat(40) { inspector.consume(muxer.nextDatagram()) }

        assertTrue(received.isNotEmpty())
        assertEquals("AAC", received.first().codec)
        assertEquals(24_000, received.first().sampleRate)
        assertEquals(1, received.first().channelCount)
        assertTrue(received.first().data.contentEquals(firstFrame))
        assertEquals(1_100_000L, received.first().ptsMicroseconds)
    }

    private fun payloadPacket(pid: Int, continuity: Int) = ByteArray(188) { 0xFF.toByte() }.also {
        it[0] = 0x47
        it[1] = ((pid shr 8) and 0x1F).toByte()
        it[2] = pid.toByte()
        it[3] = (0x10 or continuity).toByte()
    }
}
