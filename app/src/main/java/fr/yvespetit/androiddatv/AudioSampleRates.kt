package fr.yvespetit.androiddatv

import fr.yvespetit.androiddatv.streaming.AdtsHeader

/** Some Android 9 codecs throw inside the getter instead of returning null. */
internal fun readAudioSampleRates(
    discrete: () -> IntArray?,
    ranges: () -> List<IntRange>,
): List<Int> {
    val rates = try { discrete()?.toList() } catch (_: Exception) { null }
    if (!rates.isNullOrEmpty()) return rates.filter { it > 0 }.distinct().sorted()
    val supportedRanges = try { ranges() } catch (_: Exception) { emptyList() }
    // Keep the advertised endpoints and useful AAC rates inside the ranges.
    // Endpoints alone would miss, for example, 24 kHz inside 8–48 kHz.
    return (supportedRanges.flatMap { listOf(it.first, it.last) } +
        AdtsHeader.supportedSampleRates.filter { rate -> supportedRanges.any { rate in it } })
        .filter { it > 0 }.distinct().sorted()
}
