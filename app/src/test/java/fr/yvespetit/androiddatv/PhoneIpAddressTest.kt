package fr.yvespetit.androiddatv

import org.junit.Assert.*
import org.junit.Test

class PhoneIpAddressTest {
    @Test fun newAndLegacyDefaultsUsePhone() {
        assertTrue(automaticLongmyndAddress(null, null))
        assertTrue(automaticLongmyndAddress("230.10.0.1", null))
        assertEquals("192.168.1.78", resolveLongmyndAddress(null, true, "192.168.1.78"))
    }
    @Test fun customAddressSurvives() {
        assertFalse(automaticLongmyndAddress("192.168.1.42", null))
        assertFalse(automaticLongmyndAddress("230.10.0.1", false))
        assertEquals("192.168.1.42", resolveLongmyndAddress("192.168.1.42", false, "192.168.1.78"))
    }
    @Test fun automaticAddressFollowsDhcpAndKeepsFallbackOffline() {
        assertEquals("192.168.1.79", resolveLongmyndAddress("192.168.1.78", true, "192.168.1.79"))
        assertEquals("192.168.1.78", resolveLongmyndAddress("192.168.1.78", true, null))
        assertEquals("230.10.0.1", resolveLongmyndAddress(null, true, null))
    }
}
