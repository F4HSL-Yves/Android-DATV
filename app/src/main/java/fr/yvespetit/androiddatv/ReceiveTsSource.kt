package fr.yvespetit.androiddatv

internal enum class ReceiveTsSource(val label: String, val mqttRoot: String?) {
    LONGMYND("Longmynd", "longmynd"),
    ZYNQRX("Zynq interne", null),
    ZYNQRX_EXTERNAL("Zynq externe", "zynqrx"),

    ;

    // The Pluto zynqrx accepts only "start"/"stop" on cmd/zynqrx/process; "on"/"off" are ignored.
    fun startCommand(callsign: String): Pair<String, String>? = when (this) {
        LONGMYND -> "cmd/pluto/$callsign/system/longmynd" to "on"
        ZYNQRX_EXTERNAL -> ZYNQRX_PROCESS_TOPIC to "start"
        ZYNQRX -> null
    }

    fun stopCommand(callsign: String): Pair<String, String>? = when (this) {
        LONGMYND -> "cmd/pluto/$callsign/system/longmynd" to "off"
        ZYNQRX_EXTERNAL -> ZYNQRX_PROCESS_TOPIC to "stop"
        ZYNQRX -> null
    }

    companion object {
        fun fromSaved(value: String?): ReceiveTsSource = entries.firstOrNull { it.name == value } ?: LONGMYND
    }
}

internal fun receiverStopCommands(source: ReceiveTsSource, callsign: String): List<Pair<String, String>> =
    ReceiveTsSource.entries.filter { it != source }.mapNotNull { tuner ->
        tuner.stopCommand(callsign)
    }

internal enum class MqttConnectInit { NONE, SDR_ONLY, FULL }

/**
 * What to (re)initialize when MQTT connects: at app start, after « Redémarrer SDR » and after any
 * reconnection following a lost Pluto connection, never while transmitting. FULL is the blue button.
 */
internal fun mqttConnectInitialization(
    startupPending: Boolean,
    rebootPending: Boolean,
    reconnectedAfterLoss: Boolean,
    source: ReceiveTsSource,
    transmitting: Boolean,
): MqttConnectInit = when {
    transmitting || !(startupPending || rebootPending || reconnectedAfterLoss) -> MqttConnectInit.NONE
    source == ReceiveTsSource.ZYNQRX -> MqttConnectInit.SDR_ONLY
    else -> MqttConnectInit.FULL
}

internal const val ZYNQRX_PROCESS_TOPIC = "cmd/zynqrx/process"
/** Published by the Pluto zynqrx: "start" or "stop". */
internal const val ZYNQRX_PROCESS_STATE_TOPIC = "dt/zynqrx/process"

/** Route every legacy receiver command, including offset, TS address and LNB port. */
internal fun receiverCommandTopic(topic: String, source: ReceiveTsSource): String? =
    if (topic.startsWith("cmd/longmynd/")) source.mqttRoot?.let {
        "cmd/$it/${topic.removePrefix("cmd/longmynd/")}"
    } else topic

/** Ignore telemetry from an unselected tuner, even if the broker retained it. */
internal fun receiverTelemetryTopic(topic: String, source: ReceiveTsSource): String? = when {
    topic.startsWith("dt/longmynd/") -> topic.takeIf { source == ReceiveTsSource.LONGMYND }
    topic.startsWith("dt/zynqrx/") -> if (source == ReceiveTsSource.ZYNQRX_EXTERNAL)
        "dt/longmynd/${topic.removePrefix("dt/zynqrx/")}" else null
    else -> topic
}

internal fun receiverTelemetrySubscriptions(source: ReceiveTsSource): List<String> =
    source.mqttRoot?.let { root ->
        listOf("mer", "fec", "modulation", "rx_state", "short_frame").map { "dt/$root/$it" }
    }.orEmpty()
