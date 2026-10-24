package fr.yvespetit.androiddatv

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.SystemClock
import fr.yvespetit.androiddatv.streaming.EncodedAudioAccessUnit
import fr.yvespetit.androiddatv.streaming.PcmAacEncoder
import fr.yvespetit.androiddatv.streaming.SurfaceHevcEncoder

data class CodecProbeResult(
    val category: String,
    val configuration: String,
    val codecName: String,
    val success: Boolean,
    val detail: String,
)

data class CodecProbeReport(
    val results: List<CodecProbeResult>,
    val elapsedMilliseconds: Long,
) {
    val successfulCount: Int get() = results.count { it.success }
}

/**
 * Performs lightweight, destructive-free codec checks.
 *
 * HEVC checks configure and start a Surface-input encoder. Actual camera frames
 * are validated later with the complete capture pipeline. AAC checks encode one
 * silent 1,024-sample access unit and require encoded output.
 */
class CodecProbe {
    fun run(capabilities: DeviceCapabilities): CodecProbeReport {
        val startedAt = SystemClock.elapsedRealtime()
        val results = buildList {
            addAll(probeHevc(capabilities))
            addAll(probeAac(capabilities))
        }
        return CodecProbeReport(
            results = results,
            elapsedMilliseconds = SystemClock.elapsedRealtime() - startedAt,
        )
    }

    private fun probeHevc(capabilities: DeviceCapabilities): List<CodecProbeResult> {
        val codec = capabilities.hevcEncoders
            .sortedWith(compareBy<VideoCodecCapability> { it.implementation != "Matériel" }.thenBy { it.name })
            .firstOrNull { it.usesSurfaceInput }
            ?: return listOf(
                CodecProbeResult(
                    category = "Vidéo",
                    configuration = "HEVC avec entrée Surface",
                    codecName = "Aucun",
                    success = false,
                    detail = "Aucun encodeur HEVC compatible avec une Surface Android.",
                )
            )

        return datvVideoPresets.map { preset ->
            val supportedRates = codec.supportedPresets[preset.label].orEmpty()
            if (supportedRates.isEmpty()) {
                CodecProbeResult(
                    category = "Vidéo",
                    configuration = "${preset.label} ${preset.width}×${preset.height}",
                    codecName = codec.name,
                    success = false,
                    detail = "Combinaison non annoncée par le codec.",
                )
            } else {
                val frameRate = supportedRates.filter { it <= 30 }.maxOrNull() ?: supportedRates.first()
                probeHevcConfiguration(codec, preset, frameRate)
            }
        }
    }

    private fun probeHevcConfiguration(
        advertisedCodec: VideoCodecCapability,
        preset: VideoPreset,
        frameRate: Int,
    ): CodecProbeResult {
        val description = "${preset.label} ${preset.width}×${preset.height} à $frameRate ips"
        return try {
            val codecInfo = codecInfo(advertisedCodec.name)
            val codecCapabilities = codecInfo.getCapabilitiesForType(MIME_HEVC)
            val videoCapabilities = checkNotNull(codecCapabilities.videoCapabilities)
            val encoderCapabilities = checkNotNull(codecCapabilities.encoderCapabilities)
            val preferredBitrate = preferredVideoBitrate(preset)
            val bitrate = preferredBitrate.coerceIn(
                videoCapabilities.bitrateRange.lower,
                videoCapabilities.bitrateRange.upper,
            )
            val format = MediaFormat.createVideoFormat(MIME_HEVC, preset.width, preset.height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, frameRate)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                if (encoderCapabilities.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)) {
                    setInteger(
                        MediaFormat.KEY_BITRATE_MODE,
                        MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR,
                    )
                }
            }
            check(codecCapabilities.isFormatSupported(format)) {
                "MediaCodec refuse le format avant initialisation."
            }
            SurfaceHevcEncoder(
                width = preset.width,
                height = preset.height,
                frameRate = frameRate,
                bitrate = bitrate,
                codecName = advertisedCodec.name,
                outputHandler = {},
            ).use { encoder ->
                encoder.start()
            }
            CodecProbeResult(
                category = "Vidéo",
                configuration = description,
                codecName = advertisedCodec.name,
                success = true,
                detail = "Initialisation réussie à ${bitrate / 1_000} kbit/s${if ("CBR" in advertisedCodec.bitrateModes) " CBR" else ""}.",
            )
        } catch (error: Throwable) {
            CodecProbeResult(
                category = "Vidéo",
                configuration = description,
                codecName = advertisedCodec.name,
                success = false,
                detail = codecErrorMessage(error),
            )
        }
    }

    private fun probeAac(capabilities: DeviceCapabilities): List<CodecProbeResult> {
        val codec = capabilities.aacEncoders
            .sortedWith(compareBy<AudioCodecCapability> { it.implementation != "Matériel" }.thenBy { it.name })
            .firstOrNull()
            ?: return listOf(
                CodecProbeResult(
                    category = "Audio",
                    configuration = "AAC-LC mono",
                    codecName = "Aucun",
                    success = false,
                    detail = "Aucun encodeur AAC disponible.",
                )
            )
        val targetRates = TARGET_AUDIO_SAMPLE_RATES.filter { rate ->
            codec.sampleRates.isEmpty() || rate in codec.sampleRates
        }
        if (targetRates.isEmpty()) {
            return listOf(
                CodecProbeResult(
                    category = "Audio",
                    configuration = "AAC-LC mono",
                    codecName = codec.name,
                    success = false,
                    detail = "Aucune fréquence DATV n’est annoncée.",
                )
            )
        }
        return targetRates.map { sampleRate -> probeAacConfiguration(codec, sampleRate) }
    }

    private fun probeAacConfiguration(
        advertisedCodec: AudioCodecCapability,
        sampleRate: Int,
    ): CodecProbeResult {
        val preferredBitrate = preferredAudioBitrate(sampleRate)
        return try {
            val codecInfo = codecInfo(advertisedCodec.name)
            val codecCapabilities = codecInfo.getCapabilitiesForType(MIME_AAC)
            val audioCapabilities = checkNotNull(codecCapabilities.audioCapabilities)
            val bitrate = preferredBitrate.coerceIn(
                audioCapabilities.bitrateRange.lower,
                audioCapabilities.bitrateRange.upper,
            )
            val format = MediaFormat.createAudioFormat(MIME_AAC, sampleRate, 1).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, PcmAacEncoder.SAMPLES_PER_ACCESS_UNIT * 2)
            }
            check(codecCapabilities.isFormatSupported(format)) {
                "MediaCodec refuse le format avant initialisation."
            }
            val accessUnits = mutableListOf<EncodedAudioAccessUnit>()
            PcmAacEncoder(
                sampleRate = sampleRate,
                bitrate = bitrate,
                codecName = advertisedCodec.name,
                outputHandler = accessUnits::add,
            ).use { encoder ->
                encoder.start()
                encoder.encode(ByteArray(PcmAacEncoder.SAMPLES_PER_ACCESS_UNIT * 2), 0)
            }
            val encodedBytes = accessUnits.sumOf { it.adts.size }
            check(encodedBytes > 0) { "Aucune trame AAC/ADTS n’a été produite." }
            CodecProbeResult(
                category = "Audio",
                configuration = "AAC-LC mono • $sampleRate Hz",
                codecName = advertisedCodec.name,
                success = true,
                detail = "Trame silencieuse AAC/ADTS encodée à ${bitrate / 1_000} kbit/s ($encodedBytes octets).",
            )
        } catch (error: Throwable) {
            CodecProbeResult(
                category = "Audio",
                configuration = "AAC-LC mono • $sampleRate Hz",
                codecName = advertisedCodec.name,
                success = false,
                detail = codecErrorMessage(error),
            )
        }
    }

    private fun codecInfo(name: String): MediaCodecInfo =
        MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos.first { it.name == name }

    private fun preferredVideoBitrate(preset: VideoPreset): Int = when (preset.label) {
        "1/2 SD" -> 240_000
        "SD" -> 600_000
        "HD" -> 1_500_000
        else -> 3_000_000
    }

    private fun preferredAudioBitrate(sampleRate: Int): Int = when {
        sampleRate <= 12_000 -> 12_000
        sampleRate <= 24_000 -> 24_000
        else -> 48_000
    }

    private fun codecErrorMessage(error: Throwable): String {
        val message = if (error is MediaCodec.CodecException) {
            error.diagnosticInfo
        } else {
            error.message ?: error.javaClass.simpleName
        }
        return "Échec : $message"
    }

    private companion object {
        const val MIME_HEVC = "video/hevc"
        const val MIME_AAC = "audio/mp4a-latm"
        val TARGET_AUDIO_SAMPLE_RATES = listOf(8_000, 11_025, 12_000, 16_000, 22_050, 24_000, 32_000, 44_100, 48_000)
    }
}
