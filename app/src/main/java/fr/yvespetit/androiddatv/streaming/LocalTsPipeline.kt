package fr.yvespetit.androiddatv.streaming

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max

data class LocalTsPipelineState(
    val running: Boolean = false,
    val datagrams: Long = 0,
    val measuredBitrateKbps: Double = 0.0,
    val videoPackets: Long = 0,
    val audioPackets: Long = 0,
    val pcrPackets: Long = 0,
    val nullPacketPercent: Int = 0,
    val continuityErrors: Long = 0,
    val synchronizationErrors: Long = 0,
    val queuedVideoMilliseconds: Int = 0,
    val videoPtsMinusPcrMilliseconds: Int? = null,
)

/** Generates and validates a complete CBR transport stream without network output. */
class LocalTsPipeline(
    private val transportBitrate: Int = 2_000_000,
    videoPtsPcrDelaySeconds: Double = 1.5,
    audioDelaySeconds: Double = 0.0,
    udpEndpoint: UdpEndpoint? = null,
    networkStatusHandler: (UdpSenderStatus) -> Unit = {},
    private val failureHandler: (Throwable) -> Unit = {},
    private val stateHandler: (LocalTsPipelineState) -> Unit,
    antiDriftSafetyMarginSeconds: Double = 0.0,
) : AutoCloseable {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val running = AtomicBoolean(false)
    private val muxer = MpegTsMuxer(
        transportBitrate = transportBitrate,
        ptsPcrDelaySeconds = videoPtsPcrDelaySeconds,
        audioDelaySeconds = audioDelaySeconds,
        antiDriftSafetyMarginSeconds = antiDriftSafetyMarginSeconds,
    )
    private val sink = LocalTsAnalyzingSink { sinkState ->
        val timing = muxer.timingSnapshot()
        Log.i("AndroidDATV-TXTS", "débitTS=${sinkState.measuredBitrateKbps.toInt()}kbit/s " +
            "vidéo=${timing.videoPayloadBitrateKbps}kbit/s " +
            "PTS-PCR=${timing.videoPtsMinusPcrMilliseconds}ms " +
            "file=${timing.queuedVideoMilliseconds}ms nulls=${timing.nullPacketPercent}%")
        muxer.resetTimingInterval()
        publish(
            LocalTsPipelineState(
                running = running.get(),
                datagrams = sinkState.datagrams,
                measuredBitrateKbps = sinkState.measuredBitrateKbps,
                videoPackets = sinkState.videoPackets,
                audioPackets = sinkState.audioPackets,
                pcrPackets = sinkState.pcrPackets,
                nullPacketPercent = timing.nullPacketPercent,
                continuityErrors = sinkState.continuityErrors,
                synchronizationErrors = sinkState.synchronizationErrors,
                queuedVideoMilliseconds = timing.queuedVideoMilliseconds,
                videoPtsMinusPcrMilliseconds = timing.videoPtsMinusPcrMilliseconds,
            )
        )
    }
    private val outputSink = udpEndpoint?.let { endpoint ->
        CombinedTsDatagramSink(
            listOf(
                sink,
                UdpTsSender(endpoint) { status ->
                    mainHandler.post { networkStatusHandler(status) }
                },
            )
        )
    } ?: sink
    private val pacedSender = MpegTsPacedSender(
        transportBitrate = transportBitrate,
        muxer = muxer,
        sink = outputSink,
        errorHandler = { error ->
            running.set(false)
            publish(LocalTsPipelineState(running = false))
            failureHandler(error)
        },
    )

    fun start(): Boolean {
        check(running.compareAndSet(false, true))
        return try {
            pacedSender.start()
            publish(LocalTsPipelineState(running = true))
            true
        } catch (error: Throwable) {
            running.set(false)
            publish(LocalTsPipelineState(running = false))
            failureHandler(error)
            false
        }
    }

    fun pushVideo(accessUnit: EncodedVideoAccessUnit) {
        if (running.get()) muxer.pushVideo(accessUnit)
    }

    /** Apply backpressure BEFORE encoding, never drop a reference picture afterwards. */
    val canAcceptVideoFrame: Boolean
        get() = running.get() && muxer.canAcceptVideoFrame

    fun pushAudio(accessUnit: EncodedAudioAccessUnit) {
        if (running.get()) muxer.pushAudio(accessUnit)
    }

    override fun close() {
        if (!running.getAndSet(false)) return
        pacedSender.close()
        publish(LocalTsPipelineState(running = false))
    }

    private fun publish(state: LocalTsPipelineState) {
        mainHandler.post { stateHandler(state) }
    }
}

private class CombinedTsDatagramSink(
    private val sinks: List<TsDatagramSink>,
) : TsDatagramSink {
    override fun start() {
        var startedCount = 0
        try {
            sinks.forEach { sink ->
                sink.start()
                startedCount++
            }
        } catch (error: Throwable) {
            sinks.take(startedCount).asReversed().forEach { runCatching { it.close() } }
            throw error
        }
    }

    override fun send(datagram: ByteArray) {
        sinks.forEach { it.send(datagram) }
    }

    override fun close() {
        sinks.asReversed().forEach { runCatching { it.close() } }
    }
}

private data class LocalTsSinkState(
    val datagrams: Long,
    val measuredBitrateKbps: Double,
    val videoPackets: Long,
    val audioPackets: Long,
    val pcrPackets: Long,
    val continuityErrors: Long,
    val synchronizationErrors: Long,
)

private class LocalTsAnalyzingSink(
    private val stateHandler: (LocalTsSinkState) -> Unit,
) : TsDatagramSink {
    private val lock = Any()
    private var startedAt = 0L
    private var lastReportAt = 0L
    private var datagrams = 0L
    private var bytes = 0L
    private var videoPackets = 0L
    private var audioPackets = 0L
    private var pcrPackets = 0L
    private var continuityErrors = 0L
    private var synchronizationErrors = 0L
    private val lastPayloadContinuity = mutableMapOf<Int, Int>()

    override fun start() = synchronized(lock) {
        startedAt = SystemClock.elapsedRealtime()
        lastReportAt = startedAt
        datagrams = 0
        bytes = 0
        videoPackets = 0
        audioPackets = 0
        pcrPackets = 0
        continuityErrors = 0
        synchronizationErrors = 0
        lastPayloadContinuity.clear()
    }

    override fun send(datagram: ByteArray) = synchronized(lock) {
        if (datagram.size != MpegTsMuxer.DATAGRAM_SIZE) {
            synchronizationErrors++
            return@synchronized
        }
        datagrams++
        bytes += datagram.size
        repeat(MpegTsMuxer.PACKETS_PER_DATAGRAM) { index ->
            inspectPacket(datagram, index * MpegTsMuxer.TS_PACKET_SIZE)
        }
        val now = SystemClock.elapsedRealtime()
        if (now - lastReportAt >= REPORT_INTERVAL_MILLISECONDS) {
            val elapsed = max(1, now - startedAt)
            stateHandler(
                LocalTsSinkState(
                    datagrams = datagrams,
                    measuredBitrateKbps = bytes * 8.0 / elapsed,
                    videoPackets = videoPackets,
                    audioPackets = audioPackets,
                    pcrPackets = pcrPackets,
                    continuityErrors = continuityErrors,
                    synchronizationErrors = synchronizationErrors,
                )
            )
            lastReportAt = now
        }
    }

    private fun inspectPacket(datagram: ByteArray, offset: Int) {
        if (datagram[offset].unsigned() != 0x47) {
            synchronizationErrors++
            return
        }
        val pid = ((datagram[offset + 1].unsigned() and 0x1F) shl 8) or
            datagram[offset + 2].unsigned()
        val control = (datagram[offset + 3].unsigned() shr 4) and 0x03
        val continuity = datagram[offset + 3].unsigned() and 0x0F
        val hasPayload = control == 1 || control == 3
        if (pid != MpegTsMuxer.NULL_PID) {
            val previous = lastPayloadContinuity[pid]
            if (hasPayload) {
                if (previous != null && continuity != ((previous + 1) and 0x0F)) continuityErrors++
                lastPayloadContinuity[pid] = continuity
            } else if (control == 2 && previous != null && continuity != previous) {
                continuityErrors++
            }
        }
        if (pid == MpegTsMuxer.VIDEO_PID) {
            videoPackets++
            if (control and 2 != 0 && datagram[offset + 4].unsigned() >= 7 &&
                datagram[offset + 5].unsigned() and 0x10 != 0
            ) {
                pcrPackets++
            }
        }
        if (pid == MpegTsMuxer.AUDIO_PID) audioPackets++
    }

    override fun close() = Unit

    private fun Byte.unsigned(): Int = toInt() and 0xFF

    private companion object {
        const val REPORT_INTERVAL_MILLISECONDS = 1_000L
    }
}
