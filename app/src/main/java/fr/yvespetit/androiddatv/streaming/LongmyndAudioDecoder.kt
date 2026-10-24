package fr.yvespetit.androiddatv.streaming

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.AudioTimestamp
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import javazoom.jl.decoder.Bitstream
import javazoom.jl.decoder.Decoder
import javazoom.jl.decoder.SampleBuffer
import java.io.BufferedInputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.ByteBuffer
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.ConcurrentLinkedQueue

data class LongmyndAudioState(
    val status: String = "En attente d’une piste audio",
    val codec: String? = null,
    val sampleRate: Int? = null,
    val channelCount: Int? = null,
    val decodedFrames: Long = 0,
    val muted: Boolean = true,
)

/** Decodes the AAC or MPEG audio elementary stream carried by Longmynd's TS. */
class LongmyndAudioDecoder(
    private val playbackClock: ReturnPlaybackClock,
    private val onState: (LongmyndAudioState) -> Unit,
) {
    private val thread = HandlerThread("Longmynd-audio-decode").apply { start() }
    private val handler = Handler(thread.looper)
    // PCM writes can block. Start and clock polling must not wait behind them.
    private val syncThread = HandlerThread("Longmynd-audio-clock").apply { start() }
    private val syncHandler = Handler(syncThread.looper)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingFrames = AtomicInteger()
    private val streamGeneration = AtomicInteger()
    @Volatile private var decoderGeneration = 0

    private var decoder: MediaCodec? = null
    @Volatile private var audioTrack: AudioTrack? = null
    private val softwarePts = ConcurrentLinkedQueue<Long>()
    private var softwareInput: PipedInputStream? = null
    private var softwareOutput: PipedOutputStream? = null
    private var softwareThread: Thread? = null
    @Volatile private var softwareDecoderActive = false
    @Volatile private var softwareGeneration = 0
    private var activeCodec: String? = null
    private var inputSampleRate: Int? = null
    private var inputChannelCount: Int? = null
    private var outputSampleRate: Int? = null
    private var outputChannelCount: Int? = null
    private var decodedFrames = 0L
    private var fallbackPtsUs = 0L
    private val preroll = ArrayDeque<ReceivedAudioAccessUnit>()
    private var prerollFirstPtsUs: Long? = null
    private var prerollStartedNs = 0L
    private var playbackStarted = false
    private var pumpScheduled = false
    private val pumpRunnable = Runnable {
        pumpScheduled = false
        pumpDecodeQueue()
    }
    @Volatile private var audioTrackStarted = false
    private var bufferedPcmBytes = 0L
    private var pcmBytesPerSecond = 0L
    private var pcmBytesPerFrame = 2
    private var lastClockLogNs = 0L
    @Volatile private var playbackFirstPtsUs: Long? = null
    @Volatile private var audioStartScheduled = false
    @Volatile private var muted = true
    @Volatile private var released = false

    fun consume(accessUnit: ReceivedAudioAccessUnit) {
        val generation = streamGeneration.get()
        if (released || pendingFrames.incrementAndGet() > MAX_PENDING_FRAMES) {
            pendingFrames.decrementAndGet()
            return
        }
        handler.post {
            try {
                if (generation == streamGeneration.get()) consumeOnDecoderThread(accessUnit)
            } finally {
                pendingFrames.decrementAndGet()
            }
        }
    }

    fun setMuted(value: Boolean) {
        muted = value
        if (released) return
        handler.post {
            audioTrack?.setVolume(if (value) 0f else 1f)
            publish(if (value) "Retour audio muet" else "Retour audio actif")
        }
    }

    fun reset() {
        if (released) return
        streamGeneration.incrementAndGet()
        handler.post { resetOnDecoderThread("Flux audio changé") }
    }

    fun release() {
        if (released) return
        released = true
        runSynchronized { stopDecoderAndTrack() }
        thread.quitSafely()
        syncThread.quitSafely()
    }

    private fun consumeOnDecoderThread(accessUnit: ReceivedAudioAccessUnit) {
        if (activeCodec != accessUnit.codec || inputSampleRate != accessUnit.sampleRate ||
            inputChannelCount != accessUnit.channelCount
        ) {
            stopDecoderAndTrack()
            activeCodec = accessUnit.codec
            inputSampleRate = accessUnit.sampleRate
            inputChannelCount = accessUnit.channelCount
            decodedFrames = 0
            fallbackPtsUs = 0
            clearPreroll()
        }
        if (!playbackStarted) {
            if (preroll.isEmpty()) {
                prerollFirstPtsUs = accessUnit.ptsMicroseconds
                playbackClock.noteAudioPts(accessUnit.ptsMicroseconds)
                prerollStartedNs = System.nanoTime()
                publish("${accessUnit.codec} reçu • mise en mémoire 1,5 s")
            }
            if (preroll.size >= MAX_PREROLL_FRAMES) preroll.removeFirst()
            preroll.addLast(accessUnit)
            val ptsBufferedUs = accessUnit.ptsMicroseconds?.let { latest ->
                prerollFirstPtsUs?.let { first -> latest - first }
            } ?: 0L
            val wallBufferedNs = System.nanoTime() - prerollStartedNs
            if (ptsBufferedUs < PLAYOUT_DELAY_US && wallBufferedNs < PLAYOUT_DELAY_NS) return
            if (decoder == null && !softwareDecoderActive && !configureDecoder(preroll.first())) return
            playbackStarted = true
            pumpDecodeQueue()
            return
        }
        if (preroll.size >= MAX_PREROLL_FRAMES) preroll.removeFirst()
        preroll.addLast(accessUnit)
        pumpDecodeQueue()
    }

    private fun pumpDecodeQueue() {
        if (!playbackStarted || decoderGeneration != streamGeneration.get() ||
            (decoder == null && !softwareDecoderActive)) return
        var submitted = 0
        while (preroll.isNotEmpty() && submitted < MAX_SUBMISSIONS_PER_PUMP) {
            if (!queueForDecode(preroll.first())) {
                schedulePump()
                return
            }
            preroll.removeFirst()
            submitted++
        }
        if (preroll.isNotEmpty()) schedulePump()
    }

    private fun schedulePump() {
        if (!playbackStarted || pumpScheduled) return
        pumpScheduled = true
        handler.postDelayed(pumpRunnable, DECODER_RETRY_DELAY_MS)
    }

    private fun queueForDecode(accessUnit: ReceivedAudioAccessUnit): Boolean {
        if (softwareDecoderActive) {
            return try {
                softwarePts.add(accessUnit.ptsMicroseconds ?: fallbackPtsUs)
                fallbackPtsUs = (accessUnit.ptsMicroseconds ?: fallbackPtsUs) +
                    (if (accessUnit.codec == "MP1") 384_000_000L else 1_152_000_000L) / accessUnit.sampleRate
                softwareOutput?.write(accessUnit.data) ?: return false
                decodedFrames++
                if (decodedFrames == 1L || decodedFrames % 50L == 0L) {
                    publish(if (muted) "Retour ${accessUnit.codec} décodé • muet" else "Retour ${accessUnit.codec} actif")
                }
                true
            } catch (error: Exception) {
                resetOnDecoderThread("Erreur audio ${accessUnit.codec} : ${error.message ?: error.javaClass.simpleName}")
                false
            }
        }
        val codec = decoder ?: return false
        try {
            drainOutput(codec)
            // Do not drop a compressed audio frame just because MediaCodec is
            // busy for a few milliseconds.  One missing AAC frame is plainly
            // audible at these low DATV bitrates.
            val inputIndex = codec.dequeueInputBuffer(0)
            if (inputIndex < 0) return false
            val input = codec.getInputBuffer(inputIndex) ?: return false
            val payload = if (accessUnit.codec == "AAC") stripAdtsHeader(accessUnit.data) else accessUnit.data
            if (payload.isEmpty() || payload.size > input.capacity()) return false
            input.clear()
            input.put(payload)
            val pts = accessUnit.ptsMicroseconds ?: fallbackPtsUs.also {
                fallbackPtsUs += if (accessUnit.codec == "AAC") 1_024_000_000L / accessUnit.sampleRate else 24_000L
            }
            codec.queueInputBuffer(inputIndex, 0, payload.size, pts, 0)
            drainOutput(codec)
            return true
        } catch (error: Exception) {
            resetOnDecoderThread("Erreur audio ${accessUnit.codec} : ${error.message ?: error.javaClass.simpleName}")
            return false
        }
    }

    private fun configureDecoder(accessUnit: ReceivedAudioAccessUnit): Boolean {
        if (accessUnit.codec == "MP1" || accessUnit.codec == "MP2") {
            return configureSoftwareMpegDecoder(accessUnit)
        }
        val mime = when (accessUnit.codec) {
            "AAC" -> MediaFormat.MIMETYPE_AUDIO_AAC
            else -> MediaFormat.MIMETYPE_AUDIO_MPEG
        }
        val format = MediaFormat.createAudioFormat(mime, accessUnit.sampleRate, accessUnit.channelCount).apply {
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MAX_INPUT_SIZE)
            if (accessUnit.codec == "AAC") {
                setInteger(MediaFormat.KEY_AAC_PROFILE, AAC_PROFILE_LC)
                setByteBuffer("csd-0", ByteBuffer.wrap(aacAudioSpecificConfig(accessUnit.sampleRate, accessUnit.channelCount)))
            }
        }
        return try {
            decoder = MediaCodec.createDecoderByType(mime).also {
                it.configure(format, null, null, 0)
                it.start()
            }
            publish("${accessUnit.codec} ${accessUnit.sampleRate / 1_000.0} kHz détecté")
            true
        } catch (error: Exception) {
            stopDecoderAndTrack()
            publish("Décodeur ${accessUnit.codec} indisponible : ${error.message ?: error.javaClass.simpleName}")
            false
        }
    }

    private fun configureSoftwareMpegDecoder(accessUnit: ReceivedAudioAccessUnit): Boolean {
        return try {
            val input = PipedInputStream(SOFTWARE_PIPE_BYTES)
            val output = PipedOutputStream(input)
            softwareInput = input
            softwareOutput = output
            softwareDecoderActive = true
            val generation = ++softwareGeneration
            softwareThread = Thread({
                try {
                    val bitstream = Bitstream(BufferedInputStream(input, SOFTWARE_INPUT_BUFFER_BYTES))
                    val mpegDecoder = Decoder()
                    var track: AudioTrack? = null
                    while (!released && softwareDecoderActive && generation == softwareGeneration) {
                        val header = bitstream.readFrame() ?: break
                        try {
                            val samples = mpegDecoder.decodeFrame(header, bitstream) as SampleBuffer
                            val pcmPts = softwarePts.poll()
                            if (track == null) {
                                val sampleRate = samples.sampleFrequency
                                val channels = samples.channelCount
                                track = createAudioTrack(sampleRate, channels, AudioFormat.ENCODING_PCM_16BIT)
                                    ?: throw IllegalStateException("sortie PCM indisponible")
                                audioTrack = track
                                outputSampleRate = sampleRate
                                outputChannelCount = channels
                                pcmBytesPerSecond = sampleRate.toLong() * channels * 2L
                                pcmBytesPerFrame = channels * 2
                                audioTrackStarted = false
                                bufferedPcmBytes = 0L
                                track.setVolume(if (muted) 0f else 1f)
                                publish(if (muted) "Retour ${accessUnit.codec} prêt • muet" else "Retour ${accessUnit.codec} prêt")
                            }
                            if (generation != softwareGeneration) break
                            if (playbackFirstPtsUs == null) playbackFirstPtsUs = pcmPts
                            pcmPts?.let {
                                playbackClock.noteAudioPcm(it, bufferedPcmBytes / pcmBytesPerFrame, track.sampleRate)
                            }
                            var offset = 0
                            val count = samples.bufferLength
                            while (offset < count && softwareDecoderActive && generation == softwareGeneration) {
                                val written = track.write(
                                    samples.buffer,
                                    offset,
                                    count - offset,
                                    AudioTrack.WRITE_BLOCKING,
                                )
                                if (written <= 0) break
                                offset += written
                                bufferedPcmBytes += written * 2L
                            }
                            if (!audioTrackStarted && bufferedPcmBytes >=
                                pcmBytesPerSecond * AUDIO_TRACK_START_BUFFER_US / 1_000_000L
                            ) {
                                scheduleAudioStart(track, accessUnit.codec)
                            }
                        } finally {
                            bitstream.closeFrame()
                        }
                    }
                    bitstream.close()
                } catch (error: Throwable) {
                    if (!released && softwareDecoderActive && generation == softwareGeneration) {
                        Log.e(LOG_TAG, "Software ${accessUnit.codec} decoder failed", error)
                        publish("Erreur audio ${accessUnit.codec} : ${error.message ?: error.javaClass.simpleName}")
                    }
                }
            }, "Longmynd-${accessUnit.codec.lowercase()}-decode").apply {
                isDaemon = true
                start()
            }
            publish("${accessUnit.codec} ${accessUnit.sampleRate / 1_000.0} kHz • décodage logiciel")
            true
        } catch (error: Exception) {
            stopSoftwareDecoder()
            publish("Décodeur ${accessUnit.codec} indisponible : ${error.message ?: error.javaClass.simpleName}")
            false
        }
    }

    private fun drainOutput(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (true) {
            when (val outputIndex = codec.dequeueOutputBuffer(info, 0)) {
                MediaCodec.INFO_TRY_AGAIN_LATER -> return
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> configureAudioTrack(codec.outputFormat)
                else -> if (outputIndex >= 0) {
                    val output = codec.getOutputBuffer(outputIndex)
                    if (output != null && info.size > 0) {
                        output.position(info.offset)
                        output.limit(info.offset + info.size)
                        val track = audioTrack
                        if (track != null) {
                            if (playbackFirstPtsUs == null) playbackFirstPtsUs = info.presentationTimeUs
                            playbackClock.noteAudioPcm(info.presentationTimeUs,
                                bufferedPcmBytes / pcmBytesPerFrame, track.sampleRate)
                            // WRITE_NON_BLOCKING may accept only part of the
                            // PCM buffer.  Looping in blocking mode preserves
                            // every sample and naturally paces the decode queue.
                            while (output.hasRemaining()) {
                                val written = track.write(output, output.remaining(), AudioTrack.WRITE_BLOCKING)
                                if (written <= 0) break
                                bufferedPcmBytes += written
                            }
                            if (!audioTrackStarted && bufferedPcmBytes >=
                                pcmBytesPerSecond * AUDIO_TRACK_START_BUFFER_US / 1_000_000L
                            ) {
                                scheduleAudioStart(track, activeCodec ?: "audio")
                            }
                        }
                        decodedFrames++
                        if (decodedFrames == 1L || decodedFrames % 50L == 0L) {
                            publish(if (muted) "Retour audio décodé • muet" else "Retour audio actif")
                        }
                    }
                    codec.releaseOutputBuffer(outputIndex, false)
                } else return
            }
        }
    }

    private fun configureAudioTrack(format: MediaFormat) {
        stopAudioTrack()
        val sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        val encoding = if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
            format.getInteger(MediaFormat.KEY_PCM_ENCODING)
        } else AudioFormat.ENCODING_PCM_16BIT
        audioTrack = createAudioTrack(sampleRate, channels, encoding)
        if (audioTrack == null) {
            publish("Format audio de sortie non pris en charge")
            return
        }
        val bytesPerSample = when (encoding) {
            AudioFormat.ENCODING_PCM_FLOAT -> 4
            AudioFormat.ENCODING_PCM_8BIT -> 1
            else -> 2
        }
        pcmBytesPerSecond = sampleRate.toLong() * channels * bytesPerSample
        pcmBytesPerFrame = channels * bytesPerSample
        audioTrack?.setVolume(if (muted) 0f else 1f)
        audioTrackStarted = false
        bufferedPcmBytes = 0L
        outputSampleRate = sampleRate
        outputChannelCount = channels
        publish(if (muted) "Retour audio prêt • muet" else "Retour audio actif")
    }

    private fun createAudioTrack(sampleRate: Int, channels: Int, encoding: Int): AudioTrack? {
        val channelMask = if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val minimum = AudioTrack.getMinBufferSize(sampleRate, channelMask, encoding)
        if (minimum <= 0) return null
        val bytesPerSample = when (encoding) {
            AudioFormat.ENCODING_PCM_FLOAT -> 4
            AudioFormat.ENCODING_PCM_8BIT -> 1
            else -> 2
        }
        val bytesPerSecond = sampleRate.toLong() * channels * bytesPerSample
        val playoutBufferBytes = (bytesPerSecond * 2L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        return AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(encoding)
                    .setSampleRate(sampleRate)
                    .setChannelMask(channelMask)
                    .build(),
            )
            .setBufferSizeInBytes(maxOf(minimum * 2, playoutBufferBytes))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
    }

    private fun scheduleAudioStart(track: AudioTrack, codecName: String) {
        if (audioTrackStarted || audioStartScheduled || audioTrack !== track) return
        val targetNs = playbackClock.targetHostTimeNanoseconds(playbackFirstPtsUs)
        if (targetNs == null) {
            audioStartScheduled = true
            syncHandler.postDelayed({
                audioStartScheduled = false
                scheduleAudioStart(track, codecName)
            }, CLOCK_RETRY_DELAY_MS)
            return
        }
        audioStartScheduled = true
        val delayMs = ((targetNs - System.nanoTime()) / 1_000_000L).coerceAtLeast(0L)
        syncHandler.postDelayed({
            audioStartScheduled = false
            if (!released && audioTrack === track && !audioTrackStarted) {
                track.play()
                audioTrackStarted = true
                Log.i(LOG_TAG, "Audio démarré pts=$playbackFirstPtsUs retard=${(System.nanoTime() - targetNs) / 1_000_000}ms")
                pollAudioPresentation(track)
                publish(if (muted) "Retour $codecName décodé • muet" else "Retour $codecName actif")
            }
        }, delayMs)
    }

    private fun pollAudioPresentation(track: AudioTrack) {
        if (released || audioTrack !== track || !audioTrackStarted) return
        val timestamp = AudioTimestamp()
        val firstPts = playbackFirstPtsUs
        val valid = runCatching { track.getTimestamp(timestamp) }.getOrDefault(false) &&
            timestamp.framePosition > 0 && firstPts != null
        if (valid) {
            playbackClock.updateAudioPresentation(firstPts, timestamp.framePosition,
                track.sampleRate, timestamp.nanoTime)
            val now = System.nanoTime()
            if (now - lastClockLogNs >= 10_000_000_000L) {
                lastClockLogNs = now
                Log.i(LOG_TAG, "Horloge audio frames=${timestamp.framePosition} pts=$firstPts taux=${track.sampleRate}")
            }
        }
        // Follow timestamp discontinuities as queued PCM reaches the speaker.
        syncHandler.postDelayed({ pollAudioPresentation(track) }, 100L)
    }

    private fun resetOnDecoderThread(status: String) {
        stopDecoderAndTrack()
        activeCodec = null
        inputSampleRate = null
        inputChannelCount = null
        outputSampleRate = null
        outputChannelCount = null
        decodedFrames = 0
        fallbackPtsUs = 0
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
        audioTrackStarted = false
        audioStartScheduled = false
        playbackFirstPtsUs = null
        bufferedPcmBytes = 0L
        pcmBytesPerSecond = 0L
    }

    private fun stopDecoderAndTrack() {
        decoder?.let { codec ->
            runCatching { codec.stop() }
            runCatching { codec.release() }
        }
        decoder = null
        stopSoftwareDecoder()
        stopAudioTrack()
    }

    private fun stopSoftwareDecoder() {
        softwareDecoderActive = false
        softwareGeneration++
        runCatching { softwareOutput?.close() }
        runCatching { softwareInput?.close() }
        softwareOutput = null
        softwareInput = null
        softwareThread?.interrupt()
        softwareThread = null
        softwarePts.clear()
    }

    private fun stopAudioTrack() {
        syncHandler.removeCallbacksAndMessages(null)
        playbackClock.clearAudioPresentation()
        audioTrack?.let { track ->
            runCatching { track.pause() }
            runCatching { track.flush() }
            runCatching { track.release() }
        }
        audioTrack = null
    }

    private fun publish(status: String) {
        val state = LongmyndAudioState(
            status = status,
            codec = activeCodec,
            sampleRate = outputSampleRate ?: inputSampleRate,
            channelCount = outputChannelCount ?: inputChannelCount,
            decodedFrames = decodedFrames,
            muted = muted,
        )
        val generation = streamGeneration.get()
        mainHandler.post {
            if (!released && generation == streamGeneration.get() && decoderGeneration == generation) onState(state)
        }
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
        private const val MAX_PENDING_FRAMES = 160
        private const val MAX_PREROLL_FRAMES = 180
        private const val MAX_INPUT_SIZE = 256 * 1024
        private const val MAX_SUBMISSIONS_PER_PUMP = 4
        private const val DECODER_RETRY_DELAY_MS = 8L
        private const val CLOCK_RETRY_DELAY_MS = 10L
        private const val SOFTWARE_PIPE_BYTES = 512 * 1024
        private const val SOFTWARE_INPUT_BUFFER_BYTES = 64 * 1024
        private const val PLAYOUT_DELAY_US = 1_500_000L
        private const val PLAYOUT_DELAY_NS = 1_500_000_000L
        // The compressed queue already contains 1.5 s when decoding starts.
        // Only keep a short PCM cushion here, otherwise audio starts 1.5 s
        // later than the video despite sharing the same TS clock.
        private const val AUDIO_TRACK_START_BUFFER_US = 100_000L
        private const val AAC_PROFILE_LC = 2
        private const val LOG_TAG = "AndroidDATV-RXAudio"
        private val AAC_SAMPLE_RATES = intArrayOf(
            96_000, 88_200, 64_000, 48_000, 44_100, 32_000, 24_000,
            22_050, 16_000, 12_000, 11_025, 8_000, 7_350,
        )

        internal fun stripAdtsHeader(frame: ByteArray): ByteArray {
            if (frame.size < 7) return byteArrayOf()
            val hasCrc = frame[1].toInt() and 1 == 0
            val headerLength = if (hasCrc) 9 else 7
            return if (frame.size > headerLength) frame.copyOfRange(headerLength, frame.size) else byteArrayOf()
        }

        internal fun aacAudioSpecificConfig(sampleRate: Int, channels: Int): ByteArray {
            val frequencyIndex = AAC_SAMPLE_RATES.indexOf(sampleRate).takeIf { it >= 0 } ?: 6
            val audioObjectType = AAC_PROFILE_LC
            return byteArrayOf(
                ((audioObjectType shl 3) or (frequencyIndex shr 1)).toByte(),
                (((frequencyIndex and 1) shl 7) or ((channels.coerceIn(1, 7)) shl 3)).toByte(),
            )
        }
    }
}
