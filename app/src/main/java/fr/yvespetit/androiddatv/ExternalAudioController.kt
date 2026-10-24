package fr.yvespetit.androiddatv

import android.content.Context
import android.media.*
import android.net.Uri
import fr.yvespetit.androiddatv.streaming.EncodedAudioAccessUnit
import fr.yvespetit.androiddatv.streaming.MonoPcmResampler
import fr.yvespetit.androiddatv.streaming.PcmAacEncoder
import java.io.BufferedInputStream
import java.io.Closeable
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/** File soundtrack / Internet AAC -> mono PCM -> the same TS AAC encoder as the microphone. */
internal class ExternalAudioController(
    private val context: Context,
    private val uri: Uri?,
    private val radioUrl: String?,
    private val sampleRate: Int,
    private val bitrate: Int,
    private val codecName: String?,
    private val epoch: () -> Long,
    private val onStatus: (String) -> Unit,
    private val onAudio: (EncodedAudioAccessUnit) -> Unit,
) : Closeable {
    private val closed = AtomicBoolean(false)
    @Volatile var previewMuted = true
    @Volatile var emissionMuted = false
    @Volatile private var connection: HttpURLConnection? = null
    @Volatile private var input: BufferedInputStream? = null
    private var worker: Thread? = null
    fun start() { worker = Thread({
        while(!closed.get()) {
            runSource()
            if(radioUrl == null || closed.get()) break
            onStatus("Radio interrompue · reconnexion…")
            try { Thread.sleep(1500) } catch (_: InterruptedException) { break }
        }
    }, "datv-external-audio").apply { start() } }
    private fun runSource() {
        var source: AudioSamples? = null
        var decoder: MediaCodec? = null
        var encoder: PcmAacEncoder? = null
        var monitor: AudioTrack? = null
        try {
            onStatus(if (radioUrl != null) "Connexion radio…" else "Préparation de la bande son…")
            source = if (radioUrl != null) radioSamples(radioUrl) else fileSamples(checkNotNull(uri))
            if (closed.get()) return
            decoder = MediaCodec.createDecoderByType(checkNotNull(source.format.getString(MediaFormat.KEY_MIME)))
            decoder.configure(source.format, null, null, 0); decoder.start()
            encoder = PcmAacEncoder(sampleRate, bitrate, codecName, outputHandler = { if(!closed.get()) onAudio(it) }).apply { start() }
            var inputRate = source.format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = source.format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var resampler = MonoPcmResampler(inputRate, sampleRate, channels)
            val info = MediaCodec.BufferInfo()
            var samplesSent = 0L
            var loopOffsetUs = 0L
            val fileDurationUs = if(uri != null) MediaMetadataRetriever().let { metadata ->
                try { metadata.setDataSource(context,uri); (metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0) * 1000 }
                finally { metadata.release() }
            } else 0L
            var origin = 0L
            var announced = false
            var inputEos = false
            while (!closed.get()) {
                if (!inputEos) {
                    val index = decoder.dequeueInputBuffer(10_000)
                    if (index >= 0) {
                        val buffer = checkNotNull(decoder.getInputBuffer(index)).apply { clear() }
                        val sample = source.read(buffer)
                        inputEos = sample == null
                        decoder.queueInputBuffer(index, 0, sample?.size ?: 0, sample?.pts ?: 0,
                            if (inputEos) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                    }
                }
                when (val out = decoder.dequeueOutputBuffer(info, 10_000)) {
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val f = decoder.outputFormat
                        inputRate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE); channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        if (f.containsKey(MediaFormat.KEY_PCM_ENCODING)) check(f.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_16BIT) { "Format PCM radio non pris en charge" }
                        resampler = MonoPcmResampler(inputRate, sampleRate, channels)
                    }
                    else -> if (out >= 0) {
                        try {
                            if (info.size > 0) {
                                val bytes = ByteArray(info.size)
                                checkNotNull(decoder.getOutputBuffer(out)).duplicate().apply {
                                    position(info.offset); limit(info.offset + info.size); get(bytes)
                                }
                                val pcm = resampler.convert(bytes)
                                // Wait for the actual video start, not the time the picker was opened.
                                while (!closed.get() && origin == 0L) {
                                    val videoEpoch = epoch()
                                    if (videoEpoch != 0L) origin = if (radioUrl == null) videoEpoch else System.nanoTime()
                                    else Thread.sleep(10)
                                }
                                if (closed.get()) break
                                val pts = origin / 1000 + if(radioUrl != null) samplesSent * 1_000_000 / sampleRate else loopOffsetUs + info.presentationTimeUs
                                val ahead = pts - System.nanoTime() / 1000
                                if (ahead > 0) Thread.sleep(ahead / 1000, ((ahead % 1000) * 1000).toInt())
                                if (closed.get()) break
                                encoder.setMuted(emissionMuted); encoder.encode(pcm, pts)
                                if (!previewMuted && pcm.isNotEmpty()) {
                                    if (monitor == null) monitor = AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder()
                                        .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                                        .setAudioFormat(AudioFormat.Builder().setSampleRate(sampleRate).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                                        .setBufferSizeInBytes(maxOf(sampleRate / 2, AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)))
                                        .build().apply { play() }
                                    monitor.write(pcm, 0, pcm.size, AudioTrack.WRITE_NON_BLOCKING)
                                } else if (monitor != null) { monitor.pause(); monitor.flush(); monitor.release(); monitor = null }
                                samplesSent += pcm.size / 2
                                if (!announced) { announced = true; onStatus(if(radioUrl != null) "Radio active" else "Bande son active") }
                            }
                        } finally { decoder.releaseOutputBuffer(out, false) }
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                            check(radioUrl == null) { "Flux radio interrompu" }
                            loopOffsetUs += fileDurationUs.takeIf { it > 0 } ?: (samplesSent * 1_000_000 / sampleRate - loopOffsetUs)
                            source.rewind(); decoder.flush(); inputEos = false
                            resampler = MonoPcmResampler(inputRate,sampleRate,channels)
                        }
                    }
                }
            }
        } catch (error: Throwable) {
            if (!closed.get()) onStatus("Audio : ${error.message ?: error.javaClass.simpleName}")
        } finally {
            runCatching { monitor?.release() }; runCatching { encoder?.close() }
            runCatching { decoder?.stop() }; runCatching { decoder?.release() }; runCatching { source?.close() }
            runCatching { input?.close() }; connection?.disconnect()
        }
    }
    private data class Sample(val size: Int, val pts: Long)
    private interface AudioSamples : Closeable { val format: MediaFormat; fun read(buffer: ByteBuffer): Sample?; fun rewind() }
    private fun fileSamples(uri: Uri): AudioSamples {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, uri, null)
            val index = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: error("Ce fichier ne contient pas de bande son")
            extractor.selectTrack(index)
            return object : AudioSamples {
                override val format = extractor.getTrackFormat(index)
                override fun read(buffer: ByteBuffer): Sample? {
                    val size = extractor.readSampleData(buffer, 0)
                    if (size < 0) return null
                    val sample = Sample(size, extractor.sampleTime)
                    extractor.advance(); return sample
                }
                override fun rewind() { extractor.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC) }
                override fun close() = extractor.release()
            }
        } catch (error: Throwable) { extractor.release(); throw error }
    }
    private fun radioSamples(url: String): AudioSamples {
        val http = URL(url).openConnection() as HttpURLConnection
        connection = http
        http.connectTimeout = 8000; http.readTimeout = 8000
        http.setRequestProperty("Icy-MetaData", "0")
        http.connect(); check(http.responseCode in 200..299) { "Radio HTTP ${http.responseCode}" }
        val stream = BufferedInputStream(http.inputStream); input = stream
        fun frame(): ByteArray {
            var a = stream.read()
            while (!closed.get()) {
                check(a >= 0) { "Radio déconnectée" }
                val b = stream.read()
                if (a == 0xff && b and 0xf6 == 0xf0) {
                    val header = ByteArray(7); header[0] = a.toByte(); header[1] = b.toByte()
                    stream.readNBytesCompat(header, 2, 5)
                    val length = ((header[3].toInt() and 3) shl 11) or ((header[4].toInt() and 255) shl 3) or ((header[5].toInt() and 0xe0) shr 5)
                    check(length in 7..8191) { "Trame AAC radio invalide" }
                    return ByteArray(length).also { header.copyInto(it); stream.readNBytesCompat(it, 7, length - 7) }
                }
                a = b
            }
            error("Radio arrêtée")
        }
        val first = frame()
        val frequencyIndex = (first[2].toInt() shr 2) and 15
        val rates = intArrayOf(96000,88200,64000,48000,44100,32000,24000,22050,16000,12000,11025,8000,7350)
        check(frequencyIndex in rates.indices)
        val profile = ((first[2].toInt() shr 6) and 3) + 1
        val channels = ((first[2].toInt() and 1) shl 2) or ((first[3].toInt() shr 6) and 3)
        val format = MediaFormat.createAudioFormat("audio/mp4a-latm", rates[frequencyIndex], channels).apply {
            setByteBuffer("csd-0", ByteBuffer.wrap(byteArrayOf(((profile shl 3) or (frequencyIndex shr 1)).toByte(),
                (((frequencyIndex and 1) shl 7) or (channels shl 3)).toByte())))
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 8192)
        }
        return object : AudioSamples {
            override val format = format
            var pending: ByteArray? = first
            var samples = 0L
            override fun read(buffer: ByteBuffer): Sample {
                val bytes = pending?.also { pending = null } ?: frame()
                val headerSize = if(bytes[1].toInt() and 1 == 1) 7 else 9
                buffer.put(bytes, headerSize, bytes.size - headerSize)
                return Sample(bytes.size - headerSize, samples * 1_000_000 / rates[frequencyIndex]).also { samples += 1024 }
            }
            override fun rewind() = Unit
            override fun close() { stream.close(); http.disconnect() }
        }
    }
    private fun BufferedInputStream.readNBytesCompat(bytes: ByteArray, offset: Int, size: Int) {
        var read = 0
        while (read < size && !closed.get()) { val count = read(bytes, offset + read, size - read); check(count > 0) { "Radio déconnectée" }; read += count }
        check(read == size) { "Radio arrêtée" }
    }
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        worker?.interrupt()
        connection?.disconnect()
    }
}
