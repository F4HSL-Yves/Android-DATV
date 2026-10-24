package fr.yvespetit.androiddatv

import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import fr.yvespetit.androiddatv.streaming.UdpEndpoint

data class MqttTelemetryState(
    val connected: Boolean = false,
    val status: String = "MQTT arrêté",
    val queueValue: String? = null,
    val transportBitrateBps: Int? = null,
    val mer: String? = null,
    val fec: String? = null,
    val modulation: String? = null,
    val receiveStandard: String? = null,
    val shortFrame: Boolean = false,
    val paTemperatureCelsius: Double? = null,
    val reportedPttActive: Boolean? = null,
    val pttReportSequence: Long = 0,
)

/**
 * MQTT 3.1.1 telemetry connection and Pluto/Longmynd command channel.
 */
class MqttTelemetryClient {
    @Volatile private var receiveSource = ReceiveTsSource.LONGMYND

    internal fun selectReceiveSource(source: ReceiveTsSource, onComplete: (Result<Unit>) -> Unit = {}) {
        if (receiveSource == source) { onComplete(Result.success(Unit)); return }
        val previousSource = receiveSource
        longmyndTuneGeneration.incrementAndGet()
        longmyndReadySignal?.countDown()
        longmyndReadySignal = null
        receiveSource = source
        val call = activeCallsign
        if (call == null) { onComplete(Result.success(Unit)); return }
        publishAbsoluteCommands("Arrêt des autres tuners", receiverStopCommands(source, call)) { result ->
            if(result.isFailure && receiveSource == source) receiveSource = previousSource
            onComplete(result)
        }
    }

    private val generation = AtomicInteger()
    private val longmyndTuneGeneration = AtomicInteger()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val writeLock = Any()
    @Volatile private var activeSocket: Socket? = null
    @Volatile private var activeOutput: OutputStream? = null
    @Volatile private var activeCallsign: String? = null
    @Volatile private var longmyndReadySignal: CountDownLatch? = null
    private val zynqrxProcessLock = ReentrantLock()
    private val zynqrxProcessChanged = zynqrxProcessLock.newCondition()
    /** Last fresh dt/zynqrx/process value, cleared before each stop request. */
    private var zynqrxProcessState: String? = null

    /**
     * Blocking, for the internal Zynq IQ thread: stops Longmynd and the Pluto
     * zynqrx so that the RX buffer is free, then waits for "stop".
     */
    internal fun stopPlutoReceiversAndWait(timeoutMilliseconds: Long = ZYNQRX_STOP_TIMEOUT_MILLISECONDS): Boolean {
        val socket = activeSocket
        val output = activeOutput
        val callsign = activeCallsign
        if (socket == null || output == null || callsign == null || socket.isClosed) {
            Log.w(LOG_TAG, "Arrêt zynqrx du Pluto impossible : MQTT déconnecté")
            return false
        }
        zynqrxProcessLock.withLock { zynqrxProcessState = null }
        val sent = runCatching {
            synchronized(writeLock) {
                check(activeSocket === socket && activeOutput === output && !socket.isClosed) { "MQTT déconnecté" }
                receiverStopCommands(ReceiveTsSource.ZYNQRX, callsign).forEach { (topic, payload) ->
                    output.write(MqttPackets.publishPacket(topic, payload))
                }
                output.flush()
            }
        }
        if (sent.isFailure) {
            Log.w(LOG_TAG, "Arrêt zynqrx du Pluto non envoyé : ${sent.exceptionOrNull()?.message}")
            return false
        }
        zynqrxProcessLock.withLock {
            var remainingNs = timeoutMilliseconds * 1_000_000L
            while (zynqrxProcessState != ZYNQRX_STOPPED && remainingNs > 0) {
                remainingNs = zynqrxProcessChanged.awaitNanos(remainingNs)
            }
            val stopped = zynqrxProcessState == ZYNQRX_STOPPED
            Log.i(LOG_TAG, if (stopped) "zynqrx du Pluto arrêté" else
                "zynqrx du Pluto : pas de « stop » en $timeoutMilliseconds ms (état ${zynqrxProcessState ?: "inconnu"})")
            return stopped
        }
    }

    internal fun applySdrSetting(field: SdrSettingField, previous: SdrSettings, value: SdrSettings, onComplete: (Result<Unit>) -> Unit) {
        val commands = sdrSettingCommands(field,previous,value)
        if(commands.isEmpty()) { mainHandler.post { onComplete(Result.success(Unit)) }; return }
        publishAbsoluteCommands("Réglage SDR ${field.name}",commands,onComplete)
    }

    fun rebootSdr(onComplete: (Result<Unit>) -> Unit) {
        val callsign = activeCallsign
        if (callsign == null) {
            mainHandler.post { onComplete(Result.failure(IllegalStateException("MQTT déconnecté"))) }
            return
        }
        publishAbsoluteCommands("Redémarrage SDR",sdrRebootCommands(callsign),onComplete)
    }

    fun publishSdrSettings(settings: SdrSettings, onComplete: (Result<Unit>) -> Unit) {
        val commands = listOf(
            "tx/frequency" to (settings.transmitFrequencyKHz * 1_000L).toString(),
            "tx/stream/mode" to settings.transmissionMode,
            "tx/dvbs2/constel" to settings.modulation,
            "tx/dvbs2/frame" to settings.frame,
            "tx/dvbs2/fec" to settings.fec,
            "tx/dvbs2/pilots" to if (settings.pilotsEnabled) "1" else "0",
            "tx/dvbs2/sr" to settings.symbolRate.toString(),
            "tx/gain" to settings.gainDb.toString(),
        )
        publishCommands("Configuration SDR", commands, onComplete)
    }

    fun setTransmitFrequency(frequencyKHz: Int, onComplete: (Result<Unit>) -> Unit) {
        publishCommands("Fréquence TX", listOf("tx/frequency" to (frequencyKHz * 1_000L).toString()), onComplete)
    }

    fun setGain(gainDb: Int, onComplete: (Result<Unit>) -> Unit) {
        publishCommands("Gain TX", listOf("tx/gain" to gainDb.coerceIn(-50, 0).toString()), onComplete)
    }

    fun requestPttOn(hasArduino: Boolean, onComplete: (Result<Unit>) -> Unit) {
        val callsign = activeCallsign
        if (callsign == null) {
            mainHandler.post { onComplete(Result.failure(IllegalStateException("MQTT déconnecté"))) }
            return
        }
        val commands = if (hasArduino) {
            listOf(
                "cmd/pluto/$callsign/tx/gain" to "-30",
                "arduino/ptt" to "on",
            )
        } else {
            listOf(
                "cmd/pluto/$callsign/tx/gain" to "-30",
                "cmd/pluto/$callsign/tx/mute" to "0",
            )
        }
        publishAbsoluteCommands("Demande PTT ON", commands, onComplete)
    }

    fun forceTransmissionOff(hasArduino: Boolean, onComplete: (Result<Unit>) -> Unit) {
        val callsign = activeCallsign
        if (callsign == null) {
            mainHandler.post { onComplete(Result.failure(IllegalStateException("MQTT déconnecté"))) }
            return
        }
        val commands = buildList {
            add("cmd/pluto/$callsign/tx/mute" to "1")
            if (hasArduino) add("arduino/ptt" to "off")
            add("cmd/pluto/$callsign/tx/gain" to "-30")
        }
        publishAbsoluteCommands("Arrêt RF", commands, onComplete)
    }

    fun setSdrMute(muted: Boolean, onComplete: (Result<Unit>) -> Unit) {
        val callsign = activeCallsign
        if (callsign == null) {
            mainHandler.post { onComplete(Result.failure(IllegalStateException("MQTT déconnecté"))) }
            return
        }
        publishAbsoluteCommands(
            if (muted) "Mute SDR" else "Sortie RF",
            listOf("cmd/pluto/$callsign/tx/mute" to if (muted) "1" else "0"),
            onComplete,
        )
    }

    fun tuneLongmynd(
        frequencyKHz: Int,
        symbolRateKSymbols: Int,
        lnbOffsetKHz: Int,
        tsAddress: String? = null,
        lnbPort: LongmyndLnbPort? = null,
        onComplete: (Result<Unit>) -> Unit,
    ) {
        if (frequencyKHz !in 10_491_500..10_499_250 ||
            symbolRateKSymbols !in SdrSettings.receiveSymbolRatesKSymbols ||
            lnbOffsetKHz !in 9_000_000..10_000_000
        ) {
            mainHandler.post { onComplete(Result.failure(IllegalArgumentException("Accord Longmynd invalide"))) }
            return
        }
        val socket = activeSocket
        val output = activeOutput
        if (socket == null || output == null || socket.isClosed) {
            mainHandler.post { onComplete(Result.failure(IllegalStateException("MQTT déconnecté"))) }
            return
        }
        val source = receiveSource
        val root = source.mqttRoot
        if (root == null) {
            mainHandler.post { onComplete(Result.failure(IllegalStateException("Accord MQTT indisponible pour Zynq interne"))) }
            return
        }
        val tuneGeneration = longmyndTuneGeneration.incrementAndGet()
        Thread({
            val result = runCatching {
                synchronized(writeLock) {
                    check(activeSocket === socket && activeOutput === output && !socket.isClosed) { "MQTT déconnecté" }
                    check(receiveSource == source && tuneGeneration == longmyndTuneGeneration.get()) { "Tuner remplacé" }
                    // A click during the (automatic) init cancels it before tsip/swport: resend them with
                    // every tune so Longmynd always has its TS destination and LNB port (21/10 18:29).
                    lnbPort?.let { output.write(MqttPackets.publishPacket("cmd/$root/swport", it.mqttValue)) }
                    tsAddress?.trim()?.takeIf { it.isNotEmpty() }?.let {
                        output.write(MqttPackets.publishPacket("cmd/$root/tsip", it))
                    }
                    output.write(MqttPackets.publishPacket("cmd/$root/sr", symbolRateKSymbols.toString()))
                    output.flush()
                }
                Thread.sleep(350)
                // A newer click may have changed both SR and frequency while
                // this command was waiting for Longmynd. Only the latest
                // selection is allowed to complete the pair.
                if (tuneGeneration != longmyndTuneGeneration.get()) return@Thread
                val intermediateFrequencyKHz = frequencyKHz - lnbOffsetKHz
                synchronized(writeLock) {
                    check(activeSocket === socket && activeOutput === output && !socket.isClosed) { "MQTT déconnecté" }
                    check(receiveSource == source && tuneGeneration == longmyndTuneGeneration.get()) { "Tuner remplacé" }
                    output.write(MqttPackets.publishPacket("cmd/$root/frequency", intermediateFrequencyKHz.toString()))
                    output.flush()
                }
                Log.i(
                    LOG_TAG,
                    "Accord Longmynd envoyé : $frequencyKHz kHz / $symbolRateKSymbols kS/s",
                )
                Unit
            }
            mainHandler.post { onComplete(result) }
        }, "datv-longmynd-tune").apply {
            isDaemon = true
            start()
        }
    }

    internal fun initializeReceiver(
        frequencyKHz: Int,
        symbolRateKSymbols: Int,
        lnbOffsetKHz: Int,
        tsAddress: String,
        lnbPort: LongmyndLnbPort = LongmyndLnbPort.B,
        onComplete: (Result<Unit>) -> Unit,
    ) {
        val destination = tsAddress.trim()
        if (frequencyKHz !in 10_491_500..10_499_250 ||
            symbolRateKSymbols !in SdrSettings.receiveSymbolRatesKSymbols ||
            lnbOffsetKHz !in 9_000_000..10_000_000 || destination.isEmpty()
        ) {
            mainHandler.post { onComplete(Result.failure(IllegalArgumentException("Initialisation Longmynd invalide"))) }
            return
        }
        val socket = activeSocket
        val output = activeOutput
        val callsign = activeCallsign
        if (socket == null || output == null || callsign == null || socket.isClosed) {
            mainHandler.post { onComplete(Result.failure(IllegalStateException("MQTT déconnecté"))) }
            return
        }
        val source = receiveSource
        val tuneGeneration = longmyndTuneGeneration.incrementAndGet()
        val ready = CountDownLatch(1)
        Thread({
            val result = runCatching {
                synchronized(writeLock) {
                    check(receiveSource == source && tuneGeneration == longmyndTuneGeneration.get()) { "Tuner remplacé" }
                    check(activeSocket === socket && activeOutput === output && !socket.isClosed) { "MQTT déconnecté" }
                    receiverStopCommands(source, callsign).forEach { (topic, payload) ->
                        output.write(MqttPackets.publishPacket(topic, payload))
                    }
                    output.flush()
                }
                val start = source.startCommand(callsign)
                if (start == null) {
                    mainHandler.post { onComplete(Result.success(Unit)) }
                    return@Thread
                }
                longmyndReadySignal = ready
                var receiverReady = false
                for (attempt in 1..LONGMYND_START_ATTEMPTS) {
                    synchronized(writeLock) {
                        check(activeSocket === socket && activeOutput === output && !socket.isClosed) { "MQTT déconnecté" }
                        check(receiveSource == source && tuneGeneration == longmyndTuneGeneration.get()) { "Tuner remplacé" }
                        output.write(
                            MqttPackets.publishPacket(
                                start.first,
                                start.second,
                            ),
                        )
                        output.flush()
                    }
                    Log.i(LOG_TAG, "Démarrage ${source.label} demandé ($attempt/$LONGMYND_START_ATTEMPTS)")
                    if (ready.await(LONGMYND_START_RETRY_SECONDS, TimeUnit.SECONDS)) {
                        receiverReady = true
                        break
                    }
                }
                if (longmyndReadySignal === ready) longmyndReadySignal = null
                check(receiverReady) { "${source.label} ne répond pas après le démarrage" }
                check(tuneGeneration == longmyndTuneGeneration.get()) { "Initialisation Longmynd remplacée" }

                val intermediateFrequencyKHz = frequencyKHz - lnbOffsetKHz
                val commands = listOf(
                    longmyndLnbPortCommand(lnbPort),
                    "cmd/longmynd/tsip" to destination,
                    "cmd/longmynd/sr" to symbolRateKSymbols.toString(),
                    "cmd/longmynd/frequency" to intermediateFrequencyKHz.toString(),
                )
                commands.forEachIndexed { index, (topic, payload) ->
                    synchronized(writeLock) {
                        check(activeSocket === socket && activeOutput === output && !socket.isClosed) { "MQTT déconnecté" }
                        check(receiveSource == source && tuneGeneration == longmyndTuneGeneration.get()) { "Tuner remplacé" }
                        output.write(MqttPackets.publishPacket(checkNotNull(receiverCommandTopic(topic, source)), payload))
                        output.flush()
                    }
                    if (index < commands.lastIndex) Thread.sleep(LONGMYND_COMMAND_DELAY_MILLISECONDS)
                }
                Log.i(LOG_TAG, "Longmynd initialisé : TS $destination:1234 / $frequencyKHz kHz / $symbolRateKSymbols kS/s")
                Unit
            }
            if (longmyndReadySignal === ready) longmyndReadySignal = null
            mainHandler.post { onComplete(result) }
        }, "datv-longmynd-init").apply {
            isDaemon = true
            start()
        }
    }

    fun initializeSdrAndTs(
        settings: SdrSettings,
        tsDestination: String,
        onComplete: (Result<Unit>) -> Unit,
    ) {
        val destination = tsDestination.trim()
        if (UdpEndpoint.parse(destination) == null) {
            mainHandler.post { onComplete(Result.failure(IllegalArgumentException("Destination TS invalide"))) }
            return
        }
        val commands = listOf(
            "tx/mute" to "1",
            "tx/frequency" to (settings.transmitFrequencyKHz * 1_000L).toString(),
            "tx/stream/mode" to settings.transmissionMode,
            "tx/dvbs2/constel" to settings.modulation,
            "tx/dvbs2/frame" to settings.frame,
            "tx/dvbs2/fec" to settings.fec,
            "tx/dvbs2/pilots" to if (settings.pilotsEnabled) "1" else "0",
            "tx/dvbs2/sr" to settings.symbolRate.toString(),
            "tx/dvbs2/tssourceaddress" to destination,
            "tx/dvbs2/tssourcemode" to "0",
            "tx/dvbs2/gainvariable" to "0",
            "tx/gain" to settings.gainDb.toString(),
        )
        publishCommands("Initialisation SDR et TS", commands, onComplete)
    }

    fun applyTsDestination(destination: String, onComplete: (Result<Unit>) -> Unit) {
        val normalized = destination.trim()
        if(UdpEndpoint.parse(normalized) == null) {
            mainHandler.post { onComplete(Result.failure(IllegalArgumentException("Destination TS invalide"))) }
            return
        }
        publishCommands("Sortie TS",listOf("tx/dvbs2/tssourceaddress" to normalized,
            "tx/dvbs2/tssourcemode" to "0"),onComplete)
    }

    private fun publishCommands(
        label: String,
        commands: List<Pair<String, String>>,
        onComplete: (Result<Unit>) -> Unit,
    ) {
        val callsign = activeCallsign
        if (callsign == null) {
            mainHandler.post { onComplete(Result.failure(IllegalStateException("MQTT déconnecté"))) }
            return
        }
        publishAbsoluteCommands(
            label = label,
            commands = commands.map { (suffix, payload) -> "cmd/pluto/$callsign/$suffix" to payload },
            onComplete = onComplete,
        )
    }

    private fun publishAbsoluteCommands(
        label: String,
        commands: List<Pair<String, String>>,
        onComplete: (Result<Unit>) -> Unit,
    ) {
        val socket = activeSocket
        val output = activeOutput
        if (socket == null || output == null || socket.isClosed) {
            mainHandler.post { onComplete(Result.failure(IllegalStateException("MQTT déconnecté"))) }
            return
        }
        val source = receiveSource
        val receiverGeneration = longmyndTuneGeneration.get()
        val routedCommands = commands.mapNotNull { (topic, payload) ->
            receiverCommandTopic(topic, source)?.let { it to payload }
        }
        val receiverCommands = commands.any { it.first.startsWith("cmd/longmynd/") }
        Thread({
            val result = runCatching {
                val packet = routedCommands.fold(ByteArray(0)) { bytes, (suffix, payload) ->
                    bytes + MqttPackets.publishPacket(suffix, payload)
                }
                synchronized(writeLock) {
                    check(activeSocket === socket && activeOutput === output && !socket.isClosed) { "MQTT déconnecté" }
                    if (receiverCommands) check(receiveSource == source && receiverGeneration == longmyndTuneGeneration.get()) { "Tuner remplacé" }
                    output.write(packet)
                    output.flush()
                }
                Log.i(LOG_TAG, "$label envoyée (${commands.size} paramètres)")
                Unit
            }
            mainHandler.post { onComplete(result) }
        }, "datv-mqtt-command").apply {
            isDaemon = true
            start()
        }
    }

    fun start(
        brokerAddress: String,
        callsign: String,
        onState: (MqttTelemetryState) -> Unit,
        onConnected: () -> Unit = {},
    ) {
        stop()
        val runGeneration = generation.get()
        val broker = brokerAddress.trim()
        val normalizedCallsign = callsign.trim().uppercase()
        if (broker.isEmpty() || normalizedCallsign.isEmpty()) {
            deliver(runGeneration, onState, MqttTelemetryState(status = "Adresse SDR ou call manquant"))
            return
        }
        Thread({ runLoop(runGeneration, broker, normalizedCallsign, onState, onConnected) }, "datv-mqtt-telemetry").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        generation.incrementAndGet()
        longmyndTuneGeneration.incrementAndGet()
        longmyndReadySignal?.countDown()
        longmyndReadySignal = null
        runCatching { activeSocket?.close() }
        activeSocket = null
        activeOutput = null
        activeCallsign = null
    }

    private fun runLoop(
        runGeneration: Int,
        broker: String,
        callsign: String,
        onState: (MqttTelemetryState) -> Unit,
        onConnected: () -> Unit,
    ) {
        var state = MqttTelemetryState()
        while (generation.get() == runGeneration) {
            state = state.copy(connected = false, status = "Connexion à $broker:$BROKER_PORT…")
            deliver(runGeneration, onState, state)
            var connectionSocket: Socket? = null
            try {
                Socket().use { socket ->
                    connectionSocket = socket
                    activeSocket = socket
                    socket.connect(InetSocketAddress(broker, BROKER_PORT), CONNECT_TIMEOUT_MILLISECONDS)
                    if (generation.get() != runGeneration) return
                    socket.soTimeout = READ_TIMEOUT_MILLISECONDS
                    val output = socket.getOutputStream()
                    synchronized(writeLock) {
                        output.write(MqttPackets.connectPacket("android-datv-${UUID.randomUUID().toString().take(8)}"))
                        output.flush()
                    }

                    val connack = readPacket(socket.getInputStream())
                    if (generation.get() != runGeneration) return
                    check(connack.type == 2 && connack.body.size >= 2 && connack.body[1].toInt() == 0) {
                        val code = connack.body.getOrNull(1)?.toInt()?.and(0xFF)
                        "Connexion MQTT refusée${code?.let { " (code $it)" }.orEmpty()}"
                    }

                    val topics = telemetryTopics(callsign)
                    synchronized(writeLock) {
                        output.write(MqttPackets.subscribePacket(topics, identifier = 1))
                        output.flush()
                    }
                    activeOutput = output
                    activeCallsign = callsign
                    state = state.copy(connected = true, status = "MQTT connecté au Pluto")
                    Log.i(LOG_TAG, state.status)
                    deliver(runGeneration, onState, state)
                    mainHandler.post {
                        if (generation.get() == runGeneration) onConnected()
                    }
                    var lastWriteNanoseconds = System.nanoTime()
                    var lastReceiveSource = receiveSource

                    while (generation.get() == runGeneration) {
                        try {
                            val packet = readPacket(socket.getInputStream())
                            if (packet.type == 3) {
                                if (lastReceiveSource != receiveSource) {
                                    state = state.copy(mer = null, fec = null, modulation = null, receiveStandard = null, shortFrame = false)
                                    lastReceiveSource = receiveSource
                                }
                                state = applyPublish(state, packet.flags, packet.body, callsign)
                                deliver(runGeneration, onState, state)
                            }
                        } catch (_: SocketTimeoutException) {
                            // A short timeout lets stop() and keepalive remain responsive.
                        }
                        if (System.nanoTime() - lastWriteNanoseconds >= PING_INTERVAL_NANOSECONDS) {
                            synchronized(writeLock) {
                                output.write(byteArrayOf(0xC0.toByte(), 0x00))
                                output.flush()
                            }
                            lastWriteNanoseconds = System.nanoTime()
                        }
                    }
                }
            } catch (error: Exception) {
                if (generation.get() == runGeneration) {
                    state = state.copy(
                        connected = false,
                        status = "MQTT déconnecté : ${error.message ?: error.javaClass.simpleName}",
                        reportedPttActive = null,
                    )
                    Log.w(LOG_TAG, state.status)
                    deliver(runGeneration, onState, state)
                }
            } finally {
                if (activeSocket === connectionSocket) {
                    activeSocket = null
                    activeOutput = null
                    activeCallsign = null
                }
            }
            if (!waitForReconnect(runGeneration)) break
        }
    }

    private fun applyPublish(
        current: MqttTelemetryState,
        flags: Int,
        body: ByteArray,
        callsign: String,
    ): MqttTelemetryState {
        val publish = MqttPackets.decodePublish(flags, body) ?: return current
        // Followed whatever the tuner: Zynq interne must know when the Pluto zynqrx has released RX.
        if (publish.topic == ZYNQRX_PROCESS_STATE_TOPIC) {
            zynqrxProcessLock.withLock {
                zynqrxProcessState = publish.payload.decodeToString().trim()
                zynqrxProcessChanged.signalAll()
            }
        }
        val topic = receiverTelemetryTopic(publish.topic, receiveSource) ?: return current
        val text = publish.payload.decodeToString().trim().take(32)
        if (topic == "dt/longmynd/rx_state" && text.isNotEmpty()) {
            longmyndReadySignal?.countDown()
        }
        val updated = when (topic) {
            "dt/pluto/$callsign/tx/dvbs2/ts/bitrate",
            "dt/pluto/$callsign/tx/dvbs/ts/bitrate" -> current.copy(
                transportBitrateBps = text.toDoubleOrNull()
                    ?.takeIf { it.isFinite() && it >= 0 }
                    ?.toInt(),
            )
            "dt/pluto/$callsign/tx/dvbs2/queue" -> current.copy(queueValue = text.ifEmpty { null })
            "dt/longmynd/mer" -> current.copy(mer = text.ifEmpty { null })
            "dt/longmynd/fec" -> current.copy(fec = text.ifEmpty { null })
            "dt/longmynd/modulation" -> current.copy(modulation = text.ifEmpty { null })
            "dt/longmynd/rx_state" -> current.copy(
                receiveStandard = when (text.lowercase()) {
                    "demod_s2" -> "DVB-S2"
                    "demod_s" -> "DVB-S"
                    else -> null
                },
            )
            "dt/longmynd/short_frame" -> current.copy(shortFrame = text == "1")
            "arduino/status/pa/temp" -> current.copy(
                paTemperatureCelsius = text.replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() },
            )
            "arduino/status/ptt" -> when (text.lowercase()) {
                "on" -> current.copy(reportedPttActive = true, pttReportSequence = current.pttReportSequence + 1)
                "off" -> current.copy(reportedPttActive = false, pttReportSequence = current.pttReportSequence + 1)
                else -> current
            }
            else -> current
        }
        if (updated != current) Log.d(LOG_TAG, "${publish.topic}=$text")
        return updated
    }

    private fun waitForReconnect(runGeneration: Int): Boolean {
        repeat(RECONNECT_DELAY_MILLISECONDS / 100) {
            if (generation.get() != runGeneration) return false
            Thread.sleep(100)
        }
        return generation.get() == runGeneration
    }

    private fun deliver(
        runGeneration: Int,
        listener: (MqttTelemetryState) -> Unit,
        state: MqttTelemetryState,
    ) {
        mainHandler.post {
            if (generation.get() == runGeneration) listener(state)
        }
    }

    private fun telemetryTopics(callsign: String) = listOf(
        "dt/pluto/$callsign/tx/dvbs2/ts/bitrate",
        "dt/pluto/$callsign/tx/dvbs/ts/bitrate",
        "dt/pluto/$callsign/tx/dvbs2/queue",
        "dt/pluto/$callsign/system/version",
        "arduino/status/pa/temp",
        "arduino/status/ptt",
        ZYNQRX_PROCESS_STATE_TOPIC,
    ) + receiverTelemetrySubscriptions(receiveSource)

    private fun readPacket(input: InputStream): MqttPacket {
        val first = input.read()
        if (first < 0) throw EOFException("Le broker MQTT a fermé la connexion")
        val remainingLength = MqttPackets.readRemainingLength(input)
        require(remainingLength <= MAXIMUM_PACKET_BYTES) { "Paquet MQTT trop volumineux" }
        val body = ByteArray(remainingLength)
        var offset = 0
        while (offset < body.size) {
            val count = input.read(body, offset, body.size - offset)
            if (count < 0) throw EOFException("Paquet MQTT incomplet")
            offset += count
        }
        return MqttPacket(type = first ushr 4, flags = first and 0x0F, body = body)
    }

    private companion object {
        const val BROKER_PORT = 1883
        const val CONNECT_TIMEOUT_MILLISECONDS = 3_000
        const val READ_TIMEOUT_MILLISECONDS = 1_000
        const val RECONNECT_DELAY_MILLISECONDS = 3_000
        const val MAXIMUM_PACKET_BYTES = 1_048_576
        const val PING_INTERVAL_NANOSECONDS = 25_000_000_000L
        const val LOG_TAG = "AndroidDATV-MQTT"
        private const val LONGMYND_START_ATTEMPTS = 5
        private const val LONGMYND_START_RETRY_SECONDS = 3L
        private const val LONGMYND_COMMAND_DELAY_MILLISECONDS = 150L
        private const val ZYNQRX_STOP_TIMEOUT_MILLISECONDS = 2_000L
        private const val ZYNQRX_STOPPED = "stop"
    }
}

internal data class MqttPacket(val type: Int, val flags: Int, val body: ByteArray)
internal data class MqttPublish(val topic: String, val payload: ByteArray)

internal object MqttPackets {
    fun connectPacket(clientIdentifier: String): ByteArray {
        val body = ByteArrayOutputStream().apply {
            writeMqttString("MQTT")
            write(0x04)
            write(0x02)
            write(byteArrayOf(0x00, 0x3C))
            writeMqttString(clientIdentifier)
        }.toByteArray()
        return fixedHeader(0x10, body)
    }

    fun subscribePacket(topics: List<String>, identifier: Int): ByteArray {
        val body = ByteArrayOutputStream().apply {
            write((identifier ushr 8) and 0xFF)
            write(identifier and 0xFF)
            topics.forEach { topic ->
                writeMqttString(topic)
                write(0x00)
            }
        }.toByteArray()
        return fixedHeader(0x82, body)
    }

    fun publishPacket(topic: String, payload: String): ByteArray {
        val body = ByteArrayOutputStream().apply {
            writeMqttString(topic)
            write(payload.encodeToByteArray())
        }.toByteArray()
        return fixedHeader(0x30, body)
    }

    fun decodePublish(flags: Int, body: ByteArray): MqttPublish? {
        if (body.size < 2) return null
        val topicLength = ((body[0].toInt() and 0xFF) shl 8) or (body[1].toInt() and 0xFF)
        if (topicLength <= 0 || body.size < 2 + topicLength) return null
        val topic = body.copyOfRange(2, 2 + topicLength).decodeToString()
        var payloadOffset = 2 + topicLength
        val qos = (flags ushr 1) and 0x03
        if (qos > 0) payloadOffset += 2
        if (payloadOffset > body.size) return null
        return MqttPublish(topic, body.copyOfRange(payloadOffset, body.size))
    }

    fun encodeRemainingLength(length: Int): ByteArray {
        require(length >= 0)
        var value = length
        val output = ByteArrayOutputStream()
        do {
            var byte = value % 128
            value /= 128
            if (value > 0) byte = byte or 0x80
            output.write(byte)
        } while (value > 0)
        return output.toByteArray()
    }

    fun readRemainingLength(input: InputStream): Int {
        var multiplier = 1
        var value = 0
        repeat(4) {
            val byte = input.read()
            if (byte < 0) throw EOFException("Longueur MQTT incomplète")
            value += (byte and 0x7F) * multiplier
            if (byte and 0x80 == 0) return value
            multiplier *= 128
        }
        throw IllegalArgumentException("Longueur MQTT invalide")
    }

    private fun fixedHeader(typeAndFlags: Int, body: ByteArray): ByteArray =
        byteArrayOf(typeAndFlags.toByte()) + encodeRemainingLength(body.size) + body

    private fun ByteArrayOutputStream.writeMqttString(value: String) {
        val bytes = value.encodeToByteArray()
        require(bytes.size <= 65_535)
        write((bytes.size ushr 8) and 0xFF)
        write(bytes.size and 0xFF)
        write(bytes)
    }
}
