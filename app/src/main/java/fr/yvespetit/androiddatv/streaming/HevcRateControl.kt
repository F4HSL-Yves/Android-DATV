package fr.yvespetit.androiddatv.streaming

/** Values are the public MediaCodec bitrate-mode constants (no Android dependency). */
internal enum class HevcBitrateMode(val value: Int, val label: String) {
    Cbr(2, "CBR"),
    Vbr(1, "VBR • débit constant non disponible"),
    CbrWithFrameDrops(3, "CBR avec régulation des images"),
}

internal fun preferredHevcBitrateMode(supported: (Int) -> Boolean): HevcBitrateMode? =
    HevcBitrateMode.entries.firstOrNull { supported(it.value) }
