package fr.yvespetit.androiddatv.streaming

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MpegTsMuxerTest {
    @Test
    fun `original threshold does not add an encoder reservation`() {
        val muxer = MpegTsMuxer(400_000, 3.0)
        muxer.pushVideo(EncodedVideoAccessUnit(ByteArray(100_000), 0.0, true))
        assertTrue(muxer.canAcceptVideoFrame)
        repeat(100) { muxer.nextDatagram() }
        assertTrue(muxer.canAcceptVideoFrame)
    }

    @Test
    fun `empty queue accepts a frame even with zero anti drift budget`() {
        val muxer = MpegTsMuxer(400_000, 0.0)
        assertTrue(muxer.canAcceptVideoFrame)
        muxer.pushVideo(EncodedVideoAccessUnit(ByteArray(100), 0.0, true))
        assertFalse(muxer.canAcceptVideoFrame)
    }

    @Test
    fun `original anti drift threshold still bounds the ts queue`() {
        val muxer = MpegTsMuxer(413_666, 3.0)
        val frame = ByteArray(4_375) // 700 kbit/s at 20 fps
        var nextPts = 0.0
        var rejected = 0
        repeat(400) {
            val now = muxer.timingSnapshot().transportSeconds
            if (now >= nextPts) {
                if (muxer.canAcceptVideoFrame) {
                    muxer.pushVideo(EncodedVideoAccessUnit(frame, now, it == 0))
                } else rejected++
                nextPts += 0.05
            }
            muxer.nextDatagram()
            assertTrue(muxer.timingSnapshot().queuedVideoMilliseconds < 3_200)
        }
        assertTrue(rejected > 0)
    }

    @Test
    fun `video rate statistics do not overflow int arithmetic`() {
        val muxer = MpegTsMuxer(2_000_000, 1.5)
        muxer.pushVideo(EncodedVideoAccessUnit(ByteArray(200_000), 0.0, true))
        repeat(100) { muxer.nextDatagram() }
        val timing = muxer.timingSnapshot()
        assertTrue(timing.videoPayloadBitrateKbps in 1_500..2_000)
        assertTrue(timing.videoPidBitrateKbps in 1_500..2_000)
    }

    @Test
    fun `emits a valid DATV transport stream`() {
        val muxer = MpegTsMuxer(
            transportBitrate = 400_000,
            ptsPcrDelaySeconds = 1.5,
            audioDelaySeconds = 1.0,
        )
        muxer.pushVideo(
            EncodedVideoAccessUnit(
                annexB = ByteArray(500) { 0x55 },
                ptsSeconds = 0.0,
                isKeyFrame = true,
            )
        )
        muxer.pushAudio(
            EncodedAudioAccessUnit(
                adts = ByteArray(100) { 0xAA.toByte() },
                ptsSeconds = 0.0,
            )
        )

        val stream = ByteArray(MpegTsMuxer.DATAGRAM_SIZE * 30)
        repeat(30) { index ->
            muxer.nextDatagram().copyInto(stream, index * MpegTsMuxer.DATAGRAM_SIZE)
        }

        val pids = mutableSetOf<Int>()
        val lastPayloadContinuity = mutableMapOf<Int, Int>()
        val pcrPacketIndexes = mutableListOf<Int>()
        var foundVideoPmt = false
        var foundAudioPmt = false
        var foundSdtMetadata = false
        var validSdtCrc = false
        var firstVideoPts: Long? = null
        var firstAudioPts: Long? = null

        stream.asTsPackets().forEachIndexed { packetIndex, packet ->
            assertEquals(0x47, packet[0].unsigned())
            val pid = packet.pid()
            pids += pid
            val control = (packet[3].unsigned() shr 4) and 0x03
            val continuity = packet[3].unsigned() and 0x0F
            val hasPayload = control == 1 || control == 3
            if (pid != MpegTsMuxer.NULL_PID) {
                val previous = lastPayloadContinuity[pid]
                if (hasPayload) {
                    if (previous != null) {
                        assertEquals("Rupture de continuité sur le PID $pid", (previous + 1) and 0x0F, continuity)
                    }
                    lastPayloadContinuity[pid] = continuity
                } else if (control == 2 && previous != null) {
                    assertEquals("Compteur incorrect sur adaptation seule, PID $pid", previous, continuity)
                }
            }

            if (pid == MpegTsMuxer.PMT_PID) {
                foundVideoPmt = foundVideoPmt || packet.containsSequence(
                    bytes(0x24, 0xE1, 0x00, 0xF0, 0x00)
                )
                foundAudioPmt = foundAudioPmt || packet.containsSequence(
                    bytes(0x0F, 0xE1, 0x01, 0xF0, 0x00)
                )
            }

            if (pid == MpegTsMuxer.SDT_PID && packet[1].unsigned() and 0x40 != 0) {
                val descriptor = bytes(0x48, 0x0E, 0x1F, 0x05) +
                    "F4HSL".toByteArray() + bytes(0x06) + "TEZUKA".toByteArray()
                foundSdtMetadata = foundSdtMetadata || packet.containsSequence(descriptor)
                val sectionStart = 5 + packet[4].unsigned()
                if (sectionStart + 3 <= packet.size && packet[sectionStart].unsigned() == 0x42) {
                    val sectionLength = ((packet[sectionStart + 1].unsigned() and 0x0F) shl 8) or
                        packet[sectionStart + 2].unsigned()
                    val sectionEnd = sectionStart + 3 + sectionLength
                    if (sectionEnd <= packet.size) {
                        validSdtCrc = mpegCrc32(packet.copyOfRange(sectionStart, sectionEnd)) == 0u
                    }
                }
            }

            if ((pid == MpegTsMuxer.VIDEO_PID || pid == MpegTsMuxer.AUDIO_PID) &&
                packet[1].unsigned() and 0x40 != 0
            ) {
                val pts = packet.pesPts()
                if (pid == MpegTsMuxer.VIDEO_PID && firstVideoPts == null) firstVideoPts = pts
                if (pid == MpegTsMuxer.AUDIO_PID && firstAudioPts == null) firstAudioPts = pts
            }

            if (pid == MpegTsMuxer.VIDEO_PID && control and 2 != 0 &&
                packet[4].unsigned() >= 7 && packet[5].unsigned() and 0x10 != 0
            ) {
                pcrPacketIndexes += packetIndex
            }
        }

        assertTrue(MpegTsMuxer.VIDEO_PID in pids)
        assertTrue(MpegTsMuxer.AUDIO_PID in pids)
        assertTrue(MpegTsMuxer.PMT_PID in pids)
        assertTrue(MpegTsMuxer.SDT_PID in pids)
        assertTrue("HEVC PID 256 absent de la PMT", foundVideoPmt)
        assertTrue("AAC PID 257 absent de la PMT", foundAudioPmt)
        assertTrue("Métadonnées F4HSL / TEZUKA absentes", foundSdtMetadata)
        assertTrue("CRC de la SDT invalide", validSdtCrc)
        assertNotNull(firstVideoPts)
        assertEquals(firstVideoPts!! + 90_000, firstAudioPts)

        val maximumPcrGap = pcrPacketIndexes.zipWithNext { first, second -> second - first }.maxOrNull()
        assertNotNull(maximumPcrGap)
        assertTrue("Intervalle PCR trop long : $maximumPcrGap paquets", maximumPcrGap!! <= 11)
    }

    @Test
    fun `always emits seven complete packets and fills unused capacity`() {
        val muxer = MpegTsMuxer(420_000, ptsPcrDelaySeconds = 1.5)
        val datagrams = List(50) { muxer.nextDatagram() }

        datagrams.forEach { datagram ->
            assertEquals(1_316, datagram.size)
            datagram.asTsPackets().forEach { packet ->
                assertEquals(188, packet.size)
                assertEquals(0x47, packet[0].unsigned())
            }
        }
        assertTrue(datagrams.flatMap { it.asTsPackets() }.any { it.pid() == MpegTsMuxer.NULL_PID })
        assertTrue(muxer.timingSnapshot().nullPacketPercent > 80)
    }

    @Test
    fun `applies emergency backpressure before encoded pictures are queued indefinitely`() {
        val muxer = MpegTsMuxer(
            transportBitrate = 400_000,
            ptsPcrDelaySeconds = 0.5,
            antiDriftSafetyMarginSeconds = 0.4,
        )
        assertTrue(muxer.canAcceptVideoFrame)
        muxer.pushVideo(
            EncodedVideoAccessUnit(
                annexB = ByteArray(10_000) { 0x55 },
                ptsSeconds = 0.0,
                isKeyFrame = true,
            )
        )

        assertFalse(muxer.canAcceptVideoFrame)
        assertEquals(1, muxer.timingSnapshot().rejectedVideoFrames)
    }

    @Test
    fun `normalizes absolute MediaCodec timestamps to the transport clock`() {
        val muxer = MpegTsMuxer(
            transportBitrate = 2_000_000,
            ptsPcrDelaySeconds = 1.5,
        )
        muxer.pushVideo(
            EncodedVideoAccessUnit(
                annexB = ByteArray(2_000) { 0x55 },
                ptsSeconds = 8_896.674,
                isKeyFrame = true,
            )
        )

        val firstVideoPts = generateSequence { muxer.nextDatagram() }
            .take(20)
            .flatMap { it.asTsPackets() }
            .firstOrNull { packet ->
                packet.pid() == MpegTsMuxer.VIDEO_PID &&
                    packet[1].unsigned() and 0x40 != 0 &&
                    packet.pesPts() != null
            }
            ?.pesPts()

        assertEquals(135_000L, firstVideoPts)
    }

    private fun ByteArray.asTsPackets(): List<ByteArray> {
        require(size % MpegTsMuxer.TS_PACKET_SIZE == 0)
        return indices.step(MpegTsMuxer.TS_PACKET_SIZE).map { offset ->
            copyOfRange(offset, offset + MpegTsMuxer.TS_PACKET_SIZE)
        }
    }

    private fun ByteArray.pid(): Int =
        ((this[1].unsigned() and 0x1F) shl 8) or this[2].unsigned()

    private fun ByteArray.pesPts(): Long? {
        val control = (this[3].unsigned() shr 4) and 0x03
        var payloadOffset = 4
        if (control == 3) payloadOffset += 1 + this[4].unsigned()
        if (payloadOffset + 14 > size ||
            this[payloadOffset].unsigned() != 0 ||
            this[payloadOffset + 1].unsigned() != 0 ||
            this[payloadOffset + 2].unsigned() != 1
        ) return null
        val offset = payloadOffset + 9
        return ((this[offset].unsigned() shr 1 and 0x07).toLong() shl 30) or
            (this[offset + 1].unsigned().toLong() shl 22) or
            ((this[offset + 2].unsigned() shr 1 and 0x7F).toLong() shl 15) or
            (this[offset + 3].unsigned().toLong() shl 7) or
            (this[offset + 4].unsigned() shr 1 and 0x7F).toLong()
    }

    private fun ByteArray.containsSequence(sequence: ByteArray): Boolean {
        if (sequence.isEmpty()) return true
        if (sequence.size > size) return false
        return (0..size - sequence.size).any { offset ->
            sequence.indices.all { index -> this[offset + index] == sequence[index] }
        }
    }

    private fun mpegCrc32(data: ByteArray): UInt {
        var crc = 0xFFFFFFFFu
        data.forEach { byte ->
            crc = crc xor (byte.unsigned().toUInt() shl 24)
            repeat(8) {
                crc = if (crc and 0x80000000u != 0u) {
                    (crc shl 1) xor 0x04C11DB7u
                } else {
                    crc shl 1
                }
            }
        }
        return crc
    }

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }
    private fun Byte.unsigned(): Int = toInt() and 0xFF
}
