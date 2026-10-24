package fr.yvespetit.androiddatv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TransmissionSettingsTest {
    @Test
    fun `uses requested cadence and scrolling banner defaults`() {
        val settings = TransmissionSettings()
        assertEquals(20, settings.videoFrameRate)
        assertTrue(settings.bannerEnabled)
        assertEquals("test android-datv by F4HSL", settings.bannerText)
        assertFalse(settings.encodingSettings.bannerEnabled)
        assertEquals("", settings.encodingSettings.bannerText)
    }

    @Test
    fun `computes the same advised TS margin as the iOS project`() {
        val settings = TransmissionSettings(
            videoBitrateKbps = 1_500,
            audioBitrateKbps = 24,
            transportBitrateBps = 2_000_000,
        )

        assertEquals(1_773, settings.minimumTransportBitrateKbps)
        assertTrue(settings.hasSufficientTransportBitrate)
        assertFalse(settings.copy(transportBitrateBps = 1_700_000).hasSufficientTransportBitrate)
    }

    @Test
    fun `resolves known presets and safely falls back to HD`() {
        assertEquals(352, TransmissionSettings(resolutionLabel = "1/2 SD").preset.width)
        assertEquals(1_280, TransmissionSettings(resolutionLabel = "inconnue").preset.width)
    }
}
