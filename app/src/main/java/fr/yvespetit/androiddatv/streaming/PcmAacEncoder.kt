package fr.yvespetit.androiddatv.streaming

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.SystemClock
import java.io.Closeable
import kotlin.math.abs

/** Encodes interleaved mono PCM16 into timed AAC-LC access units with ADTS headers. */
class PcmAacEncoder(
    private val sampleRate: Int,
    private val bitrate: Int,
    private val codecName: String? = null,
    private val statusHandler: (String) -> Unit = {},
    private val outputHandler: (EncodedAudioAccessUnit) -> Unit,
) : Closeable {
    init {
        require(sampleRate in AdtsHeader.supportedSampleRates)
        require(bitrate > 0)
    }

    private var codec: MediaCodec? = null
    private var pendingPcm = ByteArray(0)
    private var nextPtsMicroseconds: Long? = null
    private var muted = false

    @Synchronized
    fun start() {
        if (codec != null) return
        val format = makeFormat()
        val selectedCodec = codecName
            ?: MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(format)
            ?: error("Aucun encodeur AAC n’accepte $sampleRate Hz à ${bitrate / 1_000} kbit/s.")
        val created = MediaCodec.createByCodecName(selectedCodec)
        try {
            created.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            created.start()
            codec = created
            statusHandler("AAC prêt : $sampleRate Hz mono • ${bitrate / 1_000} kbit/s • $selectedCodec")
        } catch (error: Throwable) {
            created.release()
            throw error
        }
    }

    @Synchronized
    fun setMuted(value: Boolean) {
        if (value && !muted) pendingPcm.fill(0)
        muted = value
    }

    /**
     * Supplies mono signed PCM16 in native little-endian order.
     * The encoder owns framing: callbacks may contain any whole number of samples.
     */
    @Synchronized
    fun encode(pcm16Mono: ByteArray, presentationTimeMicroseconds: Long) {
        require(pcm16Mono.size % BYTES_PER_SAMPLE == 0) { "Le PCM16 doit contenir des échantillons complets." }
        if (pcm16Mono.isEmpty()) return
        val activeCodec = checkNotNull(codec) { "L’encodeur AAC n’est pas démarré." }
        val safePts = presentationTimeMicroseconds.coerceAtLeast(0)
        val currentNextPts = nextPtsMicroseconds
        if (currentNextPts == null ||
            (pendingPcm.isEmpty() && abs(safePts - currentNextPts) > DISCONTINUITY_MICROSECONDS)
        ) {
            nextPtsMicroseconds = safePts
        }
        appendPcm(if (muted) ByteArray(pcm16Mono.size) else pcm16Mono)

        while (pendingPcm.size >= PCM_BYTES_PER_ACCESS_UNIT) {
            val frame = pendingPcm.copyOfRange(0, PCM_BYTES_PER_ACCESS_UNIT)
            pendingPcm = pendingPcm.copyOfRange(PCM_BYTES_PER_ACCESS_UNIT, pendingPcm.size)
            val pts = nextPtsMicroseconds ?: safePts
            queueInput(activeCodec, frame, pts, 0)
            nextPtsMicroseconds = pts + ACCESS_UNIT_DURATION_MICROSECONDS / sampleRate
            drainOutput(activeCodec, waitForEndOfStream = false)
        }
    }

    @Synchronized
    override fun close() {
        val activeCodec = codec ?: return
        try {
            // Incomplete PCM cannot form an AAC-LC access unit and is intentionally dropped.
            pendingPcm = ByteArray(0)
            val pts = nextPtsMicroseconds ?: 0
            queueInput(activeCodec, ByteArray(0), pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            drainOutput(activeCodec, waitForEndOfStream = true)
            activeCodec.stop()
        } catch (error: Throwable) {
            statusHandler("Arrêt AAC : ${codecErrorMessage(error)}")
        } finally {
            activeCodec.release()
            codec = null
            nextPtsMicroseconds = null
            pendingPcm = ByteArray(0)
            statusHandler("AAC arrêté")
        }
    }

    private fun makeFormat(): MediaFormat = MediaFormat.createAudioFormat(MIME_AAC, sampleRate, 1).apply {
        setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
        setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
        setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, PCM_BYTES_PER_ACCESS_UNIT)
        if (Build.VERSION.SDK_INT >= 24) {
            setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
        }
    }

    private fun appendPcm(bytes: ByteArray) {
        val combined = ByteArray(pendingPcm.size + bytes.size)
        pendingPcm.copyInto(combined)
        bytes.copyInto(combined, destinationOffset = pendingPcm.size)
        pendingPcm = combined
    }

    private fun queueInput(codec: MediaCodec, bytes: ByteArray, pts: Long, flags: Int) {
        val deadline = SystemClock.elapsedRealtime() + INPUT_TIMEOUT_MILLISECONDS
        while (SystemClock.elapsedRealtime() < deadline) {
            val index = codec.dequeueInputBuffer(CODEC_POLL_MICROSECONDS)
            if (index >= 0) {
                val input = checkNotNull(codec.getInputBuffer(index))
                input.clear()
                input.put(bytes)
                codec.queueInputBuffer(index, 0, bytes.size, pts, flags)
                return
            }
            drainOutput(codec, waitForEndOfStream = false)
        }
        error("Délai dépassé en attendant un tampon d’entrée AAC.")
    }

    private fun drainOutput(codec: MediaCodec, waitForEndOfStream: Boolean) {
        val info = MediaCodec.BufferInfo()
        val deadline = SystemClock.elapsedRealtime() + if (waitForEndOfStream) {
            OUTPUT_END_TIMEOUT_MILLISECONDS
        } else {
            OUTPUT_POLL_WINDOW_MILLISECONDS
        }
        var reachedEnd = false
        do {
            val outputIndex = codec.dequeueOutputBuffer(info, CODEC_POLL_MICROSECONDS)
            when {
                outputIndex >= 0 -> {
                    if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        val payload = codec.getOutputBuffer(outputIndex).copyBytes(info.offset, info.size)
                        val adts = AdtsHeader.create(payload.size, sampleRate) + payload
                        outputHandler(
                            EncodedAudioAccessUnit(
                                adts = adts,
                                ptsSeconds = info.presentationTimeUs / 1_000_000.0,
                                sampleRate = sampleRate,
                            )
                        )
                    }
                    reachedEnd = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    codec.releaseOutputBuffer(outputIndex, false)
                }
                outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    statusHandler("AAC actif : $sampleRate Hz mono • ${bitrate / 1_000} kbit/s")
                }
                outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER && !waitForEndOfStream -> return
            }
        } while (!reachedEnd && SystemClock.elapsedRealtime() < deadline)
        if (waitForEndOfStream && !reachedEnd) {
            error("Délai dépassé en attendant la fin du flux AAC.")
        }
    }

    private fun java.nio.ByteBuffer?.copyBytes(offset: Int, size: Int): ByteArray {
        val source = checkNotNull(this)
        val duplicate = source.duplicate()
        duplicate.position(offset)
        duplicate.limit(offset + size)
        return ByteArray(size).also(duplicate::get)
    }

    private fun codecErrorMessage(error: Throwable): String =
        if (error is MediaCodec.CodecException) error.diagnosticInfo
        else error.message ?: error.javaClass.simpleName

    companion object {
        const val SAMPLES_PER_ACCESS_UNIT = 1_024
        private const val MIME_AAC = "audio/mp4a-latm"
        private const val BYTES_PER_SAMPLE = 2
        private const val PCM_BYTES_PER_ACCESS_UNIT = SAMPLES_PER_ACCESS_UNIT * BYTES_PER_SAMPLE
        private const val ACCESS_UNIT_DURATION_MICROSECONDS = SAMPLES_PER_ACCESS_UNIT * 1_000_000L
        private const val DISCONTINUITY_MICROSECONDS = 100_000L
        private const val CODEC_POLL_MICROSECONDS = 10_000L
        private const val INPUT_TIMEOUT_MILLISECONDS = 500L
        private const val OUTPUT_POLL_WINDOW_MILLISECONDS = 25L
        private const val OUTPUT_END_TIMEOUT_MILLISECONDS = 2_000L
    }
}
