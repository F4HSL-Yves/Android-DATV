package fr.yvespetit.androiddatv.streaming

import org.junit.Assert.*
import org.junit.Test

class HevcRateControlTest {
    @Test fun `prefers classic cbr without frame drops when all modes are available`() {
        assertEquals(HevcBitrateMode.Cbr, preferredHevcBitrateMode { true })
    }

    @Test fun `prefers vbr over a mode which can discard pictures`() {
        assertEquals(HevcBitrateMode.Vbr,
            preferredHevcBitrateMode { it in listOf(1, 3) })
    }

    @Test fun `frame drop mode remains a last resort for fd only codecs`() {
        assertEquals(HevcBitrateMode.CbrWithFrameDrops, preferredHevcBitrateMode { it == 3 })
    }

    @Test fun `old codecs retain classic cbr`() {
        assertEquals(HevcBitrateMode.Cbr, preferredHevcBitrateMode { it in listOf(1, 2) })
    }

    @Test fun `vbr only hardware is explicitly identified`() {
        assertEquals(HevcBitrateMode.Vbr, preferredHevcBitrateMode { it == 1 })
        assertNull(preferredHevcBitrateMode { false })
    }
}
