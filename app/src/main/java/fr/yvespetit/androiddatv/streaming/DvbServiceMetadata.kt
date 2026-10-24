package fr.yvespetit.androiddatv.streaming

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

internal data class DvbServiceMetadata(val program: String, val provider: String)

/** SDT reassembly and selected-service descriptor, matching iOS TSDemuxer. */
internal class DvbServiceMetadataReader {
    private var section = byteArrayOf()
    var metadata: DvbServiceMetadata? = null
        private set
    fun reset() { section = byteArrayOf(); metadata = null }
    fun discardSection() { section = byteArrayOf() }

    fun consume(payload: ByteArray, startsSection: Boolean, serviceId: Int?) {
        if (startsSection) {
            val offset = 1 + (payload.firstOrNull()?.toInt()?.and(255) ?: return)
            if (offset >= payload.size) { discardSection(); return }
            section = payload.copyOfRange(offset, payload.size)
        } else {
            if (section.isEmpty()) return
            section += payload
        }
        if (section.size < 3) return
        val length = (u(1).and(15) shl 8) or u(2)
        val size = length + 3
        if (length < 12 || size > 4096) { discardSection(); return }
        if (section.size < size) return
        if (u(0) == 0x42 && u(5).and(1) != 0 && serviceId != null) {
            var offset = 11
            val end = size - 4
            while (offset + 5 <= end) {
                val id = (u(offset) shl 8) or u(offset+1)
                val descriptorEnd = offset + 5 + ((u(offset+3).and(15) shl 8) or u(offset+4))
                if (descriptorEnd > end) break
                if (id == serviceId) {
                    var cursor = offset + 5
                    while (cursor+2 <= descriptorEnd) {
                        val next = cursor+2+u(cursor+1)
                        if (next > descriptorEnd) break
                        if (u(cursor) == 0x48) parseDescriptor(section.copyOfRange(cursor+2,next))?.let { metadata = it }
                        cursor = next
                    }
                    break
                }
                offset = descriptorEnd
            }
        }
        discardSection()
    }

    private fun u(index: Int) = section[index].toInt().and(255)
    private fun parseDescriptor(bytes: ByteArray): DvbServiceMetadata? {
        if(bytes.size < 3) return null
        val providerEnd = 2 + bytes[1].toInt().and(255)
        if(providerEnd >= bytes.size) return null
        val nameEnd = providerEnd + 1 + bytes[providerEnd].toInt().and(255)
        if(nameEnd > bytes.size) return null
        return DvbServiceMetadata(text(bytes.copyOfRange(providerEnd+1,nameEnd)), text(bytes.copyOfRange(2,providerEnd)))
    }
    private fun text(bytes: ByteArray): String {
        val value = if(bytes.firstOrNull() == 0x15.toByte()) bytes.drop(1).toByteArray() else bytes
        return runCatching { Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(value)).toString() }.getOrElse { value.toString(Charsets.ISO_8859_1) }.trim()
    }
}
