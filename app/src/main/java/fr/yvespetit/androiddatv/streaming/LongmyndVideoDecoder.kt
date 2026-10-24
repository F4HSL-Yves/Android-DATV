package fr.yvespetit.androiddatv.streaming

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.view.Surface
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

data class LongmyndVideoState(
    val status: String = "En attente d’une piste vidéo",
    val codec: String? = null,
    val width: Int? = null,
    val height: Int? = null,
    val decodedFrames: Long = 0,
    val displayAspectRatio: Float = 16f / 9f,
    val frameRate: Double? = null,
)

/** Hardware H.264/HEVC decoder for the Longmynd return path. */
class LongmyndVideoDecoder(
    private val playbackClock: ReturnPlaybackClock,
    private val onState: (LongmyndVideoState) -> Unit,
) {
    private val thread = HandlerThread("Longmynd-video-decode").apply { start() }
    private val handler = Handler(thread.looper)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingAccessUnits = AtomicInteger()
    private val streamGeneration = AtomicInteger()
    @Volatile private var decoderGeneration = 0

    private var surface: Surface? = null
    private var ownsSurface = false
    private var decoder: MediaCodec? = null
    private var outputWidth: Int? = null
    private var outputHeight: Int? = null
    private var outputAspectRatio = 16f / 9f
    private var activeCodec: String? = null
    private var vps: ByteArray? = null
    private var sps: ByteArray? = null
    private var pps: ByteArray? = null
    private var waitingForKeyFrame = true
    private var decodedFrames = 0L
    private val receivedFrameRate = ReceivedFrameRate()
    private var fallbackPtsUs = 0L
    private var firstOutputPtsUs: Long? = null
    private var firstRenderTimeNs = 0L
    private val preroll = VideoPrerollQueue()
    private var prerollFirstPtsUs: Long? = null
    private var prerollStartedNs = 0L
    private var playbackStarted = false
    private var pumpScheduled = false
    private val pumpRunnable = Runnable {
        pumpScheduled = false
        pumpDecodeQueue()
    }
    private var receivedAccessUnits = 0L
    private var submittedAccessUnits = 0L
    private var droppedAccessUnits = 0L
    private var lastInputPtsUs: Long? = null
    private var lastInputDtsUs: Long? = null
    @Volatile private var released = false

    fun setSurface(value: Surface?, ownsSurface: Boolean = true) {
        if (released) {
            if (ownsSurface) value?.release()
            return
        }
        runSynchronized {
            stopDecoder()
            if (this.ownsSurface) surface?.release()
            surface = value
            this.ownsSurface = ownsSurface
            waitingForKeyFrame = true
            clearPreroll()
            publish("${activeCodec ?: "Vidéo"} détecté • attente d’une image clé")
        }
    }

    fun consume(accessUnit: ReceivedVideoAccessUnit) {
        val generation = streamGeneration.get()
        receivedAccessUnits++
        if (released || pendingAccessUnits.incrementAndGet() > MAX_PENDING_ACCESS_UNITS) {
            droppedAccessUnits++
            pendingAccessUnits.decrementAndGet()
            return
        }
        handler.post {
            try {
                if(generation == streamGeneration.get()) consumeOnDecoderThread(accessUnit)
            } finally {
                pendingAccessUnits.decrementAndGet()
            }
        }
    }

    fun reset() {
        if (released) return
        streamGeneration.incrementAndGet()
        handler.post { resetOnDecoderThread("Flux changé • attente de la nouvelle image clé") }
    }

    fun release() {
        if (released) return
        released = true
        runSynchronized {
            stopDecoder()
            if (ownsSurface) surface?.release()
            surface = null
            ownsSurface = false
        }
        thread.quitSafely()
    }

    private fun consumeOnDecoderThread(accessUnit: ReceivedVideoAccessUnit) {
        val units = annexBNalUnits(accessUnit.annexB)
        if (units.isEmpty()) return
        if (activeCodec != accessUnit.codec) {
            stopDecoder()
            clearPreroll()
            activeCodec = accessUnit.codec
            vps = null
            sps = null
            pps = null
            waitingForKeyFrame = true
            decodedFrames = 0
            publish("${accessUnit.codec} détecté • attente des paramètres vidéo")
        }

        units.forEach { unit ->
            val type = nalType(unit, accessUnit.codec)
            when (accessUnit.codec) {
                "HEVC" -> when (type) {
                    32 -> if (!unit.contentEquals(vps)) vps = unit
                    33 -> if (!unit.contentEquals(sps)) sps = unit
                    34 -> if (!unit.contentEquals(pps)) pps = unit
                }
                "H.264" -> when (type) {
                    7 -> if (!unit.contentEquals(sps)) sps = unit
                    8 -> if (!unit.contentEquals(pps)) pps = unit
                }
            }
        }

        // Broadcast encoders repeat (and occasionally refresh) SPS/PPS in the
        // stream. MediaCodec accepts those parameter sets in-band. Restarting
        // the codec here produced a visible freeze every couple of seconds.
        // A real codec or surface change is handled by the reset paths above.
        val hasVcl = units.any { unit ->
            when (accessUnit.codec) {
                "HEVC" -> nalType(unit, accessUnit.codec) in 0..31
                else -> nalType(unit, accessUnit.codec) in 1..5
            }
        }
        if (!hasVcl) return
        receivedFrameRate.note(accessUnit.ptsMicroseconds)
        val keyFrame = units.any { unit ->
            when (accessUnit.codec) {
                "HEVC" -> nalType(unit, accessUnit.codec) in 16..21
                else -> {
                    val type = nalType(unit, accessUnit.codec)
                    type == 5 || (type == 1 && isH264IntraSlice(unit))
                }
            }
        }
        if (waitingForKeyFrame) {
            if (!keyFrame) return
            waitingForKeyFrame = false
            clearPreroll()
            prerollStartedNs = System.nanoTime()
            prerollFirstPtsUs = accessUnit.ptsMicroseconds
            playbackClock.noteVideoPts(accessUnit.ptsMicroseconds)
            publish("${accessUnit.codec} reçu • mise en mémoire 1,5 s")
        }

        if (!playbackStarted) {
            if (!preroll.canAppend(accessUnit)) {
                resetOnDecoderThread("Tampon vidéo saturé • attente d’une image clé")
                return
            }
            preroll.addLast(accessUnit)
            val ptsBufferedUs = accessUnit.ptsMicroseconds?.let { latest ->
                prerollFirstPtsUs?.let { first -> latest - first }
            } ?: 0L
            val wallBufferedNs = System.nanoTime() - prerollStartedNs
            if (ptsBufferedUs < PLAYOUT_DELAY_US && wallBufferedNs < PLAYOUT_DELAY_NS) return
            if (decoder == null && !configureDecoder(accessUnit.codec)) return
            playbackStarted = true
            firstOutputPtsUs = null
            firstRenderTimeNs = 0L
            pumpDecodeQueue()
            return
        }

        if (!preroll.canAppend(accessUnit)) {
            resetOnDecoderThread("File vidéo saturée • attente d’une image clé")
            return
        }
        preroll.addLast(accessUnit)
        pumpDecodeQueue()
    }

    private fun pumpDecodeQueue() {
        if (!playbackStarted || decoderGeneration != streamGeneration.get()) return
        val codec = decoder ?: return
        // Output becomes available asynchronously. Drain it even when no input
        // buffer is free: otherwise retained output blocks the input pool and
        // the compressed queue fills until a destructive decoder reset.
        drainOutput(codec)
        var submitted = 0
        while (preroll.isNotEmpty() && submitted < MAX_SUBMISSIONS_PER_PUMP) {
            val next = preroll.first()
            submissionDelayMs(next)?.let { delayMs ->
                schedulePump(delayMs)
                return
            }
            if (!queueForDecode(next)) {
                schedulePump()
                return
            }
            preroll.removeFirst()
            submitted++
        }
        // The last submitted picture may finish after this call; polling must
        // continue even when the application input queue is temporarily empty.
        schedulePump()
    }

    /**
     * Keep the 1.5 s jitter buffer in the application, as iOS-DATV does, and
     * expose only a short window to MediaCodec/Surface.  Queuing the complete
     * preroll at once made SurfaceTexture hold roughly 1.6 s of future frames;
     * bursts in the received PES stream could then become visible judder.
     */
    private fun submissionDelayMs(accessUnit: ReceivedVideoAccessUnit): Long? {
        // H.264 with B pictures is transported in decode order. Its PTS can
        // jump ahead of following pictures, so gating input on PTS deadlocks
        // the decoder until the presentation clock catches up. iOS-DATV uses
        // DTS for this feeding deadline and PTS only for presentation.
        val decodeTimeUs = accessUnit.dtsMicroseconds ?: accessUnit.ptsMicroseconds ?: return null
        val anchorPts = firstOutputPtsUs ?: return null
        val elapsedUs = ((System.nanoTime() - firstRenderTimeNs) / 1_000L).coerceAtLeast(0L)
        // The observed H.264 beacon carries several PES units for fewer
        // decoded pictures and uses reordered pictures. MediaCodec therefore
        // needs a deeper compressed-data reserve than the HEVC decoder to
        // keep a safe presentation lead.
        val horizonUs = if (activeCodec == "H.264") {
            H264_DECODER_SUBMISSION_HORIZON_US
        } else {
            DECODER_SUBMISSION_HORIZON_US
        }
        val deadlinePts = anchorPts + elapsedUs + horizonUs
        val audioTarget = if (playbackClock.hasAudioPresentation()) {
            playbackClock.videoTargetHostTimeNanoseconds(decodeTimeUs)
        } else null
        val waitUs = audioTarget?.let { (it - System.nanoTime()) / 1_000L - horizonUs }
            ?: (decodeTimeUs - deadlinePts)
        if (waitUs <= 0L) return null
        return (waitUs / 1_000L).coerceIn(MIN_PUMP_DELAY_MS, MAX_PUMP_DELAY_MS)
    }

    private fun schedulePump(delayMs: Long = DECODER_RETRY_DELAY_MS) {
        if (!playbackStarted || pumpScheduled) return
        pumpScheduled = true
        handler.postDelayed(pumpRunnable, delayMs)
    }

    private fun queueForDecode(accessUnit: ReceivedVideoAccessUnit): Boolean {
        val codec = decoder ?: return false
        try {
            // A zero timeout silently discarded access units whenever the
            // hardware decoder briefly retained all its input buffers.  DATV
            // streams are low frame-rate, so waiting a small bounded interval
            // is preferable to producing a visible freeze.
            val inputIndex = codec.dequeueInputBuffer(0)
            if (inputIndex < 0) return false
            val input = codec.getInputBuffer(inputIndex) ?: return false
            if (accessUnit.annexB.size > input.capacity()) {
                resetOnDecoderThread("Image vidéo trop grande pour le décodeur")
                return false
            }
            input.clear()
            input.put(accessUnit.annexB)
            val pts = accessUnit.ptsMicroseconds ?: fallbackPtsUs.also { fallbackPtsUs += 40_000 }
            codec.queueInputBuffer(inputIndex, 0, accessUnit.annexB.size, pts, 0)
            submittedAccessUnits++
            lastInputPtsUs = pts
            lastInputDtsUs = accessUnit.dtsMicroseconds
            drainOutput(codec)
            return true
        } catch (error: Exception) {
            resetOnDecoderThread("Erreur ${accessUnit.codec} : ${error.message ?: error.javaClass.simpleName}")
            return false
        }
    }

    private fun configureDecoder(codecName: String): Boolean {
        val outputSurface = surface ?: run {
            publish("$codecName reçu • aperçu RF non disponible")
            return false
        }
        val mime = if (codecName == "HEVC") MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
        val format = MediaFormat.createVideoFormat(mime, 1280, 720).apply {
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MAX_ACCESS_UNIT_SIZE)
            if (codecName == "HEVC") {
                val parameterSets = listOfNotNull(vps, sps, pps)
                if (parameterSets.size < 3) return false
                setByteBuffer("csd-0", ByteBuffer.wrap(parameterSets.joinWithStartCodes()))
            } else {
                val avcSps = sps ?: return false
                val avcPps = pps ?: return false
                setByteBuffer("csd-0", ByteBuffer.wrap(avcSps.withStartCode()))
                setByteBuffer("csd-1", ByteBuffer.wrap(avcPps.withStartCode()))
            }
        }
        return try {
            decoder = MediaCodec.createDecoderByType(mime).also {
                it.configure(format, outputSurface, null, 0)
                it.start()
            }
            publish("Décodeur $codecName prêt • attente d’une image clé")
            true
        } catch (error: Exception) {
            stopDecoder()
            publish("Décodeur $codecName indisponible : ${error.message ?: error.javaClass.simpleName}")
            false
        }
    }

    private fun drainOutput(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (true) {
            when (val outputIndex = codec.dequeueOutputBuffer(info, 0)) {
                MediaCodec.INFO_TRY_AGAIN_LATER -> return
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val format = codec.outputFormat
                    fun integer(key: String, fallback: Int): Int =
                        if (format.containsKey(key)) format.getInteger(key) else fallback
                    val codedWidth = format.getInteger(MediaFormat.KEY_WIDTH)
                    val codedHeight = format.getInteger(MediaFormat.KEY_HEIGHT)
                    val width = integer("crop-right", codedWidth - 1) + 1 - integer("crop-left", 0)
                    val height = integer("crop-bottom", codedHeight - 1) + 1 - integer("crop-top", 0)
                    outputAspectRatio = videoDisplayAspectRatio(width, height,
                        integer("sar-width", 1), integer("sar-height", 1))
                    Log.i(LOG_TAG, "Format vidéo ${width}x$height ratio=$outputAspectRatio")
                    publish("Retour ${activeCodec ?: "vidéo"} ${width}×$height", width, height)
                }
                else -> if (outputIndex >= 0) {
                    val now = System.nanoTime()
                    val firstPts = firstOutputPtsUs ?: playbackClock.establishFromVideo(
                        videoPtsMicroseconds = info.presentationTimeUs,
                        nowNanoseconds = now,
                        startLeadNanoseconds = INITIAL_RENDER_DELAY_NS,
                    ).let {
                        firstOutputPtsUs = it.ptsMicroseconds
                        firstRenderTimeNs = it.hostTimeNanoseconds
                        it.ptsMicroseconds
                    }
                    var renderTimeNs = firstRenderTimeNs +
                        (info.presentationTimeUs - firstPts).coerceAtLeast(0L) * 1_000L
                    val audioMaster = playbackClock.hasAudioPresentation()
                    if (audioMaster) {
                        renderTimeNs = playbackClock.videoTargetHostTimeNanoseconds(info.presentationTimeUs)
                            ?: renderTimeNs
                    }
                    // If reception was interrupted without a TS reset, avoid
                    // trying to catch up an obsolete clock at full speed.
                    if (!audioMaster && renderTimeNs < now - MAX_RENDER_LATENESS_NS) {
                        firstOutputPtsUs = info.presentationTimeUs
                        firstRenderTimeNs = now + INITIAL_RENDER_DELAY_NS
                        renderTimeNs = firstRenderTimeNs
                    }
                    // Never independently move the video clock while audio is
                    // playing. Obsolete pictures are skipped without shifting sound.
                    if (audioMaster && renderTimeNs < now - MAX_RENDER_LATENESS_NS) {
                        codec.releaseOutputBuffer(outputIndex, false)
                        droppedAccessUnits++
                        continue
                    }
                    codec.releaseOutputBuffer(outputIndex, renderTimeNs)
                    decodedFrames++
                    if (decodedFrames == 1L || decodedFrames % 30L == 0L) {
                        Log.i(
                            LOG_TAG,
                            "reçues=$receivedAccessUnits soumises=$submittedAccessUnits " +
                                "rendues=$decodedFrames rejetées=$droppedAccessUnits " +
                                "file=${preroll.size} tâches=${pendingAccessUnits.get()} " +
                                "avance=${(renderTimeNs - now) / 1_000_000}ms " +
                                "pts=$lastInputPtsUs dts=$lastInputDtsUs",
                        )
                        publish("Retour ${activeCodec ?: "vidéo"} actif", frames = decodedFrames)
                    }
                } else return
            }
        }
    }

    private fun resetOnDecoderThread(status: String) {
        Log.w(LOG_TAG,"$status • file=${preroll.size} octets=${preroll.byteCount} reçues=$receivedAccessUnits soumises=$submittedAccessUnits rendues=$decodedFrames")
        stopDecoder()
        vps = null
        sps = null
        pps = null
        activeCodec = null
        waitingForKeyFrame = true
        decodedFrames = 0
        fallbackPtsUs = 0
        firstOutputPtsUs = null
        firstRenderTimeNs = 0L
        receivedAccessUnits = 0
        submittedAccessUnits = 0
        droppedAccessUnits = 0
        lastInputPtsUs = null
        lastInputDtsUs = null
        clearPreroll()
        decoderGeneration = streamGeneration.get()
        publish(status)
    }

    private fun clearPreroll() {
        handler.removeCallbacks(pumpRunnable)
        preroll.clear()
        prerollFirstPtsUs = null
        prerollStartedNs = 0L
        playbackStarted = false
        pumpScheduled = false
    }

    private fun stopDecoder() {
        receivedFrameRate.reset()
        decoder?.let { codec ->
            runCatching { codec.stop() }
            runCatching { codec.release() }
        }
        decoder = null
        outputWidth = null
        outputHeight = null
        outputAspectRatio = 16f / 9f
    }

    private fun publish(status: String, width: Int? = null, height: Int? = null, frames: Long = decodedFrames) {
        if (width != null) outputWidth = width
        if (height != null) outputHeight = height
        val state = LongmyndVideoState(status, activeCodec, outputWidth, outputHeight, frames, outputAspectRatio, receivedFrameRate.value)
        val generation = streamGeneration.get()
        mainHandler.post { if (!released && generation == streamGeneration.get() && decoderGeneration == generation) onState(state) }
    }

    private fun runSynchronized(action: () -> Unit) {
        if (Looper.myLooper() == thread.looper) {
            action()
            return
        }
        val latch = CountDownLatch(1)
        handler.post {
            try { action() } finally { latch.countDown() }
        }
        latch.await(1, TimeUnit.SECONDS)
    }

    companion object {
        private const val MAX_PENDING_ACCESS_UNITS = 120
        private const val MAX_SUBMISSIONS_PER_PUMP = 4
        private const val MAX_ACCESS_UNIT_SIZE = 4 * 1024 * 1024
        private const val DECODER_RETRY_DELAY_MS = 8L
        private const val MIN_PUMP_DELAY_MS = 4L
        private const val MAX_PUMP_DELAY_MS = 50L
        private const val DECODER_SUBMISSION_HORIZON_US = 400_000L
        private const val H264_DECODER_SUBMISSION_HORIZON_US = 1_000_000L
        private const val PLAYOUT_DELAY_US = 1_500_000L
        private const val PLAYOUT_DELAY_NS = 1_500_000_000L
        private const val INITIAL_RENDER_DELAY_NS = 50_000_000L
        private const val MAX_RENDER_LATENESS_NS = 250_000_000L
        private const val LOG_TAG = "AndroidDATV-RXVideo"

        internal fun annexBNalUnits(data: ByteArray): List<ByteArray> {
            val starts = mutableListOf<Pair<Int, Int>>()
            var index = 0
            while (index + 3 < data.size) {
                val length = when {
                    data[index] == 0.toByte() && data[index + 1] == 0.toByte() &&
                        data[index + 2] == 1.toByte() -> 3
                    index + 4 <= data.size && data[index] == 0.toByte() &&
                        data[index + 1] == 0.toByte() && data[index + 2] == 0.toByte() &&
                        data[index + 3] == 1.toByte() -> 4
                    else -> 0
                }
                if (length > 0) {
                    starts += index to length
                    index += length
                } else index++
            }
            return starts.mapIndexedNotNull { position, (start, prefix) ->
                val unitStart = start + prefix
                val unitEnd = starts.getOrNull(position + 1)?.first ?: data.size
                if (unitStart < unitEnd) data.copyOfRange(unitStart, unitEnd) else null
            }
        }

        /**
         * Some DATV H.264 encoders emit a non-IDR I picture (NAL type 1)
         * together with fresh SPS/PPS. iOS-DATV accepts it as a decoder entry
         * point; doing the same avoids waiting indefinitely for a type-5 IDR.
         */
        internal fun isH264IntraSlice(unit: ByteArray): Boolean {
            if (unit.size <= 1) return false
            val rbsp = ArrayList<Byte>(unit.size - 1)
            var zeroCount = 0
            for (index in 1 until unit.size) {
                val byte = unit[index]
                if (zeroCount >= 2 && byte == 0x03.toByte()) {
                    zeroCount = 0
                    continue
                }
                rbsp += byte
                zeroCount = if (byte == 0.toByte()) zeroCount + 1 else 0
            }
            val reader = H264BitReader(rbsp.toByteArray())
            if (reader.unsignedExpGolomb() == null) return false // first_mb_in_slice
            val sliceType = reader.unsignedExpGolomb() ?: return false
            return sliceType % 5 == 2 || sliceType % 5 == 4
        }

        private fun nalType(unit: ByteArray, codec: String): Int = when {
            unit.isEmpty() -> -1
            codec == "HEVC" -> (unit[0].toInt() ushr 1) and 0x3F
            else -> unit[0].toInt() and 0x1F
        }

        private fun ByteArray?.contentEquals(other: ByteArray?): Boolean = when {
            this == null || other == null -> this === other
            else -> java.util.Arrays.equals(this, other)
        }

        private fun ByteArray.withStartCode() = byteArrayOf(0, 0, 0, 1) + this

        private fun List<ByteArray>.joinWithStartCodes(): ByteArray {
            val output = ByteArrayOutputStream(sumOf { it.size + 4 })
            forEach { output.write(it.withStartCode()) }
            return output.toByteArray()
        }

        private class H264BitReader(private val bytes: ByteArray) {
            private var bitOffset = 0

            private fun readBit(): Int? {
                if (bitOffset >= bytes.size * 8) return null
                val value = (bytes[bitOffset / 8].toInt() ushr (7 - bitOffset % 8)) and 1
                bitOffset++
                return value
            }

            fun unsignedExpGolomb(): Int? {
                var leadingZeroes = 0
                while (true) {
                    val value = readBit() ?: return null
                    if (value == 1) break
                    leadingZeroes++
                    if (leadingZeroes >= 31) return null
                }
                var suffix = 0
                repeat(leadingZeroes) {
                    val value = readBit() ?: return null
                    suffix = (suffix shl 1) or value
                }
                return (1 shl leadingZeroes) - 1 + suffix
            }
        }
    }
}
