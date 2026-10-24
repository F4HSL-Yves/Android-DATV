package fr.yvespetit.androiddatv.streaming

import org.junit.Assert.*
import org.junit.Test

class DvbServiceMetadataTest {
    @Test fun `reads selected service just like iOS including utf8 selector`() {
        val reader = DvbServiceMetadataReader()
        reader.consume(byteArrayOf(0)+section("A71A","QARS"),true,1)
        assertEquals(DvbServiceMetadata("A71A","QARS"),reader.metadata)
        reader.consume(byteArrayOf(0)+section("Émission","F4HSL",utf8=true),true,1)
        assertEquals("Émission",reader.metadata?.program)
    }
    @Test fun `reassembles a descriptor crossing TS packets`() {
        val reader = DvbServiceMetadataReader()
        val section = section("A".repeat(160),"QARS")
        reader.consume(byteArrayOf(0)+section.copyOfRange(0,100),true,1)
        assertNull(reader.metadata)
        reader.consume(section.copyOfRange(100,section.size),false,1)
        assertEquals("A".repeat(160),reader.metadata?.program)
        reader.reset()
        assertNull(reader.metadata)
    }
    @Test fun `does not display another service or a malformed descriptor`() {
        val reader = DvbServiceMetadataReader()
        reader.consume(byteArrayOf(0)+section("A71A","QARS"),true,2)
        assertNull(reader.metadata)
        val malformed = section("A71A","QARS")
        malformed[19]=255.toByte() // provider length beyond descriptor
        reader.consume(byteArrayOf(0)+malformed,true,1)
        assertNull(reader.metadata)
        reader.consume(byteArrayOf(127),true,1)
        assertNull(reader.metadata)
    }
    private fun section(program: String, provider: String, utf8: Boolean=false): ByteArray {
        val name=(if(utf8) byteArrayOf(0x15) else byteArrayOf())+program.toByteArray(Charsets.UTF_8)
        val source=provider.toByteArray()
        val descriptor=byteArrayOf(0x48,(3+source.size+name.size).toByte(),1,source.size.toByte())+
            source+byteArrayOf(name.size.toByte())+name
        val service=byteArrayOf(0,1,0,0x80.toByte(),descriptor.size.toByte())+descriptor
        val length=8+service.size+4
        return byteArrayOf(0x42,(0xB0 or (length shr 8)).toByte(),length.toByte(),0,1,0xC1.toByte(),0,0,0,1,0xFF.toByte())+service+ByteArray(4)
    }
}
