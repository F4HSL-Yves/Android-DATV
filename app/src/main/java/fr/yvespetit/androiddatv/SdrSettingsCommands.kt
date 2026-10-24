package fr.yvespetit.androiddatv

import java.util.Locale
import kotlin.math.roundToInt

internal enum class SdrSettingField {
    Callsign, Address, Mode, Modulation, Fec, SymbolRate, Frame, Pilots, Arduino,
    LnbOffset, LnbPort, LongmyndAddress, Watchdog, Temperature,
}

/** Migrate the old automatically-created default, but preserve explicit TS destinations. */
internal fun tsDestinationFollowsSdr(saved: String?, broker: String, explicitPreference: Boolean?): Boolean =
    explicitPreference ?: (saved.isNullOrBlank() || saved.trim() == "$broker:8282" || saved.trim() == "${SdrSettings().brokerAddress}:8282")

internal fun tsDestinationForSdr(broker: String, destination: String?, followsSdr: Boolean): String =
    if(followsSdr || destination.isNullOrBlank()) "$broker:8282" else destination

/** Same individual command topics as iOS MQTTController, without touching TX gain/PTT. */
internal fun sdrSettingCommands(field: SdrSettingField, previous: SdrSettings, value: SdrSettings): List<Pair<String,String>> {
    val prefix = "cmd/pluto/${previous.callsign}/"
    return when(field) {
        SdrSettingField.Mode -> listOf(prefix + "tx/stream/mode" to value.transmissionMode)
        SdrSettingField.Modulation -> buildList {
            if(previous.fec != value.fec) add(prefix + "tx/dvbs2/fec" to value.fec)
            add(prefix + "tx/dvbs2/constel" to value.modulation)
        }
        SdrSettingField.Fec -> listOf(prefix + "tx/dvbs2/fec" to value.fec)
        SdrSettingField.SymbolRate -> listOf(prefix + "tx/dvbs2/sr" to value.symbolRate.toString())
        SdrSettingField.Frame -> buildList {
            if(previous.fec != value.fec) add(prefix + "tx/dvbs2/fec" to value.fec)
            add(prefix + "tx/dvbs2/frame" to value.frame)
        }
        SdrSettingField.Pilots -> listOf(prefix + "tx/dvbs2/pilots" to if(value.pilotsEnabled) "1" else "0")
        SdrSettingField.LnbOffset -> listOf("cmd/longmynd/frequency" to (value.receiveFrequencyKHz-value.lnbOffsetKHz).toString())
        SdrSettingField.LnbPort -> listOf(longmyndLnbPortCommand(value.lnbPort))
        SdrSettingField.LongmyndAddress -> listOf("cmd/longmynd/tsip" to value.longmyndTsAddress)
        SdrSettingField.Watchdog -> listOf("arduino/watchdog" to value.watchdogMinutes.toString())
        SdrSettingField.Temperature -> listOf("arduino/pa/temp" to value.paTemperatureSetpoint.toString())
        SdrSettingField.Callsign, SdrSettingField.Address, SdrSettingField.Arduino -> emptyList()
    }
}

/** Tezuka's api_controller.sh only handles cmd/system/reboot=reboot; the per-call topic stays for older firmwares. */
internal fun sdrRebootCommands(callsign: String): List<Pair<String, String>> = listOf(
    "cmd/system/reboot" to "reboot",
    "cmd/pluto/$callsign/system/reboot" to "1",
)

internal fun longmyndLnbPortCommand(port: LongmyndLnbPort): Pair<String, String> =
    "cmd/longmynd/swport" to port.mqttValue

internal fun parseSdrDraft(field: SdrSettingField, text: String, current: SdrSettings): Result<SdrSettings> = runCatching {
    val input = text.trim()
    when(field) {
        SdrSettingField.Callsign -> {
            val call = input.uppercase(Locale.ROOT)
            require(call.matches(Regex("[A-Z0-9][A-Z0-9/_-]{0,31}")) && !call.endsWith('/')) {
                "Call invalide (lettres, chiffres, /, - ou _, 32 caractères max)"
            }
            current.copy(callsign = call)
        }
        SdrSettingField.Address, SdrSettingField.LongmyndAddress -> {
            val octets = input.split('.')
            require(octets.size == 4 && octets.all { part -> part.isNotEmpty() && part.length <= 3 &&
                part.all { it in '0'..'9' } && (part == "0" || !part.startsWith('0')) && part.toInt() in 0..255 } &&
                input != "0.0.0.0" && input != "255.255.255.255") { "Adresse IP invalide" }
            if(field == SdrSettingField.Address) current.copy(brokerAddress = input) else current.copy(longmyndTsAddress = input)
        }
        SdrSettingField.LnbOffset -> {
            val mhz = input.replace(',','.').toDoubleOrNull()
            require(mhz != null && mhz.isFinite() && mhz in 9000.0..10000.0) { "Offset LNB hors plage (9000 à 10000 MHz)" }
            current.copy(lnbOffsetKHz = (mhz * 1000).roundToInt())
        }
        SdrSettingField.Watchdog -> {
            val minutes = input.toIntOrNull()
            require(minutes != null && minutes in 1..1440) { "Saisir une durée de 1 à 1440 minutes" }
            current.copy(watchdogMinutes = minutes)
        }
        SdrSettingField.Temperature -> {
            val celsius = input.toIntOrNull()
            require(celsius != null && celsius in 0..150) { "Saisir une température de 0 à 150 °C" }
            current.copy(paTemperatureSetpoint = celsius)
        }
        else -> error("Champ non textuel")
    }
}
