package fr.yvespetit.androiddatv

import org.junit.Assert.*
import org.junit.Test

class SdrSettingsCommandsTest {
    private val settings = SdrSettings()
    @Test fun lnbPortDefaultsToBAndInvalidSavedValuesFallBackToB() {
        assertEquals(LongmyndLnbPort.B, settings.lnbPort)
        assertEquals(LongmyndLnbPort.B, LongmyndLnbPort.fromSaved(null))
        assertEquals(LongmyndLnbPort.B, LongmyndLnbPort.fromSaved("invalid"))
        LongmyndLnbPort.entries.forEach { assertEquals(it,LongmyndLnbPort.fromSaved(it.name)) }
    }
    @Test fun choosingLnbPortOnlySendsTheLongmyndSwitchCommand() {
        assertEquals(listOf("cmd/longmynd/swport" to "0"),
            sdrSettingCommands(SdrSettingField.LnbPort,settings,settings.copy(lnbPort = LongmyndLnbPort.A)))
        assertEquals(listOf("cmd/longmynd/swport" to "1"),
            sdrSettingCommands(SdrSettingField.LnbPort,settings.copy(lnbPort = LongmyndLnbPort.A),settings))
    }
    @Test fun rebootSendsTezukaTopicFirstThenLegacyPerCallTopic() {
        assertEquals(listOf("cmd/system/reboot" to "reboot","cmd/pluto/F5ABC/system/reboot" to "1"),
            sdrRebootCommands("F5ABC"))
    }
    @Test fun defaultTsDestinationTracksBrokerAndMigratesOldDefault() {
        assertTrue(tsDestinationFollowsSdr("192.168.1.125:8282","192.168.1.56",null))
        assertEquals("192.168.1.56:8282",tsDestinationForSdr("192.168.1.56","192.168.1.125:8282",true))
        assertEquals("192.168.1.57:8282",tsDestinationForSdr("192.168.1.57","192.168.1.56:8282",true))
    }
    @Test fun customTsAddressAndPortArePreserved() {
        assertFalse(tsDestinationFollowsSdr("192.168.1.20:1234","192.168.1.56",null))
        assertFalse(tsDestinationFollowsSdr("192.168.1.125:8282","192.168.1.56",false))
        assertEquals("192.168.1.20:1234",tsDestinationForSdr("192.168.1.56","192.168.1.20:1234",false))
    }
    @Test fun textDraftsUseIosUnitsAndValidation() {
        assertEquals(9749950,parseSdrDraft(SdrSettingField.LnbOffset,"9749,950",settings).getOrThrow().lnbOffsetKHz)
        assertEquals("F4HSL/P",parseSdrDraft(SdrSettingField.Callsign," f4hsl/p ",settings).getOrThrow().callsign)
        assertTrue(parseSdrDraft(SdrSettingField.Callsign,"F4HSL/",settings).isFailure)
        assertTrue(parseSdrDraft(SdrSettingField.LnbOffset,"NaN",settings).isFailure)
        assertTrue(parseSdrDraft(SdrSettingField.Watchdog,"0",settings).isFailure)
        assertTrue(parseSdrDraft(SdrSettingField.Watchdog,"1441",settings).isFailure)
        assertTrue(parseSdrDraft(SdrSettingField.Temperature,"151",settings).isFailure)
        assertEquals(0,parseSdrDraft(SdrSettingField.Temperature,"0",settings).getOrThrow().paTemperatureSetpoint)
    }
    @Test fun ipDraftsAcceptUnicastAndMulticastButRejectInvalidInputs() {
        assertEquals("192.168.1.78",parseSdrDraft(SdrSettingField.LongmyndAddress,"192.168.1.78",settings).getOrThrow().longmyndTsAddress)
        assertTrue(parseSdrDraft(SdrSettingField.LongmyndAddress,"230.10.0.1",settings).isSuccess)
        listOf("192.168.1.256","192.168.01.78","0.0.0.0","255.255.255.255","192.168.1").forEach {
            assertTrue(it,parseSdrDraft(SdrSettingField.Address,it,settings).isFailure)
        }
    }
    @Test fun individualEmissionCommandsNeverPublishGainFrequencyOrPtt() {
        assertEquals(listOf("cmd/pluto/F4HSL/tx/dvbs2/sr" to "333000"),sdrSettingCommands(SdrSettingField.SymbolRate,settings,settings.copy(symbolRate = 333000)))
        assertEquals(listOf("cmd/pluto/F4HSL/tx/dvbs2/pilots" to "1"),sdrSettingCommands(SdrSettingField.Pilots,settings,settings.copy(pilotsEnabled = true)))
        assertTrue(sdrSettingCommands(SdrSettingField.Callsign,settings,settings.copy(callsign = "OTHER")).isEmpty())
        assertTrue(sdrSettingCommands(SdrSettingField.Arduino,settings,settings.copy(arduinoPresent = false)).isEmpty())
    }
    @Test fun modulationAndFrameAdjustFecBeforeTheirOwnCommand() {
        val previous = settings.copy(fec = "910")
        assertEquals(listOf("cmd/pluto/F4HSL/tx/dvbs2/fec" to "89","cmd/pluto/F4HSL/tx/dvbs2/frame" to "short"),
            sdrSettingCommands(SdrSettingField.Frame,previous,previous.copy(frame = "short",fec = "89")))
        assertEquals(listOf("cmd/pluto/F4HSL/tx/dvbs2/fec" to "56","cmd/pluto/F4HSL/tx/dvbs2/constel" to "8psk"),
            sdrSettingCommands(SdrSettingField.Modulation,settings.copy(fec = "14"),settings.copy(modulation = "8psk",fec = "56")))
    }
    @Test fun longmyndAndArduinoUseSameTopicsAsIos() {
        assertEquals(listOf("cmd/longmynd/frequency" to "749050"),sdrSettingCommands(SdrSettingField.LnbOffset,settings,settings))
        assertEquals(listOf("cmd/longmynd/tsip" to "230.10.0.1"),sdrSettingCommands(SdrSettingField.LongmyndAddress,settings,settings))
        assertEquals(listOf("arduino/watchdog" to "15"),sdrSettingCommands(SdrSettingField.Watchdog,settings,settings))
        assertEquals(listOf("arduino/pa/temp" to "45"),sdrSettingCommands(SdrSettingField.Temperature,settings,settings))
    }
}
