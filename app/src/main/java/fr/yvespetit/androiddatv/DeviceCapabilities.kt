package fr.yvespetit.androiddatv

data class VideoPreset(
    val label: String,
    val width: Int,
    val height: Int,
)

val datvVideoPresets = listOf(
    VideoPreset("1/2 SD", 352, 288),
    VideoPreset("SD", 720, 576),
    VideoPreset("HD", 1280, 720),
    VideoPreset("Full HD", 1920, 1080),
)

data class CameraCapability(
    val id: String,
    val facing: String,
    val hardwareLevel: String,
    val maximumResolution: String,
    val fpsRanges: List<String>,
    val hasFlash: Boolean,
    val supportsManualSensor: Boolean,
    val supportsManualPostProcessing: Boolean,
)

data class VideoCodecCapability(
    val name: String,
    val mimeType: String,
    val isEncoder: Boolean,
    val implementation: String,
    val usesSurfaceInput: Boolean,
    val bitrateModes: List<String>,
    val bitrateRange: String,
    val supportedPresets: Map<String, List<Int>>,
)

data class AudioCodecCapability(
    val name: String,
    val mimeType: String,
    val isEncoder: Boolean,
    val implementation: String,
    val sampleRates: List<Int>,
    val bitrateRange: String,
    val minimumBitrate: Int?,
    val maximumBitrate: Int?,
    val maximumChannels: Int?,
)

data class NetworkCapability(
    val wifi: Boolean,
    val ethernet: Boolean,
    val mobileData: Boolean,
)

data class DeviceCapabilities(
    val manufacturer: String,
    val model: String,
    val androidRelease: String,
    val apiLevel: Int,
    val cameras: List<CameraCapability>,
    val videoCodecs: List<VideoCodecCapability>,
    val audioCodecs: List<AudioCodecCapability>,
    val network: NetworkCapability,
    val warnings: List<String>,
) {
    val hevcEncoders: List<VideoCodecCapability>
        get() = videoCodecs.filter { it.isEncoder && it.mimeType == "video/hevc" }

    val aacEncoders: List<AudioCodecCapability>
        get() = audioCodecs.filter { it.isEncoder && it.mimeType == "audio/mp4a-latm" }

    val readyForTransmitPrototype: Boolean
        get() = cameras.isNotEmpty() && hevcEncoders.isNotEmpty() && aacEncoders.isNotEmpty()
}
