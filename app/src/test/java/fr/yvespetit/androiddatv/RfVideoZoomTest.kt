package fr.yvespetit.androiddatv

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import org.junit.Assert.*
import org.junit.Test

class RfVideoZoomTest {
    @Test fun `zoom pan has same viewport bounds as iOS`() {
        assertEquals(Offset.Zero,boundedRfZoomOffset(Offset(100f,-100f),1f,IntSize(800,400)))
        assertEquals(Offset(400f,-200f),boundedRfZoomOffset(Offset(900f,-900f),2f,IntSize(800,400)))
        assertEquals(Offset(1200f,600f),boundedRfZoomOffset(Offset(2000f,1000f),4f,IntSize(800,400)))
    }
    @Test fun `fps labels match iOS integer and fractional formatting`() {
        assertEquals("— fps",receivedFpsLabel(null))
        assertEquals("50 fps",receivedFpsLabel(50.0))
        assertEquals("60 fps",receivedFpsLabel(59.98))
        assertEquals("59,94 fps",receivedFpsLabel(59.94))
    }
}
