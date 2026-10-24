package fr.yvespetit.androiddatv

import android.content.SharedPreferences
import java.lang.reflect.Proxy
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SdrSettingsTest {
    @Test
    fun `lnb selection persists between loads without changing other settings`() {
        val values = mutableMapOf<String, Any>()
        val preferences = preferences(values)
        assertEquals(LongmyndLnbPort.B, preferences.loadSdrSettings().lnbPort)
        LongmyndLnbPort.entries.forEach { port ->
            val settings = SdrSettings(lnbPort = port, callsign = "F4HSL/P", lnbOffsetKHz = 9_750_000)
            preferences.saveSdrSettings(settings)
            assertEquals(settings, preferences.loadSdrSettings())
            assertEquals(port.name, values["sdr_lnb_port"])
        }
        values["sdr_lnb_port"] = "invalid"
        assertEquals(LongmyndLnbPort.B, preferences.loadSdrSettings().lnbPort)
    }

    private fun preferences(values: MutableMap<String, Any>): SharedPreferences {
        val editorType = SharedPreferences.Editor::class.java
        val editor = Proxy.newProxyInstance(editorType.classLoader, arrayOf(editorType)) { proxy, method, args ->
            when (method.name) {
                "putString", "putInt", "putBoolean" -> {
                    values[args[0] as String] = checkNotNull(args[1])
                    proxy
                }
                "apply" -> null
                else -> error("Unexpected editor call: ${method.name}")
            }
        } as SharedPreferences.Editor
        val type = SharedPreferences::class.java
        return Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args ->
            when (method.name) {
                "edit" -> editor
                "contains" -> values.containsKey(args[0])
                "getString", "getInt", "getBoolean" -> values[args[0]] ?: args[1]
                else -> error("Unexpected preference call: ${method.name}")
            }
        } as SharedPreferences
    }

    @Test
    fun `uses the same safe RF defaults as iOS`() {
        val settings = SdrSettings()

        assertTrue(settings.transmitFrequencyKHz == 2_407_250)
        assertTrue(settings.gainDb == -30)
        assertFalse(settings.arduinoPresent)
    }

    @Test
    fun `matches the iOS modulation and frame FEC restrictions`() {
        assertTrue("14" in SdrSettings.allowedFecs("qpsk", "long"))
        assertFalse("14" in SdrSettings.allowedFecs("8psk", "long"))
        assertFalse("910" in SdrSettings.allowedFecs("16apsk", "short"))
        assertTrue("910" in SdrSettings.allowedFecs("16apsk", "long"))
    }

    @Test
    fun `rounds BATC narrow and wide signals on the same grids as iOS`() {
        assertEquals(
            BatcTuneSelection(10_495_125, 250),
            SdrSettings.batcTuneSelection(10_495.123, 250),
        )
        assertEquals(
            BatcTuneSelection(10_495_125, 1_500),
            SdrSettings.batcTuneSelection(10_495.113, 1_500),
        )
    }

    @Test
    fun `rejects an unsupported BATC signal`() {
        assertNull(SdrSettings.batcTuneSelection(10_495.0, 42))
        assertNull(SdrSettings.batcTuneSelection(10_500.0, 250))
        assertNull(SdrSettings.batcTuneSelection(Double.NaN, 250))
    }

    @Test fun `manual rx stepper moves by exactly 1 kHz without the BATC grid`() {
        assertEquals(10_491_526, SdrSettings.steppedReceiveFrequencyKHz(10_491_525, 1))
        assertEquals(10_491_524, SdrSettings.steppedReceiveFrequencyKHz(10_491_525, -1))
        val first = SdrSettings.receiveFrequencyRangeKHz.first
        val last = SdrSettings.receiveFrequencyRangeKHz.last
        assertEquals(first, SdrSettings.steppedReceiveFrequencyKHz(first, -1))
        assertEquals(last, SdrSettings.steppedReceiveFrequencyKHz(last, 1))
        assertEquals(BatcTuneSelection(10_493_276, 66), SdrSettings.manualTuneSelection(10_493_276, 66))
        assertNull(SdrSettings.manualTuneSelection(first - 1, 66))
        assertNull(SdrSettings.manualTuneSelection(10_493_276, 42))
        // A BATC click is still snapped to its grid.
        assertEquals(10_493_275, SdrSettings.batcTuneSelection(10_493.276, 66)!!.frequencyKHz)
    }
}
