package fr.yvespetit.androiddatv.streaming

import android.content.Context
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import kotlin.math.roundToInt

data class LongmyndTsState(
    val listening: Boolean = false,
    val status: String = "Réception TS en attente",
    val address: String = "",
    val port: Int = LongmyndTsReceiver.DEFAULT_PORT,
    val datagrams: Long = 0,
    val packets: Long = 0,
    val packetsPerSecond: Int = 0,
    val bitrateKbps: Int = 0,
    val syncErrors: Long = 0,
    val continuityErrors: Long = 0,
    val nullPacketPercent: Int = 0,
    val pmtPid: Int? = null,
    val pcrPid: Int? = null,
    val videoPid: Int? = null,
    val videoCodec: String? = null,
    val audioPid: Int? = null,
    val audioCodec: String? = null,
    val program: String = "",
    val provider: String = "",
    val analysis: TsAnalysis = TsAnalysis(),
)

/**
 * Receives the transport stream produced by Longmynd on UDP port 1234.
 *
 * Media decoding deliberately lives outside this class.  This receiver first
 * validates the network and MPEG-TS layers so a missing picture can be
 * distinguished from a missing or malformed stream.
 */
class LongmyndTsReceiver(
    context: Context,
    private val onState: (LongmyndTsState) -> Unit,
    private val onVideoAccessUnit: (ReceivedVideoAccessUnit) -> Unit = {},
    private val onAudioAccessUnit: (ReceivedAudioAccessUnit) -> Unit = {},
    private val onStreamRestart: () -> Unit = {},
) {
    private val applicationContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    /**
     * TS gap after which the decoders restart (and wait for a key frame). Longmynd keeps 0.75 s;
     * Zynq interne at low SR sets more: 2–3 bad 8PSK frames at 66 kS/s already last 0.7–1 s,
     * and a restart then turns a short glitch into seconds without picture.
     */
    @Volatile
    var streamRestartGapNanos: Long = STREAM_RESTART_GAP_NANOS

    @Volatile
    private var running = false
    @Volatile
    private var generation = 0
    private var socket: MulticastSocket? = null
    private var worker: Thread? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    @Synchronized
    fun start(address: String, port: Int = DEFAULT_PORT) {
        stopLocked(notify = false)
        val host = address.trim()
        if (host.isEmpty()) {
            publish(++generation, LongmyndTsState(status = "Adresse TS Longmynd vide", address = host, port = port))
            return
        }

        val token = ++generation
        running = true
        publish(token, LongmyndTsState(listening = true, status = "Ouverture de $host:$port…", address = host, port = port))
        worker = Thread({ receiveLoop(token, host, port) }, "Longmynd-TS").apply {
            isDaemon = true
            start()
        }
    }

    @Synchronized
    fun stop() {
        stopLocked(notify = true)
    }

    private fun stopLocked(notify: Boolean) {
        running = false
        generation++
        socket?.close()
        socket = null
        worker?.interrupt()
        worker = null
        multicastLock?.let { lock -> if (lock.isHeld) lock.release() }
        multicastLock = null
        if (notify) {
            val token = generation
            publish(token, LongmyndTsState(status = "Réception TS arrêtée"))
        }
    }

    private fun receiveLoop(token: Int, host: String, port: Int) {
        // stop() must invalidate even callbacks already being demultiplexed.
        val inspector = MpegTsInspector(
            { unit -> synchronized(this) { if (running && token == generation) onVideoAccessUnit(unit) } },
            { unit -> synchronized(this) { if (running && token == generation) onAudioAccessUnit(unit) } },
        )
        var datagramCount = 0L
        var intervalBytes = 0L
        var intervalPackets = 0L
        var intervalNullPackets = 0L
        var lastUpdateNanos = System.nanoTime()
        var lastDatagramNanos: Long? = null
        var streamInterrupted = false
        var joinedGroup: InetAddress? = null
        var joinedInterface: NetworkInterface? = null
        var joinedWithLegacyApi = false
        try {
            val destination = InetAddress.getByName(host)
            val receiveSocket = MulticastSocket(null).also {
                it.reuseAddress = true
                it.receiveBufferSize = 1 shl 20
                it.soTimeout = 1_000
                // ZynqRx sends only to loopback; do not accept a simultaneous
                // LongMynd unicast stream on another network interface.
                it.bind(if (destination.isLoopbackAddress) InetSocketAddress(destination, port)
                    else InetSocketAddress(port))
            }
            synchronized(this) {
                if (!running || token != generation) {
                    receiveSocket.close()
                    return
                }
                socket = receiveSocket
            }

            if (destination.isMulticastAddress) {
                acquireMulticastLock()
                joinedInterface = activeNetworkInterface()
                if (joinedInterface != null) {
                    receiveSocket.joinGroup(InetSocketAddress(destination, port), joinedInterface)
                } else {
                    @Suppress("DEPRECATION")
                    receiveSocket.joinGroup(destination)
                    joinedWithLegacyApi = true
                }
                joinedGroup = destination
            }

            publish(
                token,
                LongmyndTsState(
                    listening = true,
                    status = if (destination.isMulticastAddress) "Écoute multicast $host:$port" else "Écoute UDP $host:$port",
                    address = host,
                    port = port,
                ),
            )

            val buffer = ByteArray(MAX_DATAGRAM_SIZE)
            while (running && token == generation) {
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    receiveSocket.receive(packet)
                } catch (_: SocketTimeoutException) {
                    val now = System.nanoTime()
                    val lastDatagram = lastDatagramNanos
                    if (lastDatagram != null && now - lastDatagram >= streamRestartGapNanos) {
                        streamInterrupted = true
                    }
                    publishSnapshotIfDue(
                        token = token,
                        host = host,
                        port = port,
                        inspector = inspector,
                        datagrams = datagramCount,
                        intervalBytes = intervalBytes,
                        intervalPackets = intervalPackets,
                        intervalNullPackets = intervalNullPackets,
                        elapsedNanos = now - lastUpdateNanos,
                        streamInterrupted = streamInterrupted,
                    )
                    if (now - lastUpdateNanos >= UPDATE_INTERVAL_NANOS) {
                        intervalBytes = 0
                        intervalPackets = 0
                        intervalNullPackets = 0
                        lastUpdateNanos = now
                    }
                    continue
                }

                if (!running || token != generation) break
                val receivedAt = System.nanoTime()
                val previousDatagram = lastDatagramNanos
                if (streamInterrupted ||
                    (previousDatagram != null && receivedAt - previousDatagram >= streamRestartGapNanos)
                ) {
                    inspector.reset()
                    synchronized(this) { if (running && token == generation) onStreamRestart() }
                    intervalBytes = 0
                    intervalPackets = 0
                    intervalNullPackets = 0
                    lastUpdateNanos = receivedAt
                    streamInterrupted = false
                    publish(
                        token,
                        LongmyndTsState(
                            listening = true,
                            status = "Flux TS repris • resynchronisation automatique",
                            address = host,
                            port = port,
                            datagrams = datagramCount,
                        ),
                    )
                }
                lastDatagramNanos = receivedAt
                datagramCount++
                intervalBytes += packet.length
                val beforePackets = inspector.packetCount
                val beforeNullPackets = inspector.nullPacketCount
                inspector.consume(buffer, packet.offset, packet.length)
                intervalPackets += inspector.packetCount - beforePackets
                intervalNullPackets += inspector.nullPacketCount - beforeNullPackets

                val now = System.nanoTime()
                if (now - lastUpdateNanos >= UPDATE_INTERVAL_NANOS) {
                    publishSnapshotIfDue(
                        token,
                        host,
                        port,
                        inspector,
                        datagramCount,
                        intervalBytes,
                        intervalPackets,
                        intervalNullPackets,
                        now - lastUpdateNanos,
                        streamInterrupted = false,
                    )
                    intervalBytes = 0
                    intervalPackets = 0
                    intervalNullPackets = 0
                    lastUpdateNanos = now
                }
            }
        } catch (error: Exception) {
            if (running && token == generation) {
                publish(
                    token,
                    LongmyndTsState(
                        status = "Réception TS impossible : ${error.message ?: error.javaClass.simpleName}",
                        address = host,
                        port = port,
                    ),
                )
            }
        } finally {
            val currentSocket = socket
            if (joinedGroup != null && currentSocket != null && !currentSocket.isClosed) {
                runCatching {
                    if (joinedWithLegacyApi || joinedInterface == null) {
                        @Suppress("DEPRECATION")
                        currentSocket.leaveGroup(joinedGroup)
                    } else {
                        currentSocket.leaveGroup(InetSocketAddress(joinedGroup, port), joinedInterface)
                    }
                }
            }
            synchronized(this) {
                if (token == generation) {
                    socket?.close()
                    socket = null
                    running = false
                    multicastLock?.let { lock -> if (lock.isHeld) lock.release() }
                    multicastLock = null
                }
            }
        }
    }

    private fun publishSnapshotIfDue(
        token: Int,
        host: String,
        port: Int,
        inspector: MpegTsInspector,
        datagrams: Long,
        intervalBytes: Long,
        intervalPackets: Long,
        intervalNullPackets: Long,
        elapsedNanos: Long,
        streamInterrupted: Boolean,
    ) {
        if (elapsedNanos < UPDATE_INTERVAL_NANOS) return
        val seconds = elapsedNanos / 1_000_000_000.0
        val packetsPerSecond = (intervalPackets / seconds).roundToInt()
        val bitrateKbps = (intervalBytes * 8.0 / seconds / 1_000.0).roundToInt()
        val nullPercent = if (intervalPackets == 0L) 0 else (intervalNullPackets * 100 / intervalPackets).toInt()
        val snapshot = inspector.snapshot()
        publish(
            token,
            LongmyndTsState(
                listening = true,
                status = when {
                    streamInterrupted -> "Flux TS interrompu • reprise automatique armée"
                    datagrams == 0L -> "En attente du TS Longmynd…"
                    else -> "TS Longmynd reçu"
                },
                address = host,
                port = port,
                datagrams = datagrams,
                packets = snapshot.packetCount,
                packetsPerSecond = if (streamInterrupted) 0 else packetsPerSecond,
                bitrateKbps = if (streamInterrupted) 0 else bitrateKbps,
                syncErrors = snapshot.syncErrors,
                continuityErrors = snapshot.continuityErrors,
                nullPacketPercent = nullPercent,
                pmtPid = snapshot.pmtPid.takeUnless { streamInterrupted },
                pcrPid = snapshot.pcrPid.takeUnless { streamInterrupted },
                videoPid = snapshot.videoPid.takeUnless { streamInterrupted },
                videoCodec = snapshot.videoCodec.takeUnless { streamInterrupted },
                audioPid = snapshot.audioPid.takeUnless { streamInterrupted },
                audioCodec = snapshot.audioCodec.takeUnless { streamInterrupted },
                program = if(streamInterrupted) "" else snapshot.program,
                provider = if(streamInterrupted) "" else snapshot.provider,
                analysis = inspector.takeAnalysis(System.nanoTime() / 1_000_000_000.0, seconds),
            ),
        )
    }

    private fun activeNetworkInterface(): NetworkInterface? {
        val connectivity = applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val interfaceName = connectivity?.activeNetwork
            ?.let(connectivity::getLinkProperties)
            ?.interfaceName
        return interfaceName?.let(NetworkInterface::getByName)
    }

    private fun acquireMulticastLock() {
        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
        multicastLock = wifi.createMulticastLock("Android-DATV-Longmynd").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun publish(token: Int, state: LongmyndTsState) {
        mainHandler.post {
            if (token == generation) onState(state)
        }
    }

    companion object {
        const val DEFAULT_PORT = 1234
        private const val MAX_DATAGRAM_SIZE = 65_535
        private const val UPDATE_INTERVAL_NANOS = 1_000_000_000L
        internal const val STREAM_RESTART_GAP_NANOS = 750_000_000L
        internal const val ZYNQ_INTERNAL_RESTART_GAP_NANOS = 3_000_000_000L
    }
}

data class MpegTsInspection(
    val packetCount: Long,
    val syncErrors: Long,
    val continuityErrors: Long,
    val pmtPid: Int?,
    val pcrPid: Int?,
    val videoPid: Int?,
    val videoCodec: String?,
    val audioPid: Int?,
    val audioCodec: String?,
    val program: String = "",
    val provider: String = "",
)

data class ReceivedVideoAccessUnit(
    val annexB: ByteArray,
    val ptsMicroseconds: Long?,
    val codec: String,
    val dtsMicroseconds: Long? = null,
)

data class ReceivedAudioAccessUnit(
    val data: ByteArray,
    val ptsMicroseconds: Long?,
    val codec: String,
    val sampleRate: Int,
    val channelCount: Int,
)

/** Lightweight MPEG-TS PSI and continuity inspector, independent of Android. */
class MpegTsInspector(
    private val onVideoAccessUnit: (ReceivedVideoAccessUnit) -> Unit = {},
    private val onAudioAccessUnit: (ReceivedAudioAccessUnit) -> Unit = {},
) {
    var packetCount = 0L
        private set
    var nullPacketCount = 0L
        private set
    var syncErrors = 0L
        private set
    var continuityErrors = 0L
        private set

    private val lastContinuity = IntArray(8_192) { -1 }
    private var transportBuffer = ByteArray(8_192)
    private var transportStart = 0
    private var transportEnd = 0
    private var transportIsSynchronized = false
    private var pmtPid: Int? = null
    private var serviceId: Int? = null
    private val serviceReader = DvbServiceMetadataReader()
    private var pcrPid: Int? = null
    private var videoPid: Int? = null
    private var videoCodec: String? = null
    private var audioPid: Int? = null
    private var audioCodec: String? = null
    private val videoPayload = ByteArrayOutputStream()
    private var videoPtsMicroseconds: Long? = null
    private var videoDtsMicroseconds: Long? = null
    private val audioPayload = ByteArrayOutputStream()
    private var audioPtsMicroseconds: Long? = null
    private var nextAudioPtsMicroseconds: Long? = null
    private var analysisTracker = TsAnalysisTracker()

    fun takeAnalysis(nowSeconds: Double, elapsedSeconds: Double): TsAnalysis =
        analysisTracker.snapshot(nowSeconds, elapsedSeconds) { pid ->
            when (pid) {
                0 -> "PAT"
                NULL_PID -> "Paquets nuls"
                pmtPid -> "PMT"
                else -> buildList {
                    if (pid == videoPid) add("Vidéo ${videoCodec.orEmpty()}")
                    if (pid == audioPid) add("Audio ${analysisTracker.receivedAudioCodec ?: audioCodec.orEmpty()}")
                    if (pid == pcrPid) add("PCR")
                }.joinToString(" + ").ifEmpty { "Autre" }
            }
        }

    fun consume(data: ByteArray, offset: Int = 0, length: Int = data.size - offset) {
        val safeOffset = offset.coerceIn(0, data.size)
        val safeEnd = (safeOffset + length.coerceAtLeast(0)).coerceAtMost(data.size)
        val rtpPayload = rtpPayloadRange(data, safeOffset, safeEnd)
        appendTransport(
            data,
            rtpPayload?.first ?: safeOffset,
            rtpPayload?.last?.plus(1) ?: safeEnd,
        )

        var cursor = transportStart
        while (transportEnd - cursor >= TS_PACKET_SIZE) {
            if (!transportIsSynchronized) {
                val sync = findTransportSync(transportBuffer, cursor, transportEnd)
                if (sync < 0) {
                    val keep = minOf(TS_PACKET_SIZE - 1, transportEnd - cursor)
                    cursor = transportEnd - keep
                    break
                }
                if (sync != cursor) syncErrors++
                cursor = sync
                transportIsSynchronized = true
            }
            if (transportBuffer[cursor].unsigned() != SYNC_BYTE) {
                syncErrors++
                transportIsSynchronized = false
                cursor++
                continue
            }
            if (transportEnd - cursor >= TS_PACKET_SIZE * 2 &&
                transportBuffer[cursor + TS_PACKET_SIZE].unsigned() != SYNC_BYTE
            ) {
                syncErrors++
                transportIsSynchronized = false
                cursor++
                continue
            }
            inspectPacket(transportBuffer, cursor)
            cursor += TS_PACKET_SIZE
        }
        discardTransportPrefix(cursor)
    }

    fun reset() {
        analysisTracker = TsAnalysisTracker()
        packetCount = 0
        nullPacketCount = 0
        syncErrors = 0
        continuityErrors = 0
        lastContinuity.fill(-1)
        transportStart = 0
        transportEnd = 0
        transportIsSynchronized = false
        pmtPid = null
        serviceId = null
        serviceReader.reset()
        pcrPid = null
        videoPid = null
        videoCodec = null
        audioPid = null
        audioCodec = null
        videoPayload.reset()
        videoPtsMicroseconds = null
        videoDtsMicroseconds = null
        audioPayload.reset()
        audioPtsMicroseconds = null
        nextAudioPtsMicroseconds = null
    }

    fun snapshot() = MpegTsInspection(
        packetCount = packetCount,
        syncErrors = syncErrors,
        continuityErrors = continuityErrors,
        pmtPid = pmtPid,
        pcrPid = pcrPid,
        videoPid = videoPid,
        videoCodec = videoCodec,
        audioPid = audioPid,
        audioCodec = audioCodec,
        program = serviceReader.metadata?.program.orEmpty(),
        provider = serviceReader.metadata?.provider.orEmpty(),
    )

    private fun inspectPacket(data: ByteArray, offset: Int) {
        packetCount++
        val transportError = data[offset + 1].unsigned() and 0x80 != 0
        val payloadUnitStart = data[offset + 1].unsigned() and 0x40 != 0
        val pid = ((data[offset + 1].unsigned() and 0x1F) shl 8) or data[offset + 2].unsigned()
        if (pid == NULL_PID) nullPacketCount++

        val adaptationControl = (data[offset + 3].unsigned() shr 4) and 0x03
        if (!transportError) {
            analysisTracker.packet(pid)
            if (pid == pcrPid && adaptationControl in 2..3 && data[offset + 4].unsigned() >= 7 &&
                data[offset + 5].unsigned() and 0x10 != 0) {
                val base = (data[offset + 6].unsigned().toLong() shl 25) or
                    (data[offset + 7].unsigned().toLong() shl 17) or
                    (data[offset + 8].unsigned().toLong() shl 9) or
                    (data[offset + 9].unsigned().toLong() shl 1) or (data[offset + 10].unsigned().toLong() shr 7)
                val extension = ((data[offset + 10].unsigned() and 1) shl 8) or data[offset + 11].unsigned()
                analysisTracker.pcr(base * 300 + extension)
            }
        }
        val hasPayload = adaptationControl == 1 || adaptationControl == 3
        val discontinuity = adaptationControl == 3 && data[offset + 4].unsigned() > 0 &&
            data[offset + 5].unsigned() and 0x80 != 0
        if (pid != NULL_PID && hasPayload && !transportError) {
            val continuity = data[offset + 3].unsigned() and 0x0F
            val previous = lastContinuity[pid]
            // A repeated UDP/RTP datagram may contain a byte-identical TS
            // packet. As on iOS, discard it instead of appending its payload
            // twice or reporting a false continuity rupture.
            if (!discontinuity && previous == continuity) return
            if (!discontinuity && previous >= 0 && continuity != ((previous + 1) and 0x0F)) {
                continuityErrors++
                analysisTracker.continuityError(pid)
                if(pid == 0x11) serviceReader.discardSection()
                if (pid == videoPid) {
                    videoPayload.reset()
                    videoPtsMicroseconds = null
                    videoDtsMicroseconds = null
                } else if (pid == audioPid) {
                    audioPayload.reset()
                    audioPtsMicroseconds = null
                    nextAudioPtsMicroseconds = null
                }
            }
            lastContinuity[pid] = continuity
        }
        if (!hasPayload || transportError) {
            if(pid == 0x11 && transportError) serviceReader.discardSection()
            return
        }

        val payloadOffset = when (adaptationControl) {
            1 -> offset + 4
            3 -> offset + 5 + data[offset + 4].unsigned()
            else -> return
        }
        val packetEnd = offset + TS_PACKET_SIZE
        if (payloadOffset >= packetEnd) return
        if(pid == 0x11) {
            if(discontinuity) serviceReader.discardSection()
            serviceReader.consume(data.copyOfRange(payloadOffset,packetEnd),payloadUnitStart,serviceId)
        } else if (payloadUnitStart && (pid == 0 || pid == pmtPid)) {
            val pointer = data[payloadOffset].unsigned()
            val sectionOffset = payloadOffset + 1 + pointer
            if (sectionOffset + 3 <= packetEnd) {
                if (pid == 0) parsePat(data, sectionOffset, packetEnd)
                else parsePmt(data, sectionOffset, packetEnd)
            }
        } else if (pid == videoPid) {
            consumeVideoPes(data, payloadOffset, packetEnd, payloadUnitStart)
        } else if (pid == audioPid) {
            consumeAudioPes(data, payloadOffset, packetEnd, payloadUnitStart)
        }
    }

    private fun parsePat(data: ByteArray, offset: Int, packetEnd: Int) {
        if (data[offset].unsigned() != 0x00) return
        val sectionLength = ((data[offset + 1].unsigned() and 0x0F) shl 8) or data[offset + 2].unsigned()
        val sectionEnd = (offset + 3 + sectionLength - 4).coerceAtMost(packetEnd)
        var cursor = offset + 8
        while (cursor + 4 <= sectionEnd) {
            val program = (data[cursor].unsigned() shl 8) or data[cursor + 1].unsigned()
            val candidatePid = ((data[cursor + 2].unsigned() and 0x1F) shl 8) or data[cursor + 3].unsigned()
            if (program != 0) {
                if(serviceId != program || pmtPid != candidatePid) serviceReader.reset()
                serviceId = program
                if (pmtPid != candidatePid) {
                    flushVideoAccessUnit()
                    flushAudioAccessUnits()
                    pmtPid = candidatePid
                    pcrPid = null
                    videoPid = null
                    videoCodec = null
                    audioPid = null
                    audioCodec = null
                }
                return
            }
            cursor += 4
        }
    }

    private fun parsePmt(data: ByteArray, offset: Int, packetEnd: Int) {
        if (data[offset].unsigned() != 0x02 || offset + 12 > packetEnd) return
        val sectionLength = ((data[offset + 1].unsigned() and 0x0F) shl 8) or data[offset + 2].unsigned()
        val sectionEnd = (offset + 3 + sectionLength - 4).coerceAtMost(packetEnd)
        val declaredPcrPid = ((data[offset + 8].unsigned() and 0x1F) shl 8) or data[offset + 9].unsigned()
        if (pcrPid != declaredPcrPid) analysisTracker.resetClock()
        pcrPid = declaredPcrPid
        val programInfoLength = ((data[offset + 10].unsigned() and 0x0F) shl 8) or data[offset + 11].unsigned()
        var cursor = offset + 12 + programInfoLength
        var selectedVideoPid: Int? = null
        var selectedVideoCodec: String? = null
        var selectedAudioPid: Int? = null
        var selectedAudioCodec: String? = null
        while (cursor + 5 <= sectionEnd) {
            val streamType = data[cursor].unsigned()
            val elementaryPid = ((data[cursor + 1].unsigned() and 0x1F) shl 8) or data[cursor + 2].unsigned()
            val infoLength = ((data[cursor + 3].unsigned() and 0x0F) shl 8) or data[cursor + 4].unsigned()
            when (streamType) {
                0x24 -> if (selectedVideoPid == null || selectedVideoCodec != "HEVC") {
                    selectedVideoPid = elementaryPid
                    selectedVideoCodec = "HEVC"
                }
                0x1B -> if (selectedVideoPid == null) {
                    selectedVideoPid = elementaryPid
                    selectedVideoCodec = "H.264"
                }
                0x0F, 0x11 -> if (selectedAudioPid == null) {
                    selectedAudioPid = elementaryPid
                    selectedAudioCodec = "AAC"
                }
                0x03, 0x04 -> if (selectedAudioPid == null) {
                    selectedAudioPid = elementaryPid
                    selectedAudioCodec = "MPEG audio"
                }
            }
            cursor += 5 + infoLength
        }
        if (videoPid != selectedVideoPid || videoCodec != selectedVideoCodec) {
            flushVideoAccessUnit()
            videoPid = selectedVideoPid
            videoCodec = selectedVideoCodec
            selectedVideoPid?.let { lastContinuity[it] = -1 }
        }
        if (audioPid != selectedAudioPid || audioCodec != selectedAudioCodec) {
            analysisTracker.resetAudio()
            flushAudioAccessUnits()
            audioPid = selectedAudioPid
            audioCodec = selectedAudioCodec
            nextAudioPtsMicroseconds = null
            selectedAudioPid?.let { lastContinuity[it] = -1 }
        }
    }

    private fun consumeVideoPes(data: ByteArray, start: Int, end: Int, startsPes: Boolean) {
        var payloadStart = start
        if (startsPes) {
            flushVideoAccessUnit()
            if (end - start < 9 || data[start].unsigned() != 0 ||
                data[start + 1].unsigned() != 0 || data[start + 2].unsigned() != 1
            ) return
            val headerLength = data[start + 8].unsigned()
            payloadStart = start + 9 + headerLength
            if (payloadStart > end) return
            videoPtsMicroseconds = decodePts90k(data, start, end)?.let { it * 1_000L / 90L }
            decodePts90k(data, start, end)?.let { analysisTracker.pts(it, video = true) }
            videoDtsMicroseconds = decodeDts90k(data, start, end)?.let { it * 1_000L / 90L }
        } else if (videoPayload.size() == 0) {
            return
        }
        if (payloadStart < end) {
            if (videoPayload.size() + end - payloadStart > MAX_VIDEO_ACCESS_UNIT_SIZE) {
                videoPayload.reset()
                videoPtsMicroseconds = null
                videoDtsMicroseconds = null
                return
            }
            videoPayload.write(data, payloadStart, end - payloadStart)
        }
    }

    private fun flushVideoAccessUnit() {
        val codec = videoCodec
        if (videoPayload.size() > 0 && codec != null) {
            onVideoAccessUnit(
                ReceivedVideoAccessUnit(
                    annexB = videoPayload.toByteArray(),
                    ptsMicroseconds = videoPtsMicroseconds,
                    codec = codec,
                    dtsMicroseconds = videoDtsMicroseconds,
                ),
            )
        }
        videoPayload.reset()
        videoPtsMicroseconds = null
        videoDtsMicroseconds = null
    }

    private fun consumeAudioPes(data: ByteArray, start: Int, end: Int, startsPes: Boolean) {
        var payloadStart = start
        if (startsPes) {
            flushAudioAccessUnits()
            if (end - start < 9 || data[start].unsigned() != 0 ||
                data[start + 1].unsigned() != 0 || data[start + 2].unsigned() != 1
            ) return
            payloadStart = start + 9 + data[start + 8].unsigned()
            if (payloadStart > end) return
            audioPtsMicroseconds = decodePts90k(data, start, end)?.let { it * 1_000L / 90L }
                ?: nextAudioPtsMicroseconds
            decodePts90k(data, start, end)?.let { analysisTracker.pts(it, video = false) }
        } else if (audioPayload.size() == 0) {
            return
        }
        if (payloadStart < end) audioPayload.write(data, payloadStart, end - payloadStart)
    }

    private fun flushAudioAccessUnits() {
        if (audioPayload.size() == 0) return
        val bytes = audioPayload.toByteArray()
        var offset = 0
        var framePts = audioPtsMicroseconds
        while (offset + 4 <= bytes.size) {
            val header = if (audioCodec == "AAC") adtsHeader(bytes, offset) else mpegAudioHeader(bytes, offset)
            if (header == null) {
                offset++
                continue
            }
            if (offset + header.frameLength > bytes.size) break
            val adtsBytes = if (header.codec == "AAC") {
                if (bytes[offset + 1].unsigned() and 1 != 0) 7 else 9
            } else 0
            analysisTracker.audio(header.codec, header.sampleRate, framePts,
                (header.frameLength - adtsBytes).coerceAtLeast(0), header.samplesPerFrame)
            onAudioAccessUnit(
                ReceivedAudioAccessUnit(
                    data = bytes.copyOfRange(offset, offset + header.frameLength),
                    ptsMicroseconds = framePts,
                    codec = header.codec,
                    sampleRate = header.sampleRate,
                    channelCount = header.channelCount,
                ),
            )
            val durationUs = header.samplesPerFrame * 1_000_000L / header.sampleRate
            framePts = framePts?.plus(durationUs)
            nextAudioPtsMicroseconds = framePts
            offset += header.frameLength
        }
        audioPayload.reset()
        audioPtsMicroseconds = null
    }

    private data class AudioFrameHeader(
        val codec: String,
        val sampleRate: Int,
        val channelCount: Int,
        val samplesPerFrame: Int,
        val frameLength: Int,
    )

    private fun adtsHeader(bytes: ByteArray, offset: Int): AudioFrameHeader? {
        if (offset + 7 > bytes.size || bytes[offset].unsigned() != 0xFF ||
            bytes[offset + 1].unsigned() and 0xF6 != 0xF0
        ) return null
        val frequencyIndex = (bytes[offset + 2].unsigned() shr 2) and 0x0F
        val sampleRates = intArrayOf(96_000, 88_200, 64_000, 48_000, 44_100, 32_000, 24_000,
            22_050, 16_000, 12_000, 11_025, 8_000, 7_350)
        if (frequencyIndex !in sampleRates.indices) return null
        val channels = ((bytes[offset + 2].unsigned() and 1) shl 2) or
            (bytes[offset + 3].unsigned() shr 6)
        val frameLength = ((bytes[offset + 3].unsigned() and 3) shl 11) or
            (bytes[offset + 4].unsigned() shl 3) or (bytes[offset + 5].unsigned() shr 5)
        if (channels <= 0 || frameLength < 7) return null
        val blocks = (bytes[offset + 6].unsigned() and 3) + 1
        return AudioFrameHeader("AAC", sampleRates[frequencyIndex], channels, 1_024 * blocks, frameLength)
    }

    private fun mpegAudioHeader(bytes: ByteArray, offset: Int): AudioFrameHeader? {
        if (offset + 4 > bytes.size) return null
        val header = (bytes[offset].unsigned().toLong() shl 24) or
            (bytes[offset + 1].unsigned().toLong() shl 16) or
            (bytes[offset + 2].unsigned().toLong() shl 8) or bytes[offset + 3].unsigned().toLong()
        if (header ushr 21 != 0x7FFL) return null
        val versionBits = ((header ushr 19) and 3).toInt()
        val layerBits = ((header ushr 17) and 3).toInt()
        val bitrateIndex = ((header ushr 12) and 0x0F).toInt()
        val sampleRateIndex = ((header ushr 10) and 3).toInt()
        val padding = ((header ushr 9) and 1).toInt()
        val channelMode = ((header ushr 6) and 3).toInt()
        if (versionBits == 1 || layerBits == 0 || bitrateIndex !in 1..14 || sampleRateIndex >= 3) return null
        val mpeg1 = versionBits == 3
        val codec = when (layerBits) { 3 -> "MP1"; 2 -> "MP2"; else -> "MP3" }
        val table = when {
            mpeg1 && codec == "MP1" -> intArrayOf(32,64,96,128,160,192,224,256,288,320,352,384,416,448)
            mpeg1 && codec == "MP2" -> intArrayOf(32,48,56,64,80,96,112,128,160,192,224,256,320,384)
            mpeg1 -> intArrayOf(32,40,48,56,64,80,96,112,128,160,192,224,256,320)
            codec == "MP1" -> intArrayOf(32,48,56,64,80,96,112,128,144,160,176,192,224,256)
            else -> intArrayOf(8,16,24,32,40,48,56,64,80,96,112,128,144,160)
        }
        val sampleRate = intArrayOf(44_100, 48_000, 32_000)[sampleRateIndex] /
            when (versionBits) { 3 -> 1; 2 -> 2; else -> 4 }
        val bitrate = table[bitrateIndex - 1] * 1_000
        val samples = when (codec) { "MP1" -> 384; "MP3" -> if (mpeg1) 1_152 else 576; else -> 1_152 }
        val frameLength = when (codec) {
            "MP1" -> (12 * bitrate / sampleRate + padding) * 4
            "MP3" -> (if (mpeg1) 144 else 72) * bitrate / sampleRate + padding
            else -> 144 * bitrate / sampleRate + padding
        }
        return AudioFrameHeader(codec, sampleRate, if (channelMode == 3) 1 else 2, samples, frameLength)
    }

    private fun decodePts90k(data: ByteArray, pesStart: Int, end: Int): Long? {
        if (end - pesStart < 14 || data[pesStart + 7].unsigned() and 0x80 == 0) return null
        return decodeTimestamp90k(data, pesStart + 9, end)
    }

    private fun decodeDts90k(data: ByteArray, pesStart: Int, end: Int): Long? {
        if (end - pesStart < 19 || data[pesStart + 7].unsigned() and 0xC0 != 0xC0) return null
        return decodeTimestamp90k(data, pesStart + 14, end)
    }

    private fun decodeTimestamp90k(data: ByteArray, p: Int, end: Int): Long? {
        if (p + 5 > end) return null
        return ((data[p].unsigned().toLong() shr 1 and 0x07) shl 30) or
            (data[p + 1].unsigned().toLong() shl 22) or
            ((data[p + 2].unsigned().toLong() shr 1 and 0x7F) shl 15) or
            (data[p + 3].unsigned().toLong() shl 7) or
            (data[p + 4].unsigned().toLong() shr 1 and 0x7F)
    }

    private fun appendTransport(data: ByteArray, start: Int, end: Int) {
        val count = (end - start).coerceAtLeast(0)
        if (count == 0) return
        val existing = transportEnd - transportStart
        if (transportEnd + count > transportBuffer.size) {
            if (existing + count <= transportBuffer.size) {
                transportBuffer.copyInto(transportBuffer, 0, transportStart, transportEnd)
            } else {
                var capacity = transportBuffer.size
                while (capacity < existing + count) capacity *= 2
                val expanded = ByteArray(capacity)
                transportBuffer.copyInto(expanded, 0, transportStart, transportEnd)
                transportBuffer = expanded
            }
            transportStart = 0
            transportEnd = existing
        }
        data.copyInto(transportBuffer, transportEnd, start, end)
        transportEnd += count
    }

    private fun discardTransportPrefix(newStart: Int) {
        transportStart = newStart.coerceIn(transportStart, transportEnd)
        if (transportStart == transportEnd) {
            transportStart = 0
            transportEnd = 0
        } else if (transportStart > transportBuffer.size / 2) {
            val remaining = transportEnd - transportStart
            transportBuffer.copyInto(transportBuffer, 0, transportStart, transportEnd)
            transportStart = 0
            transportEnd = remaining
        }
    }

    private fun findTransportSync(data: ByteArray, start: Int, end: Int): Int {
        if (end - start < TS_PACKET_SIZE) return -1
        val lastCandidate = end - TS_PACKET_SIZE
        var candidate = start
        while (candidate <= lastCandidate) {
            if (data[candidate].unsigned() == SYNC_BYTE) {
                if (candidate + TS_PACKET_SIZE < end) {
                    if (data[candidate + TS_PACKET_SIZE].unsigned() == SYNC_BYTE) return candidate
                } else if (candidate == start) {
                    return candidate
                }
            }
            candidate++
        }
        return -1
    }

    /** Removes an RFC 2250 RTP header when payload type 33 carries MPEG-TS. */
    private fun rtpPayloadRange(data: ByteArray, start: Int, end: Int): IntRange? {
        if (end - start < 12 || data[start].unsigned() and 0xC0 != 0x80 ||
            data[start + 1].unsigned() and 0x7F != 33
        ) return null
        val sourceCount = data[start].unsigned() and 0x0F
        var payloadStart = start + 12 + sourceCount * 4
        if (payloadStart > end) return null
        if (data[start].unsigned() and 0x10 != 0) {
            if (payloadStart + 4 > end) return null
            val extensionWords = (data[payloadStart + 2].unsigned() shl 8) or
                data[payloadStart + 3].unsigned()
            payloadStart += 4 + extensionWords * 4
        }
        val padding = if (data[start].unsigned() and 0x20 != 0) data[end - 1].unsigned() else 0
        val payloadEnd = end - padding
        val payloadSize = payloadEnd - payloadStart
        if (payloadStart >= payloadEnd || payloadSize < TS_PACKET_SIZE ||
            payloadSize % TS_PACKET_SIZE != 0 || data[payloadStart].unsigned() != SYNC_BYTE
        ) return null
        return payloadStart until payloadEnd
    }

    private fun Byte.unsigned() = toInt() and 0xFF

    companion object {
        private const val TS_PACKET_SIZE = 188
        private const val SYNC_BYTE = 0x47
        private const val NULL_PID = 0x1FFF
        private const val MAX_VIDEO_ACCESS_UNIT_SIZE = 4 * 1024 * 1024
    }
}
