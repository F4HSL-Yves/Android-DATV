package fr.yvespetit.dvbs2rx.iio

/** Désembrouillage et lecture du BBHEADER DVB-S2 en mode normal. */
internal object Dvbs2BasebandFrame {
    private const val HEADER_BITS = 80
    private const val CRC_DATA_BITS = 72
    private const val CRC_POLYNOMIAL = 0xD5
    private val initialState = booleanArrayOf(
        true, false, false, true, false, true, false, true,
        false, false, false, false, false, false, false,
    )

    fun parse(llr: FloatArray): BbFrameInfo {
        require(llr.size >= Dvbs2BchNormalRate45.DATA_BITS)
        val bits = descrambleHard(llr, Dvbs2BchNormalRate45.DATA_BITS)
        val matype1 = readUnsigned(bits, 0, 8)
        val matype2 = readUnsigned(bits, 8, 8)
        val streamType = when ((matype1 ushr 6) and 0x3) {
            0 -> "GS paquetisé"
            1 -> "GS continu"
            2 -> "réservé"
            else -> "MPEG-TS"
        }
        val singleInputStream = matype1 and 0x20 != 0
        val constantCoding = matype1 and 0x10 != 0
        val issy = matype1 and 0x08 != 0
        val nullPacketDeletion = matype1 and 0x04 != 0
        val rollOff = when (matype1 and 0x03) {
            0 -> "0,35"
            1 -> "0,25"
            2 -> "0,20"
            else -> "réservé"
        }
        val crcValid = crcRemainder(bits, HEADER_BITS) == 0
        val upl = readUnsigned(bits, 16, 16)
        val dfl = readUnsigned(bits, 32, 16)
        val sync = readUnsigned(bits, 48, 8)
        val syncd = readUnsigned(bits, 56, 16)
        val packets = if (crcValid && streamType == "MPEG-TS" && upl == 1504 &&
            sync == 0x47 && dfl in 0..(Dvbs2BchNormalRate45.DATA_BITS - HEADER_BITS) &&
            syncd != 0xFFFF && syncd >= 0 && syncd % 8 == 0
        ) {
            extractCompleteTsPackets(bits, dfl, syncd)
        } else emptyList()
        val verifiedPacketCrcs = countVerifiedPacketCrcs(packets)
        for (packet in packets) packet[0] = 0x47
        return BbFrameInfo(
            crcValid = crcValid,
            streamType = streamType,
            singleInputStream = singleInputStream,
            constantCoding = constantCoding,
            inputStreamIdentifier = if (singleInputStream) null else matype2,
            issy = issy,
            nullPacketDeletion = nullPacketDeletion,
            rollOff = rollOff,
            userPacketLengthBits = upl,
            dataFieldLengthBits = dfl,
            syncByte = sync,
            syncDistanceBits = syncd,
            completeTsPackets = packets.size,
            verifiedTsPacketCrcs = verifiedPacketCrcs,
            tsPackets = packets,
        )
    }

    /** Paquets complets ; leur premier octet est encore le CRC-8 transmis. */
    private fun extractCompleteTsPackets(bits: BooleanArray, dfl: Int, syncd: Int): List<ByteArray> {
        val result = ArrayList<ByteArray>()
        val dataEnd = HEADER_BITS + dfl
        var start = HEADER_BITS + syncd
        while (start + 1504 <= dataEnd) {
            val packet = ByteArray(188)
            for (byteIndex in packet.indices) {
                packet[byteIndex] = readUnsigned(bits, start + byteIndex * 8, 8).toByte()
            }
            result.add(packet)
            start += 1504
        }
        return result
    }

    private fun countVerifiedPacketCrcs(packets: List<ByteArray>): Int {
        var verified = 0
        for (index in 0 until packets.size - 1) {
            val preceding = packets[index]
            val following = packets[index + 1]
            var remainder = 0
            for (byteIndex in 1 until 188) {
                val value = preceding[byteIndex].toInt() and 0xFF
                for (bit in 7 downTo 0) {
                    val feedback = ((remainder ushr 7) and 1) xor ((value ushr bit) and 1)
                    remainder = (remainder shl 1) and 0xFF
                    if (feedback != 0) remainder = remainder xor CRC_POLYNOMIAL
                }
            }
            if (remainder == (following[0].toInt() and 0xFF)) verified++
        }
        return verified
    }

    internal fun descrambleHard(llr: FloatArray, bitCount: Int): BooleanArray {
        val state = initialState.copyOf()
        return BooleanArray(bitCount) { index ->
            val sequenceBit = state[13] xor state[14]
            for (position in 14 downTo 1) state[position] = state[position - 1]
            state[0] = sequenceBit
            (llr[index] < 0f) xor sequenceBit
        }
    }

    internal fun crcRemainder(bits: BooleanArray, bitCount: Int): Int {
        var remainder = 0
        for (index in 0 until bitCount) {
            val feedback = ((remainder ushr 7) and 1) xor if (bits[index]) 1 else 0
            remainder = (remainder shl 1) and 0xFF
            if (feedback != 0) remainder = remainder xor CRC_POLYNOMIAL
        }
        return remainder
    }

    private fun readUnsigned(bits: BooleanArray, offset: Int, length: Int): Int {
        var value = 0
        for (index in offset until offset + length) {
            value = (value shl 1) or if (bits[index]) 1 else 0
        }
        return value
    }
}
