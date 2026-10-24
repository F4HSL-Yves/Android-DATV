package fr.yvespetit.androiddatv

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.AudioAttributes
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.Process
import androidx.core.content.ContextCompat
import fr.yvespetit.androiddatv.streaming.EncodedAudioAccessUnit
import fr.yvespetit.androiddatv.streaming.PcmAacEncoder
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max

data class MicrophoneEncodingState(
    val running: Boolean = false,
    val status: String = "Microphone arrêté",
    val encodedFrames: Long = 0,
    val encodedBytes: Long = 0,
    val elapsedMilliseconds: Long = 0,
) {
    val measuredBitrateKbps: Double
        get() = if (elapsedMilliseconds > 0) encodedBytes * 8.0 / elapsedMilliseconds else 0.0
}

/** Captures mono PCM16 from the microphone and encodes it as timed AAC-LC/ADTS. */
class MicrophoneAacController(
    private val context: Context,
    private val stateHandler: (MicrophoneEncodingState) -> Unit,
    private val accessUnitHandler: (EncodedAudioAccessUnit) -> Unit,
) : Closeable {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val running = AtomicBoolean(false)
    private val encodedFrames = AtomicLong(0)
    private val encodedBytes = AtomicLong(0)
    private val resourceLock = Any()

    private var recorder: AudioRecord? = null
    private var encoder: PcmAacEncoder? = null
    private var captureThread: Thread? = null
    private var startedAtMilliseconds = 0L
    @Volatile private var latestStatus = "Microphone arrêté"
    @Volatile private var activeDescription = "Microphone actif"
    @Volatile private var previewMuted = true

    fun setPreviewMuted(muted: Boolean) { previewMuted = muted }

    @Suppress("MissingPermission")
    fun start(sampleRate: Int, bitrate: Int, codecName: String? = null) {
        check(running.compareAndSet(false, true)) { "Le microphone est déjà actif." }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            running.set(false)
            publish("Autorisation microphone requise", running = false)
            return
        }

        encodedFrames.set(0)
        encodedBytes.set(0)
        startedAtMilliseconds = android.os.SystemClock.elapsedRealtime()
        publish("Préparation du microphone et de l’encodeur AAC…")

        try {
            val minimumBuffer = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            check(minimumBuffer > 0) { "Le microphone refuse $sampleRate Hz mono PCM16." }
            val readBufferSize = max(
                minimumBuffer,
                PcmAacEncoder.SAMPLES_PER_ACCESS_UNIT * BYTES_PER_SAMPLE * 2,
            ).let { it + (it and 1) }
            val newRecorder = AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.CAMCORDER)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build()
                )
                .setBufferSizeInBytes(readBufferSize * 2)
                .build()
            check(newRecorder.state == AudioRecord.STATE_INITIALIZED) {
                "Impossible d’initialiser le microphone à $sampleRate Hz."
            }
            synchronized(resourceLock) { recorder = newRecorder }

            val newEncoder = PcmAacEncoder(
                sampleRate = sampleRate,
                bitrate = bitrate,
                codecName = codecName,
                statusHandler = { message ->
                    if (running.get()) publish(message)
                },
                outputHandler = { accessUnit ->
                    if (running.get()) {
                        encodedFrames.incrementAndGet()
                        encodedBytes.addAndGet(accessUnit.adts.size.toLong())
                        accessUnitHandler(accessUnit)
                        if (encodedFrames.get() % STATUS_FRAME_INTERVAL == 0L) publish(latestStatus)
                    }
                },
            )
            synchronized(resourceLock) { encoder = newEncoder }
            newEncoder.start()
            newRecorder.startRecording()
            check(newRecorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                "Le microphone ne s’est pas mis en enregistrement."
            }
            captureThread = Thread(
                { capture(newRecorder, newEncoder, readBufferSize, sampleRate, bitrate) },
                "datv-microphone",
            ).apply { start() }
        } catch (error: Throwable) {
            publish("Microphone/AAC : ${errorMessage(error)}")
            stop()
        }
    }

    fun setMuted(muted: Boolean) {
        synchronized(resourceLock) { encoder }?.setMuted(muted)
        if (running.get()) publish(if (muted) "Microphone muet — AAC actif" else activeDescription)
    }

    private fun capture(
        activeRecorder: AudioRecord,
        activeEncoder: PcmAacEncoder,
        bufferSize: Int,
        sampleRate: Int,
        bitrate: Int,
    ) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        val buffer = ByteArray(bufferSize)
        val timeOriginMicroseconds = System.nanoTime() / 1_000L
        var capturedSamples = 0L
        activeDescription = "Microphone actif : AAC $sampleRate Hz mono • ${bitrate / 1_000} kbit/s"
        publish(activeDescription)
        var previewTrack: AudioTrack? = null
        try {
            while (running.get()) {
                val count = activeRecorder.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)
                when {
                    count > 0 -> {
                        val completeByteCount = count - (count % BYTES_PER_SAMPLE)
                        if (completeByteCount > 0) {
                            // Monitoring is independent of emission mute. Never
                            // block microphone capture for a local speaker buffer.
                            if (!previewMuted) {
                                if(previewTrack == null) previewTrack = runCatching {
                                    val minimum=AudioTrack.getMinBufferSize(sampleRate,AudioFormat.CHANNEL_OUT_MONO,AudioFormat.ENCODING_PCM_16BIT)
                                    check(minimum>0)
                                    AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder()
                                        .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                                        .setAudioFormat(AudioFormat.Builder().setSampleRate(sampleRate)
                                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                                        .setBufferSizeInBytes(max(minimum*2,bufferSize*2)).build().also { it.play() }
                                }.getOrNull()
                                runCatching { previewTrack?.write(buffer,0,completeByteCount,AudioTrack.WRITE_NON_BLOCKING) }
                            } else if(previewTrack != null) {
                                runCatching { previewTrack.pause(); previewTrack.flush(); previewTrack.release() }; previewTrack=null
                            }
                            val ptsMicroseconds = timeOriginMicroseconds +
                                capturedSamples * 1_000_000L / sampleRate
                            activeEncoder.encode(buffer.copyOf(completeByteCount), ptsMicroseconds)
                            capturedSamples += completeByteCount / BYTES_PER_SAMPLE
                        }
                    }
                    count == AudioRecord.ERROR_DEAD_OBJECT -> error("Le microphone a été déconnecté.")
                    count == AudioRecord.ERROR_INVALID_OPERATION -> error("Lecture microphone invalide.")
                    count == AudioRecord.ERROR_BAD_VALUE -> error("Tampon microphone invalide.")
                }
            }
        } catch (error: Throwable) {
            if (running.getAndSet(false)) {
                publish("Microphone/AAC : ${errorMessage(error)}", running = false)
                Thread({ stop() }, "datv-microphone-cleanup").start()
            }
        } finally {
            runCatching { previewTrack?.pause(); previewTrack?.flush(); previewTrack?.release() }
        }
    }

    override fun close() = stop()

    fun stop() {
        if (!running.getAndSet(false) && recorder == null && encoder == null) return
        val resources = synchronized(resourceLock) {
            Resources(
                recorder = recorder.also { recorder = null },
                encoder = encoder.also { encoder = null },
                thread = captureThread.also { captureThread = null },
            )
        }
        runCatching { resources.recorder?.stop() }
        runCatching { resources.thread?.join(STOP_TIMEOUT_MILLISECONDS) }
        runCatching { resources.encoder?.close() }
        resources.recorder?.release()
        publish("Microphone arrêté", running = false)
    }

    private fun publish(message: String, running: Boolean = this.running.get()) {
        latestStatus = message
        val state = MicrophoneEncodingState(
            running = running,
            status = message,
            encodedFrames = encodedFrames.get(),
            encodedBytes = encodedBytes.get(),
            elapsedMilliseconds = if (startedAtMilliseconds == 0L) 0L else {
                android.os.SystemClock.elapsedRealtime() - startedAtMilliseconds
            },
        )
        mainHandler.post { stateHandler(state) }
    }

    private fun errorMessage(error: Throwable): String =
        if (error is android.media.MediaCodec.CodecException) error.diagnosticInfo
        else error.message ?: error.javaClass.simpleName

    private data class Resources(
        val recorder: AudioRecord?,
        val encoder: PcmAacEncoder?,
        val thread: Thread?,
    )

    private companion object {
        const val BYTES_PER_SAMPLE = 2
        const val STATUS_FRAME_INTERVAL = 12L
        const val STOP_TIMEOUT_MILLISECONDS = 2_000L
    }
}
