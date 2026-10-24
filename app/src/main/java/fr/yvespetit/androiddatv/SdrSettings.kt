package fr.yvespetit.androiddatv

import android.content.SharedPreferences
import kotlin.math.roundToInt

data class BatcTuneSelection(
    val frequencyKHz: Int,
    val symbolRateKSymbols: Int,
)

enum class LongmyndLnbPort(val mqttValue: String) {
    A("0"), B("1");

    companion object {
        fun fromSaved(value: String?): LongmyndLnbPort = entries.firstOrNull { it.name == value } ?: B
    }
}

data class SdrSettings(
    val callsign: String = "F4HSL",
    val brokerAddress: String = "192.168.1.125",
    val transmissionMode: String = "dvbs2-ts",
    val modulation: String = "qpsk",
    val fec: String = "56",
    val symbolRate: Int = 250_000,
    val transmitFrequencyKHz: Int = 2_407_250,
    val gainDb: Int = -30,
    val frame: String = "long",
    val pilotsEnabled: Boolean = false,
    val arduinoPresent: Boolean = false,
    val lnbOffsetKHz: Int = 9_749_950,
    val lnbPort: LongmyndLnbPort = LongmyndLnbPort.B,
    val longmyndTsAddress: String = "230.10.0.1",
    val receiveFrequencyKHz: Int = 10_499_000,
    val receiveSymbolRateKSymbols: Int = 250,
    val watchdogMinutes: Int = 15,
    val paTemperatureSetpoint: Int = 45,
) {
    val allowedFecs: List<String>
        get() = allowedFecs(modulation, frame)

    companion object {
        val transmissionModes = listOf("dvbs2-ts", "dvbs2-gse", "dvbs", "pass")
        val modulations = listOf("qpsk", "8psk", "16apsk")
        val symbolRates = listOf(20_000, 25_000, 35_000, 66_000, 125_000, 250_000, 333_000, 500_000, 1_000_000, 1_500_000)
        val frameTypes = listOf("long", "short")
        val receiveSymbolRatesKSymbols = listOf(35, 66, 125, 250, 333, 500, 1_000, 1_500, 2_000)
        val receiveFrequencyRangeKHz = 10_491_500..10_499_250

        fun batcTuneSelection(
            frequencyMHz: Double,
            symbolRateKSymbols: Int,
        ): BatcTuneSelection? {
            if (!frequencyMHz.isFinite() || symbolRateKSymbols !in receiveSymbolRatesKSymbols) return null
            // BATC rounds narrow signals to 12.5 kHz and wider ones to 25 kHz.
            val frequencyGrid = if (symbolRateKSymbols < 700) 80.0 else 40.0
            val frequencyKHz =
                ((frequencyMHz * frequencyGrid).roundToInt() / frequencyGrid * 1_000.0).roundToInt()
            if (frequencyKHz !in receiveFrequencyRangeKHz) return null
            return BatcTuneSelection(frequencyKHz, symbolRateKSymbols)
        }

        /** Manual RX tuning: exact kHz (no BATC grid), same range and SR list as BATC selections. */
        fun manualTuneSelection(frequencyKHz: Int, symbolRateKSymbols: Int): BatcTuneSelection? =
            BatcTuneSelection(frequencyKHz, symbolRateKSymbols).takeIf {
                frequencyKHz in receiveFrequencyRangeKHz && symbolRateKSymbols in receiveSymbolRatesKSymbols
            }

        /** RF window RX stepper: 1 kHz steps within the receive range. */
        const val MANUAL_RX_STEP_KHZ = 1

        fun steppedReceiveFrequencyKHz(currentKHz: Int, direction: Int): Int =
            (currentKHz + direction * MANUAL_RX_STEP_KHZ)
                .coerceIn(receiveFrequencyRangeKHz.first, receiveFrequencyRangeKHz.last)

        fun allowedFecs(modulation: String, frame: String): List<String> {
            val values = when (modulation) {
                "8psk" -> listOf("35", "23", "34", "56", "89", "910")
                "16apsk" -> listOf("23", "34", "56", "89", "910")
                else -> listOf("14", "13", "25", "12", "35", "23", "34", "45", "56", "89", "910")
            }
            return if (frame == "short") values.filterNot { it == "910" } else values
        }
    }
}

internal fun SharedPreferences.longmyndUsesPhoneAddress(): Boolean = automaticLongmyndAddress(
    getString("sdr_longmynd_ts_address", null),
    if (contains("sdr_longmynd_ts_automatic")) getBoolean("sdr_longmynd_ts_automatic", true) else null,
)

fun SharedPreferences.loadSdrSettings(phoneIp: String? = null): SdrSettings {
    val defaults = SdrSettings()
    val modulation = getString("sdr_modulation", defaults.modulation)
        ?.takeIf { it in SdrSettings.modulations } ?: defaults.modulation
    val frame = getString("sdr_frame", defaults.frame)
        ?.takeIf { it in SdrSettings.frameTypes } ?: defaults.frame
    val allowedFecs = SdrSettings.allowedFecs(modulation, frame)
    return SdrSettings(
        callsign = getString("sdr_callsign", defaults.callsign).orEmpty().ifBlank { defaults.callsign },
        brokerAddress = getString("sdr_broker_address", defaults.brokerAddress).orEmpty().ifBlank { defaults.brokerAddress },
        transmissionMode = getString("sdr_transmission_mode", defaults.transmissionMode)
            ?.takeIf { it in SdrSettings.transmissionModes } ?: defaults.transmissionMode,
        modulation = modulation,
        fec = getString("sdr_fec", defaults.fec)?.takeIf { it in allowedFecs } ?: defaults.fec,
        symbolRate = getInt("sdr_symbol_rate", defaults.symbolRate)
            .takeIf { it in SdrSettings.symbolRates } ?: defaults.symbolRate,
        transmitFrequencyKHz = getInt("sdr_transmit_frequency_khz", defaults.transmitFrequencyKHz)
            .coerceIn(1_000, 6_000_000),
        gainDb = getInt("sdr_gain_db", defaults.gainDb).coerceIn(-50, 0),
        frame = frame,
        pilotsEnabled = getBoolean("sdr_pilots", defaults.pilotsEnabled),
        arduinoPresent = getBoolean("sdr_arduino", defaults.arduinoPresent),
        lnbOffsetKHz = getInt("sdr_lnb_offset_khz", defaults.lnbOffsetKHz).coerceIn(9_000_000, 10_000_000),
        lnbPort = LongmyndLnbPort.fromSaved(getString("sdr_lnb_port", null)),
        longmyndTsAddress = resolveLongmyndAddress(getString("sdr_longmynd_ts_address", null), longmyndUsesPhoneAddress(), phoneIp),
        receiveFrequencyKHz = getInt("sdr_receive_frequency_khz", defaults.receiveFrequencyKHz)
            .coerceIn(SdrSettings.receiveFrequencyRangeKHz.first, SdrSettings.receiveFrequencyRangeKHz.last),
        receiveSymbolRateKSymbols = getInt("sdr_receive_symbol_rate", defaults.receiveSymbolRateKSymbols)
            .takeIf { it in SdrSettings.receiveSymbolRatesKSymbols } ?: defaults.receiveSymbolRateKSymbols,
        watchdogMinutes = getInt("sdr_watchdog_minutes", defaults.watchdogMinutes).coerceIn(1, 1_440),
        paTemperatureSetpoint = getInt("sdr_pa_temperature", defaults.paTemperatureSetpoint).coerceIn(0, 150),
    )
}

fun SharedPreferences.saveSdrSettings(settings: SdrSettings) {
    edit()
        .putString("sdr_callsign", settings.callsign)
        .putString("sdr_broker_address", settings.brokerAddress)
        .putString("sdr_transmission_mode", settings.transmissionMode)
        .putString("sdr_modulation", settings.modulation)
        .putString("sdr_fec", settings.fec)
        .putInt("sdr_symbol_rate", settings.symbolRate)
        .putInt("sdr_transmit_frequency_khz", settings.transmitFrequencyKHz)
        .putInt("sdr_gain_db", settings.gainDb)
        .putString("sdr_frame", settings.frame)
        .putBoolean("sdr_pilots", settings.pilotsEnabled)
        .putBoolean("sdr_arduino", settings.arduinoPresent)
        .putInt("sdr_lnb_offset_khz", settings.lnbOffsetKHz)
        .putString("sdr_lnb_port", settings.lnbPort.name)
        .putString("sdr_longmynd_ts_address", settings.longmyndTsAddress)
        .putInt("sdr_receive_frequency_khz", settings.receiveFrequencyKHz)
        .putInt("sdr_receive_symbol_rate", settings.receiveSymbolRateKSymbols)
        .putInt("sdr_watchdog_minutes", settings.watchdogMinutes)
        .putInt("sdr_pa_temperature", settings.paTemperatureSetpoint)
        .apply()
}
