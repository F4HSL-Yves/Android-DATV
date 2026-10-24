package fr.yvespetit.androiddatv

import kotlin.math.ceil
import kotlin.math.roundToInt

data class TransmissionSettings(
    val resolutionLabel: String = "HD",
    val videoFrameRate: Int = 20,
    val videoBitrateKbps: Int = 1_500,
    val audioSampleRate: Int = 24_000,
    val audioBitrateKbps: Int = 24,
    val transportBitrateBps: Int = 2_000_000,
    val videoPtsPcrDelayMilliseconds: Int = 1_500,
    val audioDelayMilliseconds: Int = 0,
    val antiDriftSafetyMarginMilliseconds: Int = 0,
    val videoBurstConstraint: VideoBurstConstraint = VideoBurstConstraint.Low,
    val bannerEnabled: Boolean = true,
    val bannerText: String = "test android-datv by F4HSL",
    val bannerCrossingDuration: Int = 10,
) {
    val antiDriftQueueThresholdMilliseconds: Int
        get() = (videoPtsPcrDelayMilliseconds - antiDriftSafetyMarginMilliseconds).coerceAtLeast(0)

    // Live banner changes must not rebuild the camera, encoder or muxer.
    val encodingSettings: TransmissionSettings
        get() = copy(bannerEnabled = false, bannerText = "", bannerCrossingDuration = 10)

    val preset: VideoPreset
        get() = datvVideoPresets.firstOrNull { it.label == resolutionLabel }
            ?: datvVideoPresets.first { it.label == "HD" }

    val minimumTransportBitrateKbps: Int
        get() = ceil((videoBitrateKbps + audioBitrateKbps) * 1.15).toInt() + 20

    val minimumTransportBitrateBps: Int
        get() = minimumTransportBitrateKbps * 1_000

    val transportBitrateKbps: Int
        get() = (transportBitrateBps + 500) / 1_000

    val hasSufficientTransportBitrate: Boolean
        get() = transportBitrateBps >= minimumTransportBitrateBps
}

internal fun proposedVideoBitrateKbps(budgetBps: Int): Int =
    ((budgetBps * .70 / 10_000).roundToInt() * 10).coerceIn(40,20_000)

enum class VideoBurstConstraint(val label: String, val encoderLatencyFrames: Int?) {
    Low("Basse", null), Medium("Moyenne", 6), High("Élevée", 3);

    val explanation: String get() = when(this) {
        Low -> "Qualité privilégiée • latence de l’encodeur automatique."
        Medium -> "Compromis qualité / stabilité • latence demandée : 6 images."
        High -> "Stabilité privilégiée • latence demandée : 3 images."
    }
}
