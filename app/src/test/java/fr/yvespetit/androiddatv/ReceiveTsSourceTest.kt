package fr.yvespetit.androiddatv

import org.junit.Assert.*
import org.junit.Test

class ReceiveTsSourceTest {
    @Test fun `reconnection or reboot redoes the full init unless transmitting`() {
        val longmynd = ReceiveTsSource.LONGMYND
        assertEquals(MqttConnectInit.FULL, mqttConnectInitialization(false, false, true, longmynd, false))
        assertEquals(MqttConnectInit.FULL, mqttConnectInitialization(false, true, false, longmynd, false))
        assertEquals(MqttConnectInit.FULL, mqttConnectInitialization(false, false, true, ReceiveTsSource.ZYNQRX_EXTERNAL, false))
        assertEquals(MqttConnectInit.SDR_ONLY, mqttConnectInitialization(false, false, true, ReceiveTsSource.ZYNQRX, false))
        assertEquals(MqttConnectInit.NONE, mqttConnectInitialization(false, true, true, longmynd, true))
        assertEquals(MqttConnectInit.NONE, mqttConnectInitialization(false, false, false, longmynd, false))
        assertEquals(MqttConnectInit.FULL, mqttConnectInitialization(true, false, false, longmynd, false))
    }
    @Test fun `subscriptions listen only to the selected receiver`() {
        assertTrue(receiverTelemetrySubscriptions(ReceiveTsSource.ZYNQRX).isEmpty())
        assertEquals(5, receiverTelemetrySubscriptions(ReceiveTsSource.LONGMYND).size)
        assertTrue(receiverTelemetrySubscriptions(ReceiveTsSource.LONGMYND).all { it.startsWith("dt/longmynd/") })
        assertEquals(5, receiverTelemetrySubscriptions(ReceiveTsSource.ZYNQRX_EXTERNAL).size)
        assertTrue(receiverTelemetrySubscriptions(ReceiveTsSource.ZYNQRX_EXTERNAL).all { it.startsWith("dt/zynqrx/") })
    }
    @Test fun `three exclusive choices retain the existing internal zynq identifier`() {
        assertEquals(3, ReceiveTsSource.entries.size)
        assertEquals(ReceiveTsSource.LONGMYND, ReceiveTsSource.fromSaved(null))
        assertEquals(ReceiveTsSource.LONGMYND, ReceiveTsSource.fromSaved("invalid"))
        ReceiveTsSource.entries.forEach { assertEquals(it, ReceiveTsSource.fromSaved(it.name)) }
        assertNull(ReceiveTsSource.ZYNQRX.mqttRoot)
    }

    @Test fun `process startup follows the selected receiver`() {
        assertEquals("cmd/pluto/F4HSL/system/longmynd" to "on", ReceiveTsSource.LONGMYND.startCommand("F4HSL"))
        assertEquals("cmd/zynqrx/process" to "start", ReceiveTsSource.ZYNQRX_EXTERNAL.startCommand("F4HSL"))
        assertEquals("cmd/zynqrx/process" to "stop", ReceiveTsSource.ZYNQRX_EXTERNAL.stopCommand("F4HSL"))
        assertEquals("cmd/pluto/F4HSL/system/longmynd" to "off", ReceiveTsSource.LONGMYND.stopCommand("F4HSL"))
        assertNull(ReceiveTsSource.ZYNQRX.stopCommand("F4HSL"))
        assertNull(ReceiveTsSource.ZYNQRX.startCommand("F4HSL"))
    }

    @Test fun `all receiver commands use only the selected mqtt namespace`() {
        listOf("sr", "frequency", "tsip", "swport", "polar").forEach { suffix ->
            assertEquals("cmd/longmynd/$suffix", receiverCommandTopic("cmd/longmynd/$suffix", ReceiveTsSource.LONGMYND))
            assertEquals("cmd/zynqrx/$suffix", receiverCommandTopic("cmd/longmynd/$suffix", ReceiveTsSource.ZYNQRX_EXTERNAL))
            assertNull(receiverCommandTopic("cmd/longmynd/$suffix", ReceiveTsSource.ZYNQRX))
        }
        ReceiveTsSource.entries.forEach { source ->
            assertEquals("cmd/pluto/F4HSL/tx/gain", receiverCommandTopic("cmd/pluto/F4HSL/tx/gain", source))
        }
    }

    @Test fun `inactive receiver telemetry cannot alter selected tuner metrics`() {
        listOf("mer", "fec", "modulation", "rx_state", "short_frame").forEach { suffix ->
            val lm = "dt/longmynd/$suffix"
            val zynq = "dt/zynqrx/$suffix"
            assertEquals(lm, receiverTelemetryTopic(lm, ReceiveTsSource.LONGMYND))
            assertNull(receiverTelemetryTopic(zynq, ReceiveTsSource.LONGMYND))
            assertEquals(lm, receiverTelemetryTopic(zynq, ReceiveTsSource.ZYNQRX_EXTERNAL))
            assertNull(receiverTelemetryTopic(lm, ReceiveTsSource.ZYNQRX_EXTERNAL))
            assertNull(receiverTelemetryTopic(lm, ReceiveTsSource.ZYNQRX))
            assertNull(receiverTelemetryTopic(zynq, ReceiveTsSource.ZYNQRX))
        }
    }

    @Test fun `initialization stops every other remote receiver without starting it`() {
        ReceiveTsSource.entries.forEach { selected ->
            val commands = receiverStopCommands(selected, "OTHER")
            assertTrue(commands.all { it.second == if (it.first == "cmd/zynqrx/process") "stop" else "off" })
            selected.startCommand("OTHER")?.let { active -> assertFalse(commands.any { it.first == active.first }) }
        }
        assertEquals(2, receiverStopCommands(ReceiveTsSource.ZYNQRX, "F4HSL").size)
        assertEquals(listOf("cmd/zynqrx/process" to "stop"), receiverStopCommands(ReceiveTsSource.LONGMYND, "F4HSL"))
        assertEquals(listOf("cmd/pluto/OTHER/system/longmynd" to "off"), receiverStopCommands(ReceiveTsSource.ZYNQRX_EXTERNAL, "OTHER"))
    }

    @Test fun `internal zynq status shows the fpga decimation and output rate`() {
        assertEquals("ZynqRx DDC D=16 · 500,0 kS/s", zynqStreamLabel(16, 500_000))
        assertEquals("ZynqRx CS8", zynqStreamLabel(null, 2_200_000))
    }

    @Test fun `internal zynq uses the lnb offset setting like longmynd`() {
        assertEquals(743_325_000L, zynqIntermediateFrequencyHz(10_493_275, 9_749_950))
        assertEquals(741_550_000L, zynqIntermediateFrequencyHz(10_491_500, 9_749_950))
        assertEquals(741_500_000L, zynqIntermediateFrequencyHz(10_491_500, 9_750_000))
    }

    @Test fun `busy rx status names the actual holder`() {
        assertEquals("RX occupée par zynqrx du Pluto", busyStatus(plutoZynqrxStopped = false))
        assertTrue(busyStatus(plutoZynqrxStopped = true).startsWith("Buffer RX iiod déjà ouvert"))
    }

    @Test fun `only internal zynq tolerates longer ts gaps before restarting the decoders`() {
        assertEquals(3_000_000_000L, tsRestartGapNanos(ReceiveTsSource.ZYNQRX))
        assertEquals(750_000_000L, tsRestartGapNanos(ReceiveTsSource.LONGMYND))
        assertEquals(750_000_000L, tsRestartGapNanos(ReceiveTsSource.ZYNQRX_EXTERNAL))
        // low symbol rates: at least four normal QPSK frame durations between bursts
        assertEquals(2_017_090_909L, tsRestartGapNanos(ReceiveTsSource.ZYNQRX_EXTERNAL, 66))
        assertEquals(750_000_000L, tsRestartGapNanos(ReceiveTsSource.LONGMYND, 250))
        assertEquals(3_000_000_000L, tsRestartGapNanos(ReceiveTsSource.ZYNQRX, 66))
        assertEquals(4_034_181_818L, tsRestartGapNanos(ReceiveTsSource.ZYNQRX, 33))
    }

    @Test fun `a lost iiod stream is retried a few times while the tune is active`() {
        val lost = java.io.IOException("Connection reset")
        assertTrue(shouldRetryLostStream(lost, 0, active = true))
        assertTrue(shouldRetryLostStream(lost, LOST_STREAM_RETRIES - 1, active = true))
        assertFalse(shouldRetryLostStream(lost, LOST_STREAM_RETRIES, active = true))
        // A retune or stop cancelled the token: no retry.
        assertFalse(shouldRetryLostStream(lost, 0, active = false))
        // EBUSY keeps its own retry, which stops the Pluto zynqrx first.
        assertFalse(shouldRetryLostStream(fr.yvespetit.dvbs2rx.iio.IiodBusyException("busy"), 0, active = true))
        assertFalse(shouldRetryLostStream(IllegalStateException("bug"), 0, active = true))
    }

    @Test fun `lock flags are shown compactly`() {
        assertEquals("PTF", zynqLockLabel(7))
        assertEquals("-T-+pilotes", zynqLockLabel(10))
        assertEquals("---", zynqLockLabel(0))
    }
}
