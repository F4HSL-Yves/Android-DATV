package fr.yvespetit.androiddatv.streaming

import java.io.ByteArrayOutputStream
import java.util.ArrayDeque
import kotlin.math.max
import kotlin.math.min

data class EncodedVideoAccessUnit(
    val annexB: ByteArray,
    val ptsSeconds: Double,
    val isKeyFrame: Boolean,
)

data class EncodedAudioAccessUnit(
    val adts: ByteArray,
    val ptsSeconds: Double,
    val sampleRate: Int? = null,
)

data class MpegTsTiming(
    val transportSeconds: Double,
    val queuedVideoMilliseconds: Int,
    val videoPtsMinusPcrMilliseconds: Int?,
    val rejectedVideoFrames: Int,
    val nullPacketPercent: Int,
    val videoPayloadBitrateKbps: Int,
    val videoPidBitrateKbps: Int,
)

/**
 * MPEG-TS multiplexer used by the DATV transmit pipeline.
 *
 * It produces constant-size UDP payloads containing seven 188-byte TS packets.
 * Pacing is deliberately kept outside this class so that the transport clock is
 * deterministic and can be tested without relying on a wall-clock scheduler.
 */
class MpegTsMuxer(
    private val transportBitrate: Int,
    ptsPcrDelaySeconds: Double,
    audioDelaySeconds: Double = 0.0,
    antiDriftSafetyMarginSeconds: Double = 0.0,
    private val providerName: String = "F4HSL",
    private val serviceName: String = "TEZUKA",
) {
    init {
        require(transportBitrate > 0) { "Le débit TS doit être positif." }
        require(ptsPcrDelaySeconds >= 0) { "Le décalage PTS/PCR ne peut pas être négatif." }
        require(providerName.toByteArray(Charsets.UTF_8).size <= 255)
        require(serviceName.toByteArray(Charsets.UTF_8).size <= 255)
    }

    private val lock = Any()
    private val ptsPcrDelay90k = (ptsPcrDelaySeconds * PTS_CLOCK).toLong()
    private val audioDelay90k = (audioDelaySeconds * PTS_CLOCK).toLong()
    private val maximumPendingDelaySeconds = max(
        0.0,
        ptsPcrDelaySeconds - max(0.0, antiDriftSafetyMarginSeconds),
    )

    private val videoPending = ArrayDeque<ByteArray>()
    private val audioPending = ArrayDeque<ByteArray>()
    private var videoContinuity = 0
    private var videoPacketOrdinal = 0
    private var audioContinuity = 0
    private var lastEmittedVideoContinuity: Int? = null
    private var patContinuity = 0
    private var pmtContinuity = 0
    private var sdtContinuity = 0
    private var nullContinuity = 0
    private var ticks = 0L
    private var nextPcrBit = 0L
    private var nextPatBit = 0L
    private var pmtDue = false
    private var sdtDue = false
    private var inputTimestampOriginSeconds: Double? = null
    private var lastVideoLeadMilliseconds: Int? = null
    private var rejectedVideoFrames = 0
    private var intervalPacketCount = 0
    private var intervalNullPacketCount = 0
    private var intervalVideoPacketCount = 0
    private var intervalVideoPayloadByteCount = 0

    val canAcceptVideoFrame: Boolean
        get() = synchronized(lock) {
            // Original anti-drift threshold only: no extra encoder or pacing reserve.
            val queuedBits = (videoPending.size + audioPending.size).toDouble() * TS_PACKET_BITS
            val accepted = queuedBits <= transportBitrate * maximumPendingDelaySeconds
            if (!accepted) rejectedVideoFrames++
            accepted
        }

    fun reset() = synchronized(lock) {
        videoPending.clear()
        audioPending.clear()
        videoContinuity = 0
        videoPacketOrdinal = 0
        audioContinuity = 0
        lastEmittedVideoContinuity = null
        patContinuity = 0
        pmtContinuity = 0
        sdtContinuity = 0
        nullContinuity = 0
        ticks = 0
        nextPcrBit = 0
        nextPatBit = 0
        pmtDue = false
        sdtDue = false
        inputTimestampOriginSeconds = null
        lastVideoLeadMilliseconds = null
        rejectedVideoFrames = 0
        resetIntervalCounters()
    }

    fun pushVideo(accessUnit: EncodedVideoAccessUnit) = synchronized(lock) {
        val pts = (relativePtsSeconds(accessUnit.ptsSeconds) * PTS_CLOCK).toLong() + ptsPcrDelay90k
        val pes = makePes(accessUnit.annexB, pts, VIDEO_STREAM_ID, boundedLength = false)
        videoContinuity = packetizePes(
            pes = pes,
            pid = VIDEO_PID,
            startingContinuity = videoContinuity,
            audio = false,
        )
    }

    fun pushAudio(accessUnit: EncodedAudioAccessUnit) = synchronized(lock) {
        val uncorrectedPts = (relativePtsSeconds(accessUnit.ptsSeconds) * PTS_CLOCK).toLong() + ptsPcrDelay90k
        val pts = max(0, uncorrectedPts + audioDelay90k)
        val pes = makePes(accessUnit.adts, pts, AUDIO_STREAM_ID, boundedLength = true)
        audioContinuity = packetizePes(
            pes = pes,
            pid = AUDIO_PID,
            startingContinuity = audioContinuity,
            audio = true,
        )
    }

    /** Returns one 1,316-byte UDP payload (7 MPEG-TS packets). */
    fun nextDatagram(): ByteArray = synchronized(lock) {
        val output = ByteArrayOutputStream(DATAGRAM_SIZE)
        val pcrIntervalBits = transportBitrate.toLong() * PCR_INTERVAL_MILLISECONDS / 1_000
        val patIntervalBits = transportBitrate.toLong() / 2

        repeat(PACKETS_PER_DATAGRAM) {
            val packet = when {
                ticks >= nextPcrBit -> {
                    val pcr27MHz = ticks * PCR_CLOCK / transportBitrate
                    if (videoPending.isNotEmpty()) {
                        val candidate = videoPending.removeFirst()
                        if (canCarryPcr(candidate)) {
                            advancePcrDeadline(pcrIntervalBits)
                            insertPcr(pcr27MHz, candidate)
                        } else {
                            candidate
                        }
                    } else {
                        advancePcrDeadline(pcrIntervalBits)
                        makePcrPacket(pcr27MHz)
                    }
                }
                pmtDue -> makePmt().also {
                    pmtDue = false
                    sdtDue = true
                }
                sdtDue -> makeSdt().also { sdtDue = false }
                ticks >= nextPatBit -> makePat().also {
                    pmtDue = true
                    do {
                        nextPatBit += patIntervalBits
                    } while (nextPatBit <= ticks)
                }
                audioPending.isNotEmpty() -> audioPending.removeFirst()
                videoPending.isNotEmpty() -> videoPending.removeFirst()
                else -> makeNullPacket()
            }

            trackEmittedContinuity(packet)
            val emittedPid = packetPid(packet)
            intervalPacketCount++
            if (emittedPid == NULL_PID) intervalNullPacketCount++
            if (emittedPid == VIDEO_PID) {
                intervalVideoPacketCount++
                intervalVideoPayloadByteCount += payloadByteCount(packet)
            }
            output.write(packet)
            ticks += TS_PACKET_BITS
        }
        output.toByteArray()
    }

    fun timingSnapshot(): MpegTsTiming = synchronized(lock) {
        val packetCount = max(1, intervalPacketCount)
        MpegTsTiming(
            transportSeconds = ticks.toDouble() / transportBitrate,
            queuedVideoMilliseconds = (
                videoPending.size.toDouble() * TS_PACKET_BITS * 1_000 / transportBitrate
            ).toInt(),
            videoPtsMinusPcrMilliseconds = lastVideoLeadMilliseconds,
            rejectedVideoFrames = rejectedVideoFrames,
            nullPacketPercent = intervalNullPacketCount * 100 / packetCount,
            videoPayloadBitrateKbps = (intervalVideoPayloadByteCount.toLong() * transportBitrate /
                packetCount / TS_PACKET_SIZE / 1_000).toInt(),
            videoPidBitrateKbps = (intervalVideoPacketCount.toLong() * transportBitrate /
                packetCount / 1_000).toInt(),
        )
    }

    fun resetTimingInterval() = synchronized(lock) { resetIntervalCounters() }

    /**
     * MediaCodec surface timestamps use the device monotonic clock and can already
     * be several hours old. MPEG-TS PCR starts at zero, so all elementary streams
     * must share a new origin captured from the first access unit.
     */
    private fun relativePtsSeconds(inputSeconds: Double): Double {
        val safeInput = if (inputSeconds.isFinite()) max(0.0, inputSeconds) else 0.0
        val origin = inputTimestampOriginSeconds ?: safeInput.also {
            inputTimestampOriginSeconds = it
        }
        return max(0.0, safeInput - origin)
    }

    private fun advancePcrDeadline(intervalBits: Long) {
        do {
            nextPcrBit += intervalBits
        } while (nextPcrBit <= ticks)
    }

    private fun resetIntervalCounters() {
        intervalPacketCount = 0
        intervalNullPacketCount = 0
        intervalVideoPacketCount = 0
        intervalVideoPayloadByteCount = 0
    }

    private fun payloadByteCount(packet: ByteArray): Int {
        if (packet.size != TS_PACKET_SIZE) return 0
        val adaptationFieldControl = (packet[3].unsigned() shr 4) and 0x03
        if (adaptationFieldControl != 1 && adaptationFieldControl != 3) return 0
        val payloadStart = if (adaptationFieldControl == 3) 5 + packet[4].unsigned() else 4
        return max(0, TS_PACKET_SIZE - payloadStart)
    }

    private fun makePes(
        payload: ByteArray,
        pts: Long,
        streamId: Int,
        boundedLength: Boolean,
    ): ByteArray {
        val pesLength = if (boundedLength) min(65_535, payload.size + 8) else 0
        return ByteArray(14 + payload.size).also { pes ->
            val header = bytes(
                0x00, 0x00, 0x01, streamId,
                pesLength shr 8, pesLength,
                0x84, 0x80, 0x05,
            ) + encodeTimestamp(pts, 0x20)
            header.copyInto(pes)
            payload.copyInto(pes, destinationOffset = header.size)
        }
    }

    private fun packetizePes(
        pes: ByteArray,
        pid: Int,
        startingContinuity: Int,
        audio: Boolean,
    ): Int {
        var offset = 0
        var first = true
        var continuity = startingContinuity
        while (offset < pes.size) {
            val remaining = pes.size - offset
            val reservesPcrSpace = !audio && videoPacketOrdinal % 2 == 0
            val payloadCapacity = if (reservesPcrSpace) 176 else 184
            val payloadCount = min(payloadCapacity, remaining)
            val needsStuffing = payloadCount < 184
            val packet = ByteArray(TS_PACKET_SIZE) { 0xFF.toByte() }
            packet[0] = SYNC_BYTE.toByte()
            packet[1] = ((if (first) 0x40 else 0) or ((pid shr 8) and 0x1F)).toByte()
            packet[2] = pid.toByte()
            packet[3] = ((if (needsStuffing) 0x30 else 0x10) or continuity).toByte()
            continuity = (continuity + 1) and 0x0F
            val payloadStart = if (needsStuffing) {
                val adaptationLength = 183 - payloadCount
                packet[4] = adaptationLength.toByte()
                if (adaptationLength > 0) packet[5] = 0
                5 + adaptationLength
            } else {
                4
            }
            pes.copyInto(
                destination = packet,
                destinationOffset = payloadStart,
                startIndex = offset,
                endIndex = offset + payloadCount,
            )
            if (audio) {
                audioPending.addLast(packet)
            } else {
                videoPending.addLast(packet)
                videoPacketOrdinal++
            }
            offset += payloadCount
            first = false
        }
        return continuity
    }

    private fun makePat(): ByteArray {
        val section = mutableListOf(
            0x00, 0xB0, 0x0D, 0x00, 0x01, 0xC1, 0x00, 0x00,
            0x00, 0x01, 0xE0 or ((PMT_PID shr 8) and 0x1F), PMT_PID,
        )
        section.appendMpegCrc()
        return makePsiPacket(0, section.toByteArray(), patContinuity).also {
            patContinuity = (patContinuity + 1) and 0x0F
        }
    }

    private fun makePmt(): ByteArray {
        val section = mutableListOf(
            0x02, 0xB0, 0x17, 0x00, 0x01, 0xC1, 0x00, 0x00,
            0xE0 or ((VIDEO_PID shr 8) and 0x1F), VIDEO_PID,
            0xF0, 0x00, 0x24,
            0xE0 or ((VIDEO_PID shr 8) and 0x1F), VIDEO_PID,
            0xF0, 0x00, 0x0F,
            0xE0 or ((AUDIO_PID shr 8) and 0x1F), AUDIO_PID,
            0xF0, 0x00,
        )
        section.appendMpegCrc()
        return makePsiPacket(PMT_PID, section.toByteArray(), pmtContinuity).also {
            pmtContinuity = (pmtContinuity + 1) and 0x0F
        }
    }

    private fun makeSdt(): ByteArray {
        val provider = providerName.toByteArray(Charsets.UTF_8)
        val service = serviceName.toByteArray(Charsets.UTF_8)
        val descriptor = ByteArrayOutputStream().apply {
            write(0x48)
            write(0)
            write(0x1F)
            write(provider.size)
            write(provider)
            write(service.size)
            write(service)
        }.toByteArray()
        descriptor[1] = (descriptor.size - 2).toByte()

        val descriptorsLength = descriptor.size
        val serviceLoop = ByteArrayOutputStream().apply {
            write(bytes(
                0x00, 0x01,
                0xFC,
                0x80 or ((descriptorsLength shr 8) and 0x0F),
                descriptorsLength,
            ))
            write(descriptor)
        }.toByteArray()
        val sectionLength = 8 + serviceLoop.size + 4
        val section = mutableListOf(
            0x42,
            0xB0 or ((sectionLength shr 8) and 0x0F),
            sectionLength,
            0x00, 0x01,
            0xC1,
            0x00,
            0x00,
            0x00, 0x01,
            0xFF,
        )
        serviceLoop.forEach { section += it.unsigned() }
        section.appendMpegCrc()
        return makePsiPacket(SDT_PID, section.toByteArray(), sdtContinuity).also {
            sdtContinuity = (sdtContinuity + 1) and 0x0F
        }
    }

    private fun makePsiPacket(pid: Int, section: ByteArray, continuity: Int): ByteArray {
        require(section.size <= 183) { "La section PSI dépasse un paquet TS." }
        return ByteArray(TS_PACKET_SIZE) { 0xFF.toByte() }.also { packet ->
            packet[0] = SYNC_BYTE.toByte()
            packet[1] = (0x40 or ((pid shr 8) and 0x1F)).toByte()
            packet[2] = pid.toByte()
            packet[3] = (0x10 or continuity).toByte()
            packet[4] = 0
            section.copyInto(packet, destinationOffset = 5)
        }
    }

    private fun makePcrPacket(pcr27MHz: Long): ByteArray {
        val base = (pcr27MHz / 300) and PTS_MASK
        val extension = (pcr27MHz % 300).toInt()
        return ByteArray(TS_PACKET_SIZE) { 0xFF.toByte() }.also { packet ->
            packet[0] = SYNC_BYTE.toByte()
            packet[1] = ((VIDEO_PID shr 8) and 0x1F).toByte()
            packet[2] = VIDEO_PID.toByte()
            packet[3] = (0x20 or (lastEmittedVideoContinuity ?: 0)).toByte()
            packet[4] = 183.toByte()
            packet[5] = 0x10
            writePcr(packet, base, extension)
        }
    }

    private fun canCarryPcr(packet: ByteArray): Boolean {
        if (packet.size != TS_PACKET_SIZE) return false
        val adaptationFieldControl = (packet[3].unsigned() shr 4) and 0x03
        return adaptationFieldControl == 3 && packet[4].unsigned() >= 7
    }

    private fun insertPcr(pcr27MHz: Long, source: ByteArray): ByteArray {
        if (!canCarryPcr(source)) return source
        val packet = source.copyOf()
        val base = (pcr27MHz / 300) and PTS_MASK
        val extension = (pcr27MHz % 300).toInt()
        packet[5] = (packet[5].unsigned() or 0x10).toByte()
        writePcr(packet, base, extension)
        return packet
    }

    private fun writePcr(packet: ByteArray, base: Long, extension: Int) {
        packet[6] = (base shr 25).toByte()
        packet[7] = (base shr 17).toByte()
        packet[8] = (base shr 9).toByte()
        packet[9] = (base shr 1).toByte()
        packet[10] = (((base and 1) shl 7) or 0x7E or (extension shr 8).toLong()).toByte()
        packet[11] = extension.toByte()
    }

    private fun trackEmittedContinuity(packet: ByteArray) {
        if (packet.size != TS_PACKET_SIZE) return
        val pid = packetPid(packet)
        val adaptationFieldControl = (packet[3].unsigned() shr 4) and 0x03
        val hasPayload = adaptationFieldControl == 1 || adaptationFieldControl == 3
        if (pid != VIDEO_PID || !hasPayload) return

        lastEmittedVideoContinuity = packet[3].unsigned() and 0x0F
        if (packet[1].unsigned() and 0x40 == 0) return
        val payload = 4 + if (adaptationFieldControl == 3) 1 + packet[4].unsigned() else 0
        val ptsOffset = payload + 9
        if (ptsOffset + 4 >= packet.size ||
            packet[payload].unsigned() != 0 ||
            packet[payload + 1].unsigned() != 0 ||
            packet[payload + 2].unsigned() != 1
        ) return

        val pts = decodeTimestamp(packet, ptsOffset)
        val rate = transportBitrate.toLong()
        val pcr = ((ticks / rate) * PTS_CLOCK + (ticks % rate) * PTS_CLOCK / rate) and PTS_MASK
        var delta = pts - pcr
        if (delta > PTS_WRAP_THRESHOLD) delta -= PTS_WRAP
        if (delta < -PTS_WRAP_THRESHOLD) delta += PTS_WRAP
        lastVideoLeadMilliseconds = (delta / 90).toInt()
    }

    private fun makeNullPacket(): ByteArray {
        val packet = ByteArray(TS_PACKET_SIZE) { 0xFF.toByte() }
        packet[0] = SYNC_BYTE.toByte()
        packet[1] = 0x1F
        packet[2] = 0xFF.toByte()
        packet[3] = (0x10 or nullContinuity).toByte()
        nullContinuity = (nullContinuity + 1) and 0x0F
        return packet
    }

    private fun encodeTimestamp(value: Long, prefix: Int): ByteArray {
        val timestamp = value and PTS_MASK
        return bytes(
            prefix or ((((timestamp shr 30) and 0x07) shl 1).toInt()) or 1,
            (timestamp shr 22).toInt(),
            ((((timestamp shr 15) and 0x7F) shl 1).toInt()) or 1,
            (timestamp shr 7).toInt(),
            (((timestamp and 0x7F) shl 1).toInt()) or 1,
        )
    }

    private fun decodeTimestamp(data: ByteArray, offset: Int): Long =
        ((data[offset].unsigned() shr 1 and 0x07).toLong() shl 30) or
            (data[offset + 1].unsigned().toLong() shl 22) or
            ((data[offset + 2].unsigned() shr 1 and 0x7F).toLong() shl 15) or
            (data[offset + 3].unsigned().toLong() shl 7) or
            (data[offset + 4].unsigned() shr 1 and 0x7F).toLong()

    private fun packetPid(packet: ByteArray): Int =
        ((packet[1].unsigned() and 0x1F) shl 8) or packet[2].unsigned()

    private fun MutableList<Int>.appendMpegCrc() {
        val crc = mpegCrc32(toByteArray())
        add((crc shr 24).toInt())
        add((crc shr 16).toInt())
        add((crc shr 8).toInt())
        add(crc.toInt())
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

    private fun List<Int>.toByteArray(): ByteArray = ByteArray(size) { get(it).toByte() }
    private fun bytes(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }
    private fun Byte.unsigned(): Int = toInt() and 0xFF

    companion object {
        const val TS_PACKET_SIZE = 188
        const val PACKETS_PER_DATAGRAM = 7
        const val DATAGRAM_SIZE = TS_PACKET_SIZE * PACKETS_PER_DATAGRAM
        const val VIDEO_PID = 256
        const val AUDIO_PID = 257
        const val PMT_PID = 0x1000
        const val SDT_PID = 0x0011
        const val NULL_PID = 0x1FFF

        private const val SYNC_BYTE = 0x47
        private const val VIDEO_STREAM_ID = 0xE0
        private const val AUDIO_STREAM_ID = 0xC0
        private const val TS_PACKET_BITS = TS_PACKET_SIZE * 8
        private const val PTS_CLOCK = 90_000L
        private const val PCR_CLOCK = 27_000_000L
        private const val PCR_INTERVAL_MILLISECONDS = 40L
        private const val PTS_MASK = (1L shl 33) - 1
        private const val PTS_WRAP_THRESHOLD = 1L shl 32
        private const val PTS_WRAP = 1L shl 33
    }
}
