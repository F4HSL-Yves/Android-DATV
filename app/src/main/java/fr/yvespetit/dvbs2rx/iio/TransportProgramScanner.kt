package fr.yvespetit.dvbs2rx.iio

/** Lit PAT/PMT pour identifier les PID et codecs avant le décodage vidéo. */
internal class TransportProgramScanner {
    private val pat = SectionAssembler()
    private val pmt = SectionAssembler()
    private var pmtPid = -1
    private var programNumber = -1
    private var streams = emptyList<Stream>()

    data class Stream(val pid: Int, val type: Int) {
        val codec: String get() = when (type) {
            0x01, 0x02 -> "MPEG-2 vidéo"
            0x1B -> "H.264"
            0x24 -> "H.265/HEVC"
            0x03, 0x04 -> "MPEG audio"
            0x0F, 0x11 -> "AAC"
            0x06 -> "privé"
            else -> "type 0x${type.toString(16).uppercase()}"
        }
    }

    val summary: String
        get() = if (programNumber < 0) "PAT en attente" else if (streams.isEmpty()) {
            "Programme $programNumber · PMT PID $pmtPid en attente"
        } else "Programme $programNumber · " + streams.joinToString(" · ") {
            "${it.codec} PID ${it.pid}"
        }

    fun accept(packet: ByteArray) {
        if (packet.size != 188 || packet[0].toInt() and 0xFF != 0x47) return
        val pid = ((packet[1].toInt() and 0x1F) shl 8) or (packet[2].toInt() and 0xFF)
        if (pid != 0 && pid != pmtPid) return
        val control = (packet[3].toInt() ushr 4) and 3
        if (control and 1 == 0) return
        var offset = 4
        if (control and 2 != 0) {
            offset += 1 + (packet[4].toInt() and 0xFF)
            if (offset >= 188) return
        }
        val assembler = if (pid == 0) pat else pmt
        assembler.accept(packet, offset, packet[1].toInt() and 0x40 != 0) { section ->
            if (pid == 0) parsePat(section) else parsePmt(section)
        }
    }

    private fun parsePat(s: ByteArray) {
        if (s.size < 12 || s[0].toInt() and 0xFF != 0 || !validCrc(s)) return
        var i = 8
        while (i + 4 <= s.size - 4) {
            val program = u16(s, i)
            if (program != 0) {
                val newPid = ((s[i + 2].toInt() and 0x1F) shl 8) or (s[i + 3].toInt() and 0xFF)
                if (newPid != pmtPid) {
                    pmtPid = newPid
                    streams = emptyList()
                    pmt.reset()
                }
                programNumber = program
                return
            }
            i += 4
        }
    }

    private fun parsePmt(s: ByteArray) {
        if (s.size < 16 || s[0].toInt() and 0xFF != 2 || !validCrc(s)) return
        val program = u16(s, 3)
        if (program != programNumber) return
        val programInfoLength = ((s[10].toInt() and 0x0F) shl 8) or (s[11].toInt() and 0xFF)
        var i = 12 + programInfoLength
        val found = mutableListOf<Stream>()
        while (i + 5 <= s.size - 4) {
            val type = s[i].toInt() and 0xFF
            val pid = ((s[i + 1].toInt() and 0x1F) shl 8) or (s[i + 2].toInt() and 0xFF)
            val descriptorLength = ((s[i + 3].toInt() and 0x0F) shl 8) or (s[i + 4].toInt() and 0xFF)
            i += 5 + descriptorLength
            if (i > s.size - 4) return
            found += Stream(pid, type)
        }
        streams = found
    }

    private fun u16(s: ByteArray, i: Int): Int =
        ((s[i].toInt() and 0xFF) shl 8) or (s[i + 1].toInt() and 0xFF)

    private fun validCrc(s: ByteArray): Boolean {
        var crc = -1
        for (byte in s) {
            crc = crc xor ((byte.toInt() and 0xFF) shl 24)
            repeat(8) { crc = if (crc < 0) (crc shl 1) xor 0x04C11DB7 else crc shl 1 }
        }
        return crc == 0
    }

    private class SectionAssembler {
        private val bytes = ByteArray(4096)
        private var size = 0
        private var expected = 0

        fun reset() { size = 0; expected = 0 }

        fun accept(packet: ByteArray, payloadOffset: Int, start: Boolean, onSection: (ByteArray) -> Unit) {
            var offset = payloadOffset
            if (start) {
                val pointer = packet[offset].toInt() and 0xFF
                offset++
                if (offset + pointer > 188) { reset(); return }
                if (pointer > 0 && size > 0) append(packet, offset, offset + pointer, onSection)
                reset()
                offset += pointer
            } else if (size == 0) return
            append(packet, offset, 188, onSection)
        }

        private fun append(packet: ByteArray, begin: Int, end: Int, onSection: (ByteArray) -> Unit) {
            var offset = begin
            while (offset < end) {
                if (size == 0 && packet[offset].toInt() and 0xFF == 0xFF) return
                val need = if (expected == 0) 3 - size else expected - size
                val take = minOf(need, end - offset)
                packet.copyInto(bytes, size, offset, offset + take)
                size += take
                offset += take
                if (size == 3 && expected == 0) {
                    expected = 3 + (((bytes[1].toInt() and 0x0F) shl 8) or (bytes[2].toInt() and 0xFF))
                    if (expected > bytes.size || expected < 8) { reset(); return }
                }
                if (expected != 0 && size == expected) {
                    onSection(bytes.copyOf(expected))
                    reset()
                }
            }
        }
    }
}
