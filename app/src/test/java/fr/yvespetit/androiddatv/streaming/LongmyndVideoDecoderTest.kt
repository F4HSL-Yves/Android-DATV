package fr.yvespetit.androiddatv.streaming

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class LongmyndVideoDecoderTest {
    @Test
    fun `splits mixed three and four byte Annex B start codes`() {
        val stream = byteArrayOf(
            0, 0, 0, 1, 0x40, 1, 2,
            0, 0, 1, 0x42, 3,
            0, 0, 0, 1, 0x44, 4, 5,
        )

        val units = LongmyndVideoDecoder.annexBNalUnits(stream)

        assertEquals(3, units.size)
        assertArrayEquals(byteArrayOf(0x40, 1, 2), units[0])
        assertArrayEquals(byteArrayOf(0x42, 3), units[1])
        assertArrayEquals(byteArrayOf(0x44, 4, 5), units[2])
    }

    @Test
    fun `accepts a non IDR H264 I slice like iOS DATV`() {
        // first_mb_in_slice = ue(0), slice_type = ue(2 / I slice)
        val iSlice = byteArrayOf(0x41, 0xB0.toByte())
        // first_mb_in_slice = ue(0), slice_type = ue(0 / P slice)
        val pSlice = byteArrayOf(0x41, 0xC0.toByte())

        assertEquals(true, LongmyndVideoDecoder.isH264IntraSlice(iSlice))
        assertEquals(false, LongmyndVideoDecoder.isH264IntraSlice(pSlice))
    }
}
