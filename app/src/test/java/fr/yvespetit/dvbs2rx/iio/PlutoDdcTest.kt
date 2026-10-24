package fr.yvespetit.dvbs2rx.iio

import org.junit.Assert.*
import org.junit.Test

class PlutoDdcTest {
    @Test fun `decimation keeps about four samples per symbol from an 8 MS per s clock`() {
        assertEquals(8, PlutoDdc.decimation(8_000_000, 250_000.0))
        assertEquals(1_000_000.0, PlutoDdc.outputRateHz(8_000_000, 8), 0.0)
        assertEquals(6, PlutoDdc.decimation(8_000_000, 333_000.0))
        assertEquals(4, PlutoDdc.decimation(8_000_000, 500_000.0))
        assertEquals(16, PlutoDdc.decimation(8_000_000, 125_000.0))
        // 4 samples per symbol would be 4 MS/s (above the IQ throughput): 2 samples per symbol.
        assertEquals(4, PlutoDdc.decimation(8_000_000, 1_000_000.0))
        // 4 samples per symbol impossible: fallback to 2.
        assertEquals(2, PlutoDdc.decimation(8_000_000, 1_500_000.0))
        assertEquals(2, PlutoDdc.decimation(8_000_000, 2_000_000.0))
        // Fout = Fin / D is never below 2 SR.
        listOf(66_000.0, 125_000.0, 250_000.0, 333_000.0, 500_000.0, 1_000_000.0, 2_000_000.0).forEach { sr ->
            val d = PlutoDdc.decimation(8_000_000, sr)!!
            assertTrue(PlutoDdc.outputRateHz(8_000_000, d) >= 2 * sr)
        }
    }

    @Test fun `decimation is at least 2 and bounded by 1000 and the zynqrx minimum rate`() {
        assertNull(PlutoDdc.decimation(8_000_000, 5_000_000.0))
        assertEquals(57, PlutoDdc.decimation(8_000_000, 35_000.0))
        // 20 kS/s would give 100: limited so that zynqrx still gets 100 kS/s.
        assertEquals(80, PlutoDdc.decimation(8_000_000, 20_000.0))
        assertEquals(100_000.0, PlutoDdc.outputRateHz(8_000_000, 80), 0.0)
        assertEquals(1_000, PlutoDdc.decimation(122_880_000, 1_000.0))
        assertThrows(IllegalArgumentException::class.java) { PlutoDdc.decimation(0, 250_000.0) }
        assertThrows(IllegalArgumentException::class.java) { PlutoDdc.decimation(8_000_000, 0.0) }
    }

    @Test fun `buffer holds about 20 ms of decimated samples with a 4096 minimum`() {
        // 10 000 rounded up to 4096 x 3.
        assertEquals(12_288, PlutoDdc.bufferSamples(500_000.0))
        // From 1 MS/s: 100 ms per IIOD request, fewer Wi-Fi round trips.
        assertEquals(401_408, PlutoDdc.bufferSamples(4_000_000.0))
        assertEquals(102_400, PlutoDdc.bufferSamples(1_000_000.0))
        assertEquals(4_096, PlutoDdc.bufferSamples(100_000.0))
    }

    @Test fun `buffer sizes are multiples of 4096 samples, Tezuka DMA returns zeros otherwise`() {
        // 333 kS/s gave 6 667 samples (zeros on iOS); D=3 at 10,656 MS/s gave 355 200 (21/10, no frames).
        assertEquals(8_192, PlutoDdc.bufferSamples(333_333.0))
        assertEquals(356_352, PlutoDdc.bufferSamples(3_552_000.0))
        listOf(100_000.0, 264_000.0, 266_667.0, 500_000.0, 1_000_000.0, 1_333_333.0, 2_131_200.0, 3_200_000.0)
            .forEach { assertEquals(0, PlutoDdc.bufferSamples(it) % PlutoDdc.BUFFER_ALIGN_SAMPLES) }
        assertEquals(4_096, PlutoDdc.alignBufferSamples(4_096))
        assertEquals(8_192, PlutoDdc.alignBufferSamples(4_097))
        // Path without DDC: 2,2 MS/s / 8 = 275 000 -> 278 528.
        assertEquals(278_528, IiodProtocol.bufferSamples(2_200_000L))
        assertEquals(262_144, IiodProtocol.bufferSamples(1_000_000L))
        assertEquals(1_048_576, IiodProtocol.bufferSamples(61_440_000L))
    }

    @Test fun `cs16 is used below 1 MS per s`() {
        assertEquals(IqSampleFormat.CS16, PlutoDdc.sampleFormat(500_000.0, IqSampleFormat.TEZUKA_CS8))
        assertEquals(IqSampleFormat.TEZUKA_CS8, PlutoDdc.sampleFormat(1_000_000.0, IqSampleFormat.TEZUKA_CS8))
        assertEquals(IqSampleFormat.TEZUKA_CS8, PlutoDdc.sampleFormat(4_000_000.0, IqSampleFormat.TEZUKA_CS8))
    }

    @Test fun `direct_reg_access commands always address the AXI register 0x800000BC`() {
        assertEquals(0x800000BCL, PlutoDdc.ROUTE_REGISTER)
        assertEquals("0x800000BC", PlutoDdc.registerAddressCommand(PlutoDdc.ROUTE_REGISTER))
        assertEquals("0x800000BC 0x1", PlutoDdc.registerWriteCommand(PlutoDdc.ROUTE_REGISTER, 1))
        assertEquals("0x800000BC 0xA5", PlutoDdc.registerWriteCommand(PlutoDdc.ROUTE_REGISTER,
            PlutoDdc.routeValue(0xA4, true)))
        assertEquals("0x800000BC 0xA4", PlutoDdc.registerWriteCommand(PlutoDdc.ROUTE_REGISTER,
            PlutoDdc.routeValue(0xA5, false)))
    }

    @Test fun `an address without bit 31 would hit an AD9361 SPI register and is refused`() {
        assertThrows(IllegalArgumentException::class.java) { PlutoDdc.registerAddressCommand(0xBC) }
        assertThrows(IllegalArgumentException::class.java) { PlutoDdc.registerWriteCommand(0xBC, 1) }
        assertThrows(IllegalArgumentException::class.java) { PlutoDdc.registerWriteCommand(0x1_800000BCL, 1) }
        assertThrows(IllegalArgumentException::class.java) {
            PlutoDdc.registerWriteCommand(PlutoDdc.ROUTE_REGISTER, 0x1_0000_0000L)
        }
    }

    @Test fun `route bit 0 is changed alone`() {
        assertEquals(0xFFFF_FFFFL, PlutoDdc.routeValue(0xFFFF_FFFEL, true))
        assertEquals(0xFFFF_FFFEL, PlutoDdc.routeValue(0xFFFF_FFFFL, false))
        assertEquals(1L, PlutoDdc.routeValue(1, true))
        assertEquals(0L, PlutoDdc.routeValue(0, false))
    }

    @Test fun `register values are read as the kernel prints them`() {
        assertEquals(0x1L, PlutoDdc.parseRegisterValue("0x1\n"))
        assertEquals(0x800000BCL, PlutoDdc.parseRegisterValue("0x800000BC"))
        assertEquals(0xABCDL, PlutoDdc.parseRegisterValue("0xabcd"))
        assertEquals(17L, PlutoDdc.parseRegisterValue("17"))
        assertEquals(1L, PlutoDdc.parseRegisterValue("0x1\n\u0000"))
        assertEquals(0x800000BCL, PlutoDdc.parseRegisterValue("0x800000BC\u0000"))
        assertThrows(java.io.IOException::class.java) { PlutoDdc.parseRegisterValue("bad") }
    }

    @Test fun `iiod debug attribute commands follow the libiio text protocol`() {
        assertEquals("WRITE iio:device4 DEBUG direct_reg_access 10\r\n",
            IiodProtocol.debugWriteCommand("iio:device4", PlutoDdc.DIRECT_REG_ACCESS, 10))
        assertEquals("READ iio:device4 DEBUG direct_reg_access\r\n",
            IiodProtocol.debugReadCommand("iio:device4", PlutoDdc.DIRECT_REG_ACCESS))
    }

    @Test fun `design request carries the decimation`() {
        assertEquals("{\"frequency\":0.0,\"decimation\":16,\"transition_bandwidth\":0.1,\"passband_ripple\":0.01," +
            "\"stopband_attenuation_db\":60.0,\"stopband_one_over_f\":true}", PlutoDdc.designRequestJson(16))
    }

    @Test fun `config gives the applied decimation and output rate`() {
        val config = PlutoDdc.parseConfig("{\"frequency\": 0.0, \"decimation\": 16, " +
            "\"output_sampling_frequency\": 500000.0, \"taps\": [1, 2]}")
        assertEquals(16, config.decimation)
        assertEquals(500_000.0, config.outputSamplingFrequencyHz!!, 0.0)
        val partial = PlutoDdc.parseConfig("{\"decimation\":8}")
        assertEquals(8, partial.decimation)
        assertNull(partial.outputSamplingFrequencyHz)
        assertNull(PlutoDdc.parseConfig("{}").decimation)
    }

    @Test fun `http responses are parsed with length or chunks`() {
        val plain = PlutoDdc.parseHttpResponse(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" +
            "Content-Length: 16\r\n\r\n{\"decimation\":8}").toByteArray())
        assertEquals(200, plain.status)
        assertEquals("{\"decimation\":8}", plain.body)
        val chunked = PlutoDdc.parseHttpResponse(("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n" +
            "5\r\n{\"dec\r\nb\r\nimation\":8}\r\n0\r\n\r\n").toByteArray())
        assertEquals("{\"decimation\":8}", chunked.body)
        assertEquals(422, PlutoDdc.parseHttpResponse("HTTP/1.0 422 Unprocessable\r\n\r\n".toByteArray()).status)
    }

    @Test fun `iiod attribute values end with a NUL byte`() {
        assertEquals(2_199_999L, PlutoDdc.parseSampleRate("2199999\u0000"))
        assertEquals(8_000_000L, PlutoDdc.parseSampleRate("8000000\n"))
        assertNull(PlutoDdc.parseSampleRate("abc\u0000"))
    }

    @Test fun `tx clock is 32 times the tx symbol rate`() {
        assertEquals(8_000_000L, PlutoDdc.expectedTxClockHz(250_000))
        assertEquals(2_112_000L, PlutoDdc.expectedTxClockHz(66_000))
        assertEquals(48_000_000L, PlutoDdc.expectedTxClockHz(1_500_000))
        assertTrue(PlutoDdc.clockMatches(2_199_999, 2_200_000))
        assertFalse(PlutoDdc.clockMatches(8_000_000, 2_112_000))
    }

    @Test fun `full duplex only when the DDC fits the tx clock`() {
        // TX 66 kS/s (2,112 MS/s): own return at 66 kS/s -> D=8, 264 kS/s (4 samples per symbol).
        assertEquals(8, PlutoDdc.decimation(2_112_000, 66_000.0))
        // TX 125 kS/s (4 MS/s), own return -> D=8, 500 kS/s.
        assertEquals(8, PlutoDdc.decimation(4_000_000, 125_000.0))
        // 2,112 MS/s, RX 250 kS/s -> D=2 (4,2 samples per symbol); RX 500 kS/s -> 2 samples per symbol fallback.
        assertEquals(2, PlutoDdc.decimation(2_112_000, 250_000.0))
        assertEquals(2, PlutoDdc.decimation(2_112_000, 500_000.0))
        // RX 1000/1500 kS/s cannot fit 2,112 MS/s: RX suspended during TX.
        assertNull(PlutoDdc.decimation(2_112_000, 1_000_000.0))
        assertNull(PlutoDdc.decimation(2_112_000, 1_500_000.0))
        // RX 35 kS/s at 2,112 MS/s -> D=15 (140,8 kS/s).
        assertEquals(15, PlutoDdc.decimation(2_112_000, 35_000.0))
        // Very low TX clock (20 kS/s -> 640 kS/s) and RX 333 kS/s: no DDC.
        assertNull(PlutoDdc.decimation(PlutoDdc.expectedTxClockHz(20_000), 333_000.0))
    }

    @Test fun `the retry clock outside TX always fits the DDC`() {
        // 2,112 MS/s left by a 66 kS/s TX, beacon 1500 kS/s: D < 2, retry at 12 MS/s -> D=4.
        assertNull(PlutoDdc.decimation(2_112_000, 1_500_000.0))
        assertEquals(12_000_000L, PlutoDdc.ddcRetryClockHz(1_500_000.0))
        assertEquals(4, PlutoDdc.decimation(PlutoDdc.ddcRetryClockHz(1_500_000.0), 1_500_000.0))
        assertEquals(PlutoDdc.MAX_CLOCK_HZ, PlutoDdc.ddcRetryClockHz(10_000_000.0))
        listOf(20_000.0, 66_000.0, 125_000.0, 333_000.0, 1_000_000.0, 1_500_000.0, 2_000_000.0, 4_000_000.0, 7_000_000.0)
            .forEach { sr -> assertNotNull(PlutoDdc.decimation(PlutoDdc.ddcRetryClockHz(sr), sr)) }
    }

    @Test fun `high input clocks keep the IQ stream within the Wi-Fi throughput`() {
        // Beacon 1500 kS/s with the 12 MS/s clock left by the Pluto zynqrx: 2 samples per symbol, 3 MS/s.
        assertEquals(4, PlutoDdc.decimation(12_000_000, 1_500_000.0))
        // 1000 kS/s at 12 MS/s: 4 samples per symbol would be 4 MS/s -> 2 samples per symbol, D=6.
        assertEquals(6, PlutoDdc.decimation(12_000_000, 1_000_000.0))
        // 500 kS/s at 12 MS/s: 4 samples per symbol = 2 MS/s, kept.
        assertEquals(6, PlutoDdc.decimation(12_000_000, 500_000.0))
    }

    @Test fun `signalled roll-off is adopted once when it differs from the filter`() {
        assertEquals(0.35, IiodProtocol.nativeRollOffToAdopt(2, 0.35f, 0.20)!!, 1e-6)
        assertNull(IiodProtocol.nativeRollOffToAdopt(2, 0.20f, 0.20))
        // Assumed or measured values are not signalled: kept.
        assertNull(IiodProtocol.nativeRollOffToAdopt(0, 0.35f, 0.20))
        assertNull(IiodProtocol.nativeRollOffToAdopt(1, 0.25f, 0.20))
    }

    @Test fun `a closing session cannot clear the route a newer session has taken`() {
        // Simulated register bit 0 and the two sessions of a quick retune.
        var routeBit = 0L
        fun enable(): Long { routeBit = PlutoDdc.routeValue(routeBit, true); return PlutoDdc.routeOwner.incrementAndGet() }
        fun release(session: Long) {
            if (PlutoDdc.mayClearRoute(session, PlutoDdc.routeOwner.get())) routeBit = PlutoDdc.routeValue(routeBit, false)
        }
        val old = enable()
        val new = enable()          // next tune opens before the old one has closed
        release(old)                // late cleanup of the old session (the 18:00 failure)
        assertEquals(1L, routeBit)  // the new session keeps its route
        release(new)
        assertEquals(0L, routeBit)  // the last session to close clears it
        assertFalse(PlutoDdc.mayClearRoute(0L, 0L))
    }
}
