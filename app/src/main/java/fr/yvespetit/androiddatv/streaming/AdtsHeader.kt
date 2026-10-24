package fr.yvespetit.androiddatv.streaming

object AdtsHeader {
    val supportedSampleRates = listOf(
        96_000, 88_200, 64_000, 48_000, 44_100, 32_000,
        24_000, 22_050, 16_000, 12_000, 11_025, 8_000,
    )

    fun create(payloadSize: Int, sampleRate: Int, channels: Int = 1): ByteArray {
        require(payloadSize >= 0)
        require(channels in 1..7)
        val frequencyIndex = supportedSampleRates.indexOf(sampleRate)
        require(frequencyIndex >= 0) { "Fréquence AAC incompatible avec ADTS : $sampleRate Hz." }
        val frameLength = payloadSize + HEADER_SIZE
        require(frameLength <= 0x1FFF) { "La trame AAC dépasse la limite ADTS." }
        val profile = 1 // AAC Low Complexity, encoded as object type minus one.
        return byteArrayOf(
            0xFF.toByte(),
            0xF1.toByte(),
            ((profile shl 6) or (frequencyIndex shl 2) or (channels shr 2)).toByte(),
            (((channels and 3) shl 6) or ((frameLength shr 11) and 3)).toByte(),
            (frameLength shr 3).toByte(),
            (((frameLength and 7) shl 5) or 0x1F).toByte(),
            0xFC.toByte(),
        )
    }

    const val HEADER_SIZE = 7
}
