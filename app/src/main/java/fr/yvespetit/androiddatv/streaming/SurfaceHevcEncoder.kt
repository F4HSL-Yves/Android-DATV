package fr.yvespetit.androiddatv.streaming

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Bundle
import android.os.Build
import android.util.Log
import android.view.Surface
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/** Hardware-oriented HEVC encoder whose input Surface can be fed by Camera2 or OpenGL. */
class SurfaceHevcEncoder(
    private val width: Int,
    private val height: Int,
    private val frameRate: Int,
    private val bitrate: Int,
    private val codecName: String? = null,
    private val keyFrameIntervalSeconds: Int = 2,
    private val statusHandler: (String) -> Unit = {},
    private val outputHandler: (EncodedVideoAccessUnit) -> Unit,
    private val requestedLatencyFrames: Int? = null,
) : Closeable {
    init {
        require(width > 0 && height > 0)
        require(frameRate > 0)
        require(bitrate > 0)
        require(keyFrameIntervalSeconds >= 0)
    }

    private val running = AtomicBoolean(false)
    private var codec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var drainThread: Thread? = null
    @Volatile private var parameterSets = ByteArray(0)
    private var reportStartNs = 0L
    private var reportBytes = 0L
    private var reportFrames = 0
    private var reportMaxBytes = 0
    private var reportMaxAgeMs = 0L
    private var configuredBitrateMode: Int? = null

    @Synchronized
    fun start(): Surface {
        check(codec == null) { "L’encodeur HEVC est déjà démarré." }
        val format = makeFormat()
        val selectedCodecName = codecName
            ?: MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(format)
            ?: error("Aucun encodeur HEVC n’accepte ${width}×$height à $frameRate ips.")
        val codecInfo = MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
            .first { it.name == selectedCodecName }
        val capabilities = codecInfo.getCapabilitiesForType(MIME_HEVC)
        val encoderCapabilities = checkNotNull(capabilities.encoderCapabilities)
        Log.i("AndroidDATV-TXEncoder", "Modes annoncés : " + HevcBitrateMode.entries.filter {
            (it.value != 3 || Build.VERSION.SDK_INT >= 31) && encoderCapabilities.isBitrateModeSupported(it.value)
        }.joinToString { "${it.label} (${it.value})" })
        val selectedMode = preferredHevcBitrateMode { mode ->
            (mode != 3 || Build.VERSION.SDK_INT >= 31) &&
                encoderCapabilities.isBitrateModeSupported(mode)
        } ?: error("Le codec $selectedCodecName n’annonce aucun mode de débit HEVC utilisable.")
        format.setInteger(MediaFormat.KEY_BITRATE_MODE, selectedMode.value)
        configuredBitrateMode = selectedMode.value
        Log.i("AndroidDATV-TXEncoder", "Mode demandé : ${selectedMode.label} (${selectedMode.value})")
        check(capabilities.isFormatSupported(format)) {
            "Le codec $selectedCodecName refuse ${width}×$height à $frameRate ips et ${bitrate / 1_000} kbit/s."
        }

        val created = MediaCodec.createByCodecName(selectedCodecName)
        try {
            created.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = created.createInputSurface()
            created.start()
            reportStartNs = System.nanoTime()
            codec = created
            inputSurface = surface
            running.set(true)
            drainThread = Thread({ drain(created) }, "datv-hevc-drain").apply {
                priority = Thread.MAX_PRIORITY
                start()
            }
            statusHandler(
                "HEVC prêt : ${width}×$height • $frameRate ips • ${bitrate / 1_000} kbit/s • $selectedCodecName • ${selectedMode.label}"
            )
            return surface
        } catch (error: Throwable) {
            inputSurface?.release()
            inputSurface = null
            created.release()
            throw error
        }
    }

    fun requestKeyFrame() {
        val activeCodec = codec ?: return
        runCatching {
            activeCodec.setParameters(
                Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }
            )
        }.onFailure { statusHandler("Demande d’image clé refusée : ${codecErrorMessage(it)}") }
    }

    override fun close() {
        val activeCodec: MediaCodec
        val activeThread: Thread?
        synchronized(this) {
            activeCodec = codec ?: return
            activeThread = drainThread
        }
        runCatching { activeCodec.signalEndOfInputStream() }
        runCatching { activeThread?.join(DRAIN_STOP_TIMEOUT_MILLISECONDS) }
        running.set(false)
        activeThread?.interrupt()
        synchronized(this) {
            runCatching { activeCodec.stop() }
            inputSurface?.release()
            inputSurface = null
            activeCodec.release()
            codec = null
            drainThread = null
            parameterSets = ByteArray(0)
        }
        statusHandler("HEVC arrêté")
    }

    private fun makeFormat(): MediaFormat = MediaFormat.createVideoFormat(MIME_HEVC, width, height).apply {
        setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
        setInteger(MediaFormat.KEY_FRAME_RATE, frameRate)
        setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, keyFrameIntervalSeconds)
        // Reference pictures must be emitted in presentation order for the MPEG-TS clock.
        setInteger("max-bframes", 0)
        requestedLatencyFrames?.let { setInteger(MediaFormat.KEY_LATENCY, it) }
    }

    private fun drain(activeCodec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        try {
            while (running.get()) {
                when (val outputIndex = activeCodec.dequeueOutputBuffer(info, CODEC_POLL_MICROSECONDS)) {
                    MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outputFormat = activeCodec.outputFormat
                        Log.i("AndroidDATV-TXEncoder", "Format réel : $outputFormat")
                        val actualMode = outputFormat.integerOrNull(MediaFormat.KEY_BITRATE_MODE)
                        // Codec2's legacy output enum may differ from MediaCodec's.
                        // Keep the user's bitrate fixed; no runtime bitrate feedback.
                        if (actualMode != null && actualMode != configuredBitrateMode) {
                            Log.i("AndroidDATV-TXEncoder", "Diagnostic HEVC : mode demandé=$configuredBitrateMode, champ retourné=$actualMode (ne prouve pas un changement de mode)")
                        }
                        parameterSets = HevcAnnexB.parameterSets(outputFormat)
                        val outputWidth = outputFormat.integerOrNull(MediaFormat.KEY_WIDTH) ?: width
                        val outputHeight = outputFormat.integerOrNull(MediaFormat.KEY_HEIGHT) ?: height
                        val outputBitrate = outputFormat.integerOrNull(MediaFormat.KEY_BIT_RATE) ?: bitrate
                        statusHandler(
                            "HEVC actif : ${outputWidth}×$outputHeight • $frameRate ips • ${outputBitrate / 1_000} kbit/s"
                        )
                    }
                    else -> if (outputIndex >= 0) {
                        consumeOutput(activeCodec, outputIndex, info)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                            running.set(false)
                        }
                    }
                }
            }
        } catch (error: Throwable) {
            if (running.get()) statusHandler("Encodage HEVC : ${codecErrorMessage(error)}")
            running.set(false)
        }
    }

    private fun consumeOutput(codec: MediaCodec, outputIndex: Int, info: MediaCodec.BufferInfo) {
        try {
            if (info.size <= 0) return
            val encoded = codec.getOutputBuffer(outputIndex).copyBytes(info.offset, info.size)
            if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                parameterSets = HevcAnnexB.toAnnexB(encoded)
                return
            }
            val keyFrame = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
            val accessUnit = HevcAnnexB.makeAccessUnit(
                encodedSample = encoded,
                keyFrame = keyFrame,
                parameterSets = parameterSets,
            )
            val now = System.nanoTime()
            val ageMs = (now / 1_000 - info.presentationTimeUs) / 1_000
            reportBytes += accessUnit.size
            reportFrames++
            reportMaxBytes = maxOf(reportMaxBytes, accessUnit.size)
            reportMaxAgeMs = maxOf(reportMaxAgeMs, ageMs)
            if (now - reportStartNs >= 1_000_000_000L) {
                val seconds = (now - reportStartNs) / 1_000_000_000.0
                Log.i("AndroidDATV-TXEncoder", "images=$reportFrames " +
                    "débit=${(reportBytes * 8 / seconds / 1_000).toInt()}kbit/s " +
                    "plusGrandeImage=${reportMaxBytes}octets délaiMax=${reportMaxAgeMs}ms")
                reportStartNs = now
                reportBytes = 0
                reportFrames = 0
                reportMaxBytes = 0
                reportMaxAgeMs = 0
            }
            outputHandler(
                EncodedVideoAccessUnit(
                    annexB = accessUnit,
                    ptsSeconds = info.presentationTimeUs / 1_000_000.0,
                    isKeyFrame = keyFrame,
                )
            )
        } finally {
            codec.releaseOutputBuffer(outputIndex, false)
        }
    }

    private fun ByteBuffer?.copyBytes(offset: Int, size: Int): ByteArray {
        val duplicate = checkNotNull(this).duplicate()
        duplicate.position(offset)
        duplicate.limit(offset + size)
        return ByteArray(size).also(duplicate::get)
    }

    private fun MediaFormat.integerOrNull(key: String): Int? =
        if (containsKey(key)) runCatching { getInteger(key) }.getOrNull() else null

    private fun codecErrorMessage(error: Throwable): String =
        if (error is MediaCodec.CodecException) error.diagnosticInfo
        else error.message ?: error.javaClass.simpleName

    private companion object {
        const val MIME_HEVC = "video/hevc"
        const val CODEC_POLL_MICROSECONDS = 10_000L
        const val DRAIN_STOP_TIMEOUT_MILLISECONDS = 2_000L
    }
}

object HevcAnnexB {
    private val startCode = byteArrayOf(0, 0, 0, 1)

    fun toAnnexB(data: ByteArray): ByteArray {
        if (data.isEmpty()) return data
        if (startsWithStartCode(data)) return data.copyOf()
        val output = ByteArrayOutputStream(data.size + 16)
        var offset = 0
        while (offset + 4 <= data.size) {
            val length = (data[offset].unsigned() shl 24) or
                (data[offset + 1].unsigned() shl 16) or
                (data[offset + 2].unsigned() shl 8) or
                data[offset + 3].unsigned()
            offset += 4
            require(length > 0 && offset + length <= data.size) {
                "Unité NAL HEVC tronquée ou invalide."
            }
            output.write(startCode)
            output.write(data, offset, length)
            offset += length
        }
        require(offset == data.size) { "Octets résiduels après les unités NAL HEVC." }
        return output.toByteArray()
    }

    fun parameterSets(format: MediaFormat): ByteArray {
        val output = ByteArrayOutputStream()
        var index = 0
        while (true) {
            val buffer = format.getByteBuffer("csd-$index") ?: break
            val bytes = ByteArray(buffer.remaining())
            buffer.duplicate().get(bytes)
            val normalized = runCatching { toAnnexB(bytes) }.getOrElse {
                startCode + bytes
            }
            output.write(normalized)
            index++
        }
        return output.toByteArray()
    }

    fun makeAccessUnit(
        encodedSample: ByteArray,
        keyFrame: Boolean,
        parameterSets: ByteArray,
    ): ByteArray {
        val sample = toAnnexB(encodedSample)
        val output = ByteArrayOutputStream(sample.size + parameterSets.size + 7)
        // HEVC Access Unit Delimiter, matching the iOS stream format.
        output.write(startCode)
        output.write(byteArrayOf(0x46, 0x01, if (keyFrame) 0x10 else 0x30))
        if (keyFrame && parameterSets.isNotEmpty() && !containsParameterSets(sample)) {
            output.write(parameterSets)
        }
        output.write(sample)
        return output.toByteArray()
    }

    fun containsParameterSets(annexB: ByteArray): Boolean {
        var foundVps = false
        var foundSps = false
        var foundPps = false
        nalUnitOffsets(annexB).forEach { offset ->
            if (offset < annexB.size) {
                when ((annexB[offset].unsigned() shr 1) and 0x3F) {
                    32 -> foundVps = true
                    33 -> foundSps = true
                    34 -> foundPps = true
                }
            }
        }
        return foundVps && foundSps && foundPps
    }

    private fun nalUnitOffsets(data: ByteArray): List<Int> {
        val offsets = mutableListOf<Int>()
        var index = 0
        while (index + 3 < data.size) {
            when {
                index + 4 <= data.size && data[index] == 0.toByte() && data[index + 1] == 0.toByte() &&
                    data[index + 2] == 0.toByte() && data[index + 3] == 1.toByte() -> {
                    offsets += index + 4
                    index += 4
                }
                data[index] == 0.toByte() && data[index + 1] == 0.toByte() && data[index + 2] == 1.toByte() -> {
                    offsets += index + 3
                    index += 3
                }
                else -> index++
            }
        }
        return offsets
    }

    private fun startsWithStartCode(data: ByteArray): Boolean =
        data.size >= 4 && data[0] == 0.toByte() && data[1] == 0.toByte() &&
            (data[2] == 1.toByte() || (data[2] == 0.toByte() && data[3] == 1.toByte()))

    private fun Byte.unsigned(): Int = toInt() and 0xFF
}
