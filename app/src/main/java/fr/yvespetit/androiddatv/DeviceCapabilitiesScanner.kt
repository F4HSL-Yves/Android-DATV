package fr.yvespetit.androiddatv

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import android.util.Log

class DeviceCapabilitiesScanner(private val context: Context) {
    fun scan(): DeviceCapabilities {
        val cameras = scanCameras()
        val (videoCodecs, audioCodecs) = scanCodecs()
        val packageManager = context.packageManager
        val network = NetworkCapability(
            wifi = packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI),
            ethernet = packageManager.hasSystemFeature(FEATURE_ETHERNET),
            mobileData = packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY),
        )
        val warnings = buildList {
            if (cameras.isEmpty()) add("Aucune caméra accessible n’a été annoncée.")
            val hevcEncoders = videoCodecs.filter { it.isEncoder && it.mimeType == MIME_HEVC }
            if (hevcEncoders.isEmpty()) {
                add("Aucun encodeur HEVC/H.265 n’est disponible : l’émission DATV HEVC sera désactivée.")
            } else if (hevcEncoders.none { "CBR" in it.bitrateModes || "CBR avec rejet d’images" in it.bitrateModes }) {
                add("L’encodeur HEVC ne déclare aucun mode CBR : un test réel sera nécessaire avant émission.")
            }
            if (audioCodecs.none { it.isEncoder && it.mimeType == MIME_AAC }) {
                add("Aucun encodeur AAC n’est disponible : l’audio d’émission sera désactivé.")
            }
            if (!network.wifi && !network.ethernet && !network.mobileData) {
                add("Aucune interface réseau compatible n’a été annoncée.")
            }
        }

        return DeviceCapabilities(
            manufacturer = Build.MANUFACTURER.orEmpty().ifBlank { "Inconnu" },
            model = Build.MODEL.orEmpty().ifBlank { "Inconnu" },
            androidRelease = Build.VERSION.RELEASE.orEmpty().ifBlank { "Inconnue" },
            apiLevel = Build.VERSION.SDK_INT,
            cameras = cameras,
            videoCodecs = videoCodecs.sortedWith(compareBy({ !it.isEncoder }, { it.mimeType }, { it.name })),
            audioCodecs = audioCodecs.sortedWith(compareBy({ !it.isEncoder }, { it.mimeType }, { it.name })),
            network = network,
            warnings = warnings,
        )
    }

    private fun scanCameras(): List<CameraCapability> {
        val manager = context.getSystemService(CameraManager::class.java)
        return runCatching {
            manager.cameraIdList.mapNotNull { cameraId ->
                runCatching {
                    val characteristics = manager.getCameraCharacteristics(cameraId)
                    val configurationMap = characteristics[
                        CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP
                    ]
                    val sizes = configurationMap
                        ?.getOutputSizes(SurfaceTexture::class.java)
                        ?.toList()
                        .orEmpty()
                    val maximum = sizes.maxByOrNull { it.width.toLong() * it.height.toLong() }
                    val capabilities = characteristics[
                        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES
                    ]?.toSet().orEmpty()
                    CameraCapability(
                        id = cameraId,
                        facing = lensFacingName(characteristics[CameraCharacteristics.LENS_FACING]),
                        hardwareLevel = hardwareLevelName(
                            characteristics[CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL]
                        ),
                        maximumResolution = maximum?.let { "${it.width} × ${it.height}" } ?: "Non annoncée",
                        fpsRanges = characteristics[CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES]
                            ?.map { range ->
                                if (range.lower == range.upper) "${range.lower} ips"
                                else "${range.lower}–${range.upper} ips"
                            }
                            .orEmpty(),
                        hasFlash = characteristics[CameraCharacteristics.FLASH_INFO_AVAILABLE] == true,
                        supportsManualSensor = CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in capabilities,
                        supportsManualPostProcessing = CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING in capabilities,
                    )
                }.getOrNull()
            }
        }.getOrDefault(emptyList())
    }

    private fun scanCodecs(): Pair<List<VideoCodecCapability>, List<AudioCodecCapability>> {
        val video = mutableListOf<VideoCodecCapability>()
        val audio = mutableListOf<AudioCodecCapability>()
        val codecInfos = runCatching {
            MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos.toList()
        }.getOrDefault(emptyList())

        for (codec in codecInfos) {
            val types = try {
                codec.supportedTypes
            } catch (e: Exception) {
                Log.w("AndroidDATV-Capabilities", "Impossible de lire les types du codec", e)
                continue
            }
            for (advertisedType in types) {
                try {
                val mimeType = advertisedType.lowercase()
                if (mimeType !in VIDEO_MIME_TYPES && mimeType !in AUDIO_MIME_TYPES) continue
                val capabilities = runCatching {
                    codec.getCapabilitiesForType(advertisedType)
                }.getOrNull() ?: continue
                val implementation = implementationName(codec)

                if (mimeType in VIDEO_MIME_TYPES) {
                    val videoCapabilities = capabilities.videoCapabilities
                    val encoderCapabilities = if (codec.isEncoder) capabilities.encoderCapabilities else null
                    val supportedPresets = datvVideoPresets.associate { preset ->
                        val rates = TARGET_FRAME_RATES.filter { frameRate ->
                            runCatching {
                                videoCapabilities?.areSizeAndRateSupported(
                                    preset.width,
                                    preset.height,
                                    frameRate.toDouble(),
                                ) == true
                            }.getOrDefault(false)
                        }
                        preset.label to rates
                    }.filterValues { it.isNotEmpty() }
                    val bitrateModes = if (encoderCapabilities == null) {
                        emptyList()
                    } else {
                        buildList {
                            if (encoderCapabilities.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)) {
                                add("CBR")
                            }
                            if (Build.VERSION.SDK_INT >= 31 && encoderCapabilities.isBitrateModeSupported(BITRATE_MODE_CBR_FD)) {
                                add("CBR avec rejet d’images")
                            }
                            if (encoderCapabilities.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)) {
                                add("VBR")
                            }
                            if (encoderCapabilities.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CQ)) {
                                add("Qualité constante")
                            }
                        }
                    }
                    video += VideoCodecCapability(
                        name = codec.name,
                        mimeType = mimeType,
                        isEncoder = codec.isEncoder,
                        implementation = implementation,
                        usesSurfaceInput = codec.isEncoder && capabilities.colorFormats.contains(
                            MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                        ),
                        bitrateModes = bitrateModes,
                        bitrateRange = videoCapabilities?.bitrateRange?.let {
                            "${it.lower / 1_000}–${it.upper / 1_000} kbit/s"
                        } ?: "Non annoncée",
                        supportedPresets = supportedPresets,
                    )
                } else {
                    val audioCapabilities = capabilities.audioCapabilities
                    audio += AudioCodecCapability(
                        name = codec.name,
                        mimeType = mimeType,
                        isEncoder = codec.isEncoder,
                        implementation = implementation,
                        sampleRates = if (audioCapabilities == null) emptyList() else readAudioSampleRates(
                            discrete = { audioCapabilities.supportedSampleRates },
                            ranges = { audioCapabilities.supportedSampleRateRanges.map { it.lower..it.upper } },
                        ),
                        bitrateRange = audioCapabilities?.bitrateRange?.let {
                            "${it.lower / 1_000}–${it.upper / 1_000} kbit/s"
                        } ?: "Non annoncée",
                        minimumBitrate = audioCapabilities?.bitrateRange?.lower,
                        maximumBitrate = audioCapabilities?.bitrateRange?.upper,
                        maximumChannels = audioCapabilities?.maxInputChannelCount,
                    )
                }
                } catch (e: Exception) {
                    // A broken vendor codec must not abort the startup scan.
                    Log.w("AndroidDATV-Capabilities", "Codec ignoré pour $advertisedType", e)
                }
            }
        }
        return video to audio
    }

    private fun implementationName(codec: MediaCodecInfo): String {
        if (Build.VERSION.SDK_INT < 29) return "Implémentation non précisée"
        return when {
            codec.isHardwareAccelerated -> "Matériel"
            codec.isSoftwareOnly -> "Logiciel"
            codec.isVendor -> "Constructeur"
            else -> "Système"
        }
    }

    private fun lensFacingName(value: Int?): String = when (value) {
        CameraCharacteristics.LENS_FACING_FRONT -> "Avant"
        CameraCharacteristics.LENS_FACING_BACK -> "Arrière"
        CameraCharacteristics.LENS_FACING_EXTERNAL -> "Externe"
        else -> "Inconnue"
    }

    private fun hardwareLevelName(value: Int?): String = when (value) {
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "Legacy"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "Limited"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "Full"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "Level 3"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "Externe"
        else -> "Inconnu"
    }

    private companion object {
        const val MIME_HEVC = "video/hevc"
        const val MIME_AAC = "audio/mp4a-latm"
        const val BITRATE_MODE_CBR_FD = 3
        const val FEATURE_ETHERNET = "android.hardware.ethernet"
        val VIDEO_MIME_TYPES = setOf(MIME_HEVC, "video/avc")
        val AUDIO_MIME_TYPES = setOf(MIME_AAC, "audio/mpeg", "audio/mpeg-l2")
        val TARGET_FRAME_RATES = (5..30).toList()
    }
}
