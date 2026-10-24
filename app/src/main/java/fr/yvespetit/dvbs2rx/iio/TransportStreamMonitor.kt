package fr.yvespetit.dvbs2rx.iio

/** Suit les compteurs MPEG-TS entre BBFRAMEs vérifiées, sans modifier les paquets. */
internal class TransportStreamMonitor {
    private val lastPayloadCounter = IntArray(8_192) { -1 }
    private val seenPid = BooleanArray(8_192)
    var activePids: Int = 0
        private set
    var continuityErrors: Long = 0
        private set
    var boundaryContinuityErrors: Long = 0
        private set
    var internalContinuityErrors: Long = 0
        private set
    var nullPackets: Long = 0
        private set
    var transportErrors: Long = 0
        private set

    /** Sépare les ruptures entre BBFRAMEs de celles au sein d'une BBFRAME. */
    fun acceptFrame(packets: List<ByteArray>) {
        val seenPayloadPid = BooleanArray(8_192)
        for (packet in packets) {
            val pid = payloadPid(packet)
            val firstForPid = pid != null && !seenPayloadPid[pid]
            val errorsBefore = continuityErrors
            accept(packet)
            if (continuityErrors > errorsBefore) {
                if (firstForPid) boundaryContinuityErrors++
                else internalContinuityErrors++
            }
            if (pid != null) seenPayloadPid[pid] = true
        }
    }

    private fun payloadPid(packet: ByteArray): Int? {
        if (packet.size != 188 || packet[0].toInt() and 0xFF != 0x47) return null
        val pid = ((packet[1].toInt() and 0x1F) shl 8) or (packet[2].toInt() and 0xFF)
        if (pid == 0x1FFF) return null
        val control = (packet[3].toInt() ushr 4) and 0x03
        if (control and 0x01 == 0) return null
        if (control and 0x02 != 0 &&
            5 + (packet[4].toInt() and 0xFF) >= 188
        ) return null
        return pid
    }

    fun accept(packet: ByteArray) {
        if (packet.size != 188 || packet[0].toInt() and 0xFF != 0x47) {
            transportErrors++
            return
        }
        val byte1 = packet[1].toInt() and 0xFF
        val byte2 = packet[2].toInt() and 0xFF
        val byte3 = packet[3].toInt() and 0xFF
        val pid = ((byte1 and 0x1F) shl 8) or byte2
        if (pid == 0x1FFF) {
            nullPackets++
            return
        }
        if (!seenPid[pid]) {
            seenPid[pid] = true
            activePids++
        }
        if (byte1 and 0x80 != 0) transportErrors++
        val adaptationControl = (byte3 ushr 4) and 0x03
        if (adaptationControl == 0) {
            transportErrors++
            return
        }
        var discontinuity = false
        var payloadStart = 4
        if (adaptationControl and 0x02 != 0) {
            val adaptationLength = packet[4].toInt() and 0xFF
            payloadStart += 1 + adaptationLength
            if (payloadStart > 188) {
                transportErrors++
                return
            }
            discontinuity = adaptationLength > 0 && packet[5].toInt() and 0x80 != 0
        }
        val hasPayload = adaptationControl and 0x01 != 0 && payloadStart < 188
        if (!hasPayload) return
        val counter = byte3 and 0x0F
        val previous = lastPayloadCounter[pid]
        if (!discontinuity && previous >= 0 && counter != (previous + 1) and 0x0F) {
            continuityErrors++
        }
        lastPayloadCounter[pid] = counter
    }
}
