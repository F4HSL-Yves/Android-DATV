package fr.yvespetit.androiddatv

import org.junit.Assert.*
import org.junit.Test

class BatcRfControlsTest {
    @Test fun `mer thresholds match iOS including short frames`() {
        val qpsk=MqttTelemetryState(receiveStandard="DVB-S2",modulation="QPSK",fec="45")
        assertEquals("4,7",receivedMerThreshold(qpsk))
        assertEquals("4,9",receivedMerThreshold(qpsk.copy(shortFrame=true)))
        assertEquals("9,4",receivedMerThreshold(qpsk.copy(modulation="8PSK",fec="5/6")))
        assertEquals("5,9",receivedMerThreshold(qpsk.copy(receiveStandard="DVB-S",fec="23")))
        assertNull(receivedMerThreshold(qpsk.copy(fec="unknown")))
    }

    @Test fun `zynq threshold comes from decoded signal and frame length`() {
        assertEquals("4,7", zynqMerThreshold(
            "DVB-S2 QPSK 4/5  1.500 Msym/s  Es/N0 8.9 dB  ok 12  bad 0  packets 400  TS lock"))
        assertEquals("4,9", zynqMerThreshold(
            "DVB-S2 QPSK 4/5 short  1.500 Msym/s  Es/N0 8.9 dB"))
        assertNull(zynqMerThreshold("DVB-S/S2: state 0  carrier not found"))
        assertNull(zynqMerThreshold("DVB-S2X 8APSK 5/9-L  1.500 Msym/s"))
    }

    @Test fun `gain slider reaches every 1 dB step including -4 dB`() {
        assertEquals(-4, sliderGainDb(-3.9999998f))
        assertEquals(-4, sliderGainDb(-4.0000005f))
        assertEquals(-3, sliderGainDb(-3.0000002f))
        assertEquals(0, sliderGainDb(0.0000001f))
        assertEquals(-50, sliderGainDb(-50.2f))
        assertEquals((-50..0).toList(), (0..50).map { sliderGainDb(-50f + it * (50f / 50f) - 0.00001f) })
    }
}
