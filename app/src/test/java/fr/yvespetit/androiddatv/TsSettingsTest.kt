package fr.yvespetit.androiddatv

import org.junit.Assert.*
import org.junit.Test

class TsSettingsTest {
    @Test fun `MQTT video proposal matches iOS seventy percent on ten kbit grid`() {
        assertEquals(290,proposedVideoBitrateKbps(413666))
        assertEquals(1400,proposedVideoBitrateKbps(2000000))
        assertEquals(40,proposedVideoBitrateKbps(10000))
        assertEquals(20000,proposedVideoBitrateKbps(50000000))
    }
    @Test fun `live banner changes preserve the encoding configuration`() {
        val original = TransmissionSettings()
        val changed = original.copy(bannerEnabled = true,bannerText = "F4HSL",bannerCrossingDuration = 20)
        assertEquals(original.encodingSettings,changed.encodingSettings)
        assertNotEquals(original.encodingSettings,original.copy(antiDriftSafetyMarginMilliseconds = 600).encodingSettings)
        assertNotEquals(original.encodingSettings,original.copy(videoBurstConstraint = VideoBurstConstraint.High).encodingSettings)
    }
    @Test fun `anti drift threshold follows PTS PCR and safety margin`() {
        assertEquals(0,TransmissionSettings().antiDriftSafetyMarginMilliseconds)
        assertEquals(1500,TransmissionSettings().antiDriftQueueThresholdMilliseconds)
        assertEquals(900,TransmissionSettings(antiDriftSafetyMarginMilliseconds = 600).antiDriftQueueThresholdMilliseconds)
        assertEquals(1500,TransmissionSettings(antiDriftSafetyMarginMilliseconds = 0).antiDriftQueueThresholdMilliseconds)
        assertEquals(0,TransmissionSettings(antiDriftSafetyMarginMilliseconds = 3000).antiDriftQueueThresholdMilliseconds)
    }
    @Test fun `banner travels one screen width in chosen duration irrespective of frame rate`() {
        assertEquals(1280f,bannerPosition(1280f,200f,0.0,10),.001f)
        assertEquals(640f,bannerPosition(1280f,200f,5.0,10),.001f)
        assertEquals(0f,bannerPosition(1280f,200f,10.0,10),.001f)
        assertEquals(640f,bannerPosition(1280f,200f,10.0,20),.001f)
        assertEquals(1280f,bannerPosition(1280f,200f,Double.NaN,10),.001f)
    }
    @Test fun `banner is one line capped at 300 characters`() {
        assertEquals("F4HSL test DATV",ScrollingBannerSettings(text = " F4HSL\n test\tDATV ").singleLineText)
        assertEquals(300,ScrollingBannerSettings(text = "a".repeat(400)).singleLineText.length)
    }
    @Test fun `audio options depend on actual AAC encoder capabilities`() {
        val codec = AudioCodecCapability("aac","audio/mp4a-latm",true,"Matériel",listOf(24000),"16000–64000",16000,64000,1)
        val device = DeviceCapabilities("test","test","16",36,emptyList(),emptyList(),listOf(codec),NetworkCapability(true,false,false),emptyList())
        assertEquals(listOf(16,24,32,48,64),supportedTsAudioBitrates(device,24000))
        assertTrue(supportedTsAudioBitrates(device,48000).isEmpty())
        assertTrue(supportedTsAudioBitrates(null,24000).isEmpty())
    }
}
