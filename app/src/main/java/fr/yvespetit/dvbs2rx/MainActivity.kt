package fr.yvespetit.dvbs2rx

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.background
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.dp
import fr.yvespetit.dvbs2rx.iio.ConstellationFrame
import fr.yvespetit.dvbs2rx.iio.IqBenchmark
import fr.yvespetit.dvbs2rx.iio.IqSampleFormat
import fr.yvespetit.dvbs2rx.iio.IioContext
import fr.yvespetit.dvbs2rx.iio.IioDevice
import fr.yvespetit.dvbs2rx.iio.IiodProtocol
import fr.yvespetit.dvbs2rx.iio.RxSettings
import fr.yvespetit.dvbs2rx.iio.RxEngine
import fr.yvespetit.dvbs2rx.iio.SpectrumFrame
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    ReceiverScreen()
                }
            }
        }
    }
}

private sealed interface ConnectionState {
    data object Idle : ConnectionState
    data object Connecting : ConnectionState
    data class Connected(val context: IioContext) : ConnectionState
    data class Failed(val message: String) : ConnectionState
}

private sealed interface BenchmarkState {
    data object Idle : BenchmarkState
    data object Running : BenchmarkState
    data class Complete(val result: IqBenchmark) : BenchmarkState
    data class Failed(val message: String) : BenchmarkState
}

@Composable
private fun ReceiverScreen() {
    val androidContext = LocalContext.current
    var host by remember { mutableStateOf("192.168.1.98") }
    var port by remember { mutableStateOf(IiodProtocol.DEFAULT_PORT.toString()) }
    var state by remember { mutableStateOf<ConnectionState>(ConnectionState.Idle) }
    var frequencyMhz by remember { mutableStateOf("741.500") }
    var sampleRateKsps by remember { mutableStateOf("2500") }
    var bandwidthKhz by remember { mutableStateOf("2200") }
    // CS16 fonctionne avec tous les Pluto. Le CS8 est une extension du firmware Tezuka
    // et doit donc rester un choix explicite de l'utilisateur.
    var sampleFormat by remember { mutableStateOf(IqSampleFormat.CS16) }
    var rxEngine by remember { mutableStateOf(RxEngine.EXPERIMENTAL) }
    var nativeSymbolRateKsps by remember { mutableStateOf("1500") }
    var udpEnabled by remember { mutableStateOf(true) }
    var udpHost by remember { mutableStateOf("192.168.1.39") }
    var udpPort by remember { mutableStateOf("1234") }
    var benchmark by remember { mutableStateOf<BenchmarkState>(BenchmarkState.Idle) }
    var spectrumRunning by remember { mutableStateOf(false) }
    var spectrumFrame by remember { mutableStateOf<SpectrumFrame?>(null) }
    var spectrumError by remember { mutableStateOf<String?>(null) }
    val spectrumRunFlag = remember { AtomicBoolean(false) }
    var localNetworkAllowed by remember {
        mutableStateOf(
            Build.VERSION.SDK_INT < 37 ||
                androidContext.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) ==
                PackageManager.PERMISSION_GRANTED,
        )
    }
    val scope = rememberCoroutineScope()

    val connect = {
        state = ConnectionState.Connecting
        scope.launch {
            state = try {
                val context = withContext(Dispatchers.IO) {
                    IiodProtocol().inspect(host, port.toInt())
                }
                benchmark = BenchmarkState.Idle
                spectrumRunFlag.set(false)
                spectrumRunning = false
                spectrumFrame = null
                spectrumError = null
                ConnectionState.Connected(context)
            } catch (_: SocketTimeoutException) {
                ConnectionState.Failed("Délai dépassé. Vérifie le réseau et l’adresse du Pluto.")
            } catch (_: UnknownHostException) {
                ConnectionState.Failed("Adresse introuvable : $host")
            } catch (error: Exception) {
                ConnectionState.Failed(error.message ?: error.javaClass.simpleName)
            }
        }
    }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        localNetworkAllowed = granted
        if (granted) {
            connect()
        } else {
            state = ConnectionState.Failed(
                "L’autorisation Réseau local est nécessaire pour joindre le PlutoSDR.",
            )
        }
    }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("DVB-S2 RX", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
        Text(
            "Étape 2 · Acquisition IQ depuis le PlutoSDR",
            style = MaterialTheme.typography.bodyMedium,
        )

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = host,
                onValueChange = { host = it },
                label = { Text("Adresse du Pluto") },
                singleLine = true,
                enabled = state !is ConnectionState.Connecting,
                modifier = Modifier.weight(1f),
            )
            OutlinedTextField(
                value = port,
                onValueChange = { port = it.filter(Char::isDigit) },
                label = { Text("Port") },
                singleLine = true,
                enabled = state !is ConnectionState.Connecting,
                modifier = Modifier.weight(0.45f),
            )
        }

        Button(
            enabled = state !is ConnectionState.Connecting && host.isNotBlank() && port.toIntOrNull() != null,
            onClick = {
                if (Build.VERSION.SDK_INT >= 37 && !localNetworkAllowed) {
                    permissionLauncher.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
                } else {
                    connect()
                }
            },
        ) {
            Text("Se connecter")
        }

        when (val current = state) {
            ConnectionState.Idle -> StatusCard("Prêt", "Pluto : 192.168.1.98 · balise : 741.500 MHz.")
            ConnectionState.Connecting -> Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                CircularProgressIndicator()
                Text("Lecture du contexte IIO…")
            }
            is ConnectionState.Failed -> StatusCard("Connexion impossible", current.message, error = true)
            is ConnectionState.Connected -> {
                ContextDetails(current.context)
                IqBenchmarkPanel(
                    frequencyMhz = frequencyMhz,
                    onFrequencyChange = { frequencyMhz = it },
                    sampleRateKsps = sampleRateKsps,
                    onSampleRateChange = { sampleRateKsps = it },
                    bandwidthKhz = bandwidthKhz,
                    onBandwidthChange = { bandwidthKhz = it },
                    sampleFormat = sampleFormat,
                    onSampleFormatChange = { sampleFormat = it },
                    onWidebandPreset = {
                        if (sampleFormat == IqSampleFormat.TEZUKA_CS8) {
                            sampleRateKsps = "5000"
                            bandwidthKhz = "3000"
                        } else {
                            // zynqrx garde le décodage en temps réel à 2,2 MS/s
                            // sur le Pixel de test ; la chaîne exploratoire reste
                            // à son profil historique de 2,5 MS/s.
                            sampleRateKsps = if (rxEngine == RxEngine.ZYNQRX) "2200" else "2500"
                            bandwidthKhz = "2200"
                        }
                    },
                    state = benchmark,
                    enabled = !spectrumRunning,
                    onStart = {
                        val frequency = scaledLong(frequencyMhz, 1_000_000.0)
                        val sampleRate = scaledLong(sampleRateKsps, 1_000.0)
                        val bandwidth = scaledLong(bandwidthKhz, 1_000.0)
                        if (frequency == null || sampleRate == null || bandwidth == null) {
                            benchmark = BenchmarkState.Failed("Paramètres RF invalides.")
                        } else if (sampleRate < 2_100_000L) {
                            benchmark = BenchmarkState.Failed(
                                "Le Pluto exige au moins 2100 kS/s sans filtre FIR configuré.",
                            )
                        } else {
                            benchmark = BenchmarkState.Running
                            scope.launch {
                                benchmark = try {
                                    val result = withContext(Dispatchers.IO) {
                                        IiodProtocol().benchmarkRx(
                                            host = host,
                                            port = port.toInt(),
                                            settings = RxSettings(
                                                frequency,
                                                sampleRate,
                                                bandwidth,
                                                sampleFormat = sampleFormat,
                                            ),
                                        )
                                    }
                                    BenchmarkState.Complete(result)
                                } catch (error: Exception) {
                                    BenchmarkState.Failed(error.message ?: error.javaClass.simpleName)
                                }
                            }
                        }
                    },
                )
                Text("Moteur DVB-S2", style = MaterialTheme.typography.titleMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    RxEngine.entries.forEach { candidate ->
                        Button(
                            enabled = !spectrumRunning && rxEngine != candidate,
                            onClick = {
                                rxEngine = candidate
                                if (candidate == RxEngine.ZYNQRX &&
                                    sampleFormat == IqSampleFormat.CS16 && sampleRateKsps == "2500"
                                ) sampleRateKsps = "2200"
                            },
                        ) { Text(candidate.label) }
                    }
                }
                if (rxEngine == RxEngine.ZYNQRX) {
                    OutlinedTextField(
                        value = nativeSymbolRateKsps,
                        onValueChange = { nativeSymbolRateKsps = it },
                        label = { Text("SR zynqrx (kS/s)") },
                        singleLine = true,
                        enabled = !spectrumRunning,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = udpEnabled,
                            onCheckedChange = { udpEnabled = it },
                            enabled = !spectrumRunning,
                        )
                        Text("Envoyer le TS à VLC en UDP")
                    }
                    if (udpEnabled) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = udpHost,
                                onValueChange = { udpHost = it },
                                label = { Text("Adresse VLC") },
                                singleLine = true,
                                enabled = !spectrumRunning,
                                modifier = Modifier.weight(1f),
                            )
                            OutlinedTextField(
                                value = udpPort,
                                onValueChange = { udpPort = it.filter(Char::isDigit) },
                                label = { Text("Port UDP") },
                                singleLine = true,
                                enabled = !spectrumRunning,
                                modifier = Modifier.weight(0.5f),
                            )
                        }
                    }
                }
                SpectrumPanel(
                    frame = spectrumFrame,
                    running = spectrumRunning,
                    error = spectrumError,
                    enabled = benchmark !is BenchmarkState.Running,
                    onStart = {
                        val frequency = scaledLong(frequencyMhz, 1_000_000.0)
                        val sampleRate = scaledLong(sampleRateKsps, 1_000.0)
                        val bandwidth = scaledLong(bandwidthKhz, 1_000.0)
                        val nativeSymbolRate = scaledLong(nativeSymbolRateKsps, 1_000.0)
                        if (frequency == null || sampleRate == null || bandwidth == null) {
                            spectrumError = "Paramètres RF invalides."
                        } else if (rxEngine == RxEngine.ZYNQRX &&
                            (nativeSymbolRate == null || nativeSymbolRate <= 0)
                        ) {
                            spectrumError = "SR zynqrx invalide."
                        } else if (rxEngine == RxEngine.ZYNQRX && udpEnabled &&
                            (udpHost.isBlank() || (udpPort.toIntOrNull() ?: 0) !in 1..65535)
                        ) {
                            spectrumError = "Adresse ou port UDP de VLC invalide."
                        } else if (sampleRate < 2_100_000L) {
                            spectrumError = "Le Pluto exige au moins 2100 kS/s sans filtre FIR."
                        } else {
                            spectrumError = null
                            spectrumRunFlag.set(true)
                            spectrumRunning = true
                            scope.launch {
                                try {
                                    withContext(Dispatchers.IO) {
                                        IiodProtocol().streamSpectrum(
                                            host = host,
                                            port = port.toInt(),
                                            settings = RxSettings(
                                                frequency,
                                                sampleRate,
                                                bandwidth,
                                                sampleFormat = sampleFormat,
                                            ),
                                            engine = rxEngine,
                                            nativeSymbolRateHz = (nativeSymbolRate ?: 1_500_000L).toDouble(),
                                            udpHost = if (rxEngine == RxEngine.ZYNQRX && udpEnabled) udpHost else null,
                                            udpPort = udpPort.toIntOrNull() ?: 1234,
                                            shouldContinue = spectrumRunFlag::get,
                                            onFrame = { frame ->
                                                scope.launch { spectrumFrame = frame }
                                            },
                                        )
                                    }
                                } catch (error: Exception) {
                                    spectrumError = error.message ?: error.javaClass.simpleName
                                } finally {
                                    spectrumRunFlag.set(false)
                                    spectrumRunning = false
                                }
                            }
                        }
                    },
                    onStop = { spectrumRunFlag.set(false) },
                )
            }
        }
    }
}

@Composable
private fun ContextDetails(context: IioContext) {
    StatusCard(
        title = "PlutoSDR détecté",
        message = "IIOD ${context.version} · ${context.devices.size} périphérique(s) IIO",
    )
    context.description?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    Spacer(Modifier.height(4.dp))
    Text("Périphériques", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        context.devices.forEach { device -> DeviceCard(device) }
    }
}

@Composable
private fun IqBenchmarkPanel(
    frequencyMhz: String,
    onFrequencyChange: (String) -> Unit,
    sampleRateKsps: String,
    onSampleRateChange: (String) -> Unit,
    bandwidthKhz: String,
    onBandwidthChange: (String) -> Unit,
    sampleFormat: IqSampleFormat,
    onSampleFormatChange: (IqSampleFormat) -> Unit,
    onWidebandPreset: () -> Unit,
    state: BenchmarkState,
    enabled: Boolean,
    onStart: () -> Unit,
) {
    Spacer(Modifier.height(8.dp))
    Text("Test du flux IQ", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
    Text(
        "Le test configure le RX, lit I et Q pendant trois secondes et mesure le débit utile.",
        style = MaterialTheme.typography.bodySmall,
    )
    OutlinedTextField(
        value = frequencyMhz,
        onValueChange = onFrequencyChange,
        label = { Text("Fréquence RX (MHz)") },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        singleLine = true,
        enabled = enabled && state !is BenchmarkState.Running,
        modifier = Modifier.fillMaxWidth(),
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = sampleRateKsps,
            onValueChange = onSampleRateChange,
            label = { Text("Échantillonnage (kS/s)") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            singleLine = true,
            enabled = enabled && state !is BenchmarkState.Running,
            modifier = Modifier.weight(1f),
        )
        OutlinedTextField(
            value = bandwidthKhz,
            onValueChange = onBandwidthChange,
            label = { Text("Bande (kHz)") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            singleLine = true,
            enabled = enabled && state !is BenchmarkState.Running,
            modifier = Modifier.weight(1f),
        )
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(
            enabled = enabled && state !is BenchmarkState.Running,
            onClick = {
                onSampleFormatChange(
                    if (sampleFormat == IqSampleFormat.TEZUKA_CS8) {
                        IqSampleFormat.CS16
                    } else {
                        IqSampleFormat.TEZUKA_CS8
                    },
                )
            },
        ) {
            Text("Format : ${sampleFormat.label}")
        }
        Button(
            enabled = enabled && state !is BenchmarkState.Running,
            onClick = onWidebandPreset,
        ) {
            Text("Profil SR1500")
        }
    }
    Button(enabled = enabled && state !is BenchmarkState.Running, onClick = onStart) {
        Text("Tester le flux IQ")
    }
    when (state) {
        BenchmarkState.Idle -> Unit
        BenchmarkState.Running -> Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            CircularProgressIndicator()
            Text("Acquisition IQ en cours…")
        }
        is BenchmarkState.Failed -> StatusCard("Test IQ impossible", state.message, error = true)
        is BenchmarkState.Complete -> BenchmarkResultCard(state.result)
    }
}

@Composable
private fun SpectrumPanel(
    frame: SpectrumFrame?,
    running: Boolean,
    error: String?,
    enabled: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
) {
    Spacer(Modifier.height(8.dp))
    Text("Spectre en temps réel", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SpectrumChart(frame)
            if (frame != null) {
                val halfSpanMhz = frame.sampleRateHz / 2_000_000.0
                val centerMhz = frame.centerFrequencyHz / 1_000_000.0
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(String.format(Locale.FRANCE, "%.3f", centerMhz - halfSpanMhz))
                    Text(String.format(Locale.FRANCE, "%.3f MHz", centerMhz))
                    Text(String.format(Locale.FRANCE, "%.3f", centerMhz + halfSpanMhz))
                }
                Text(
                    String.format(Locale.FRANCE, "Débit reçu : %.2f MS/s", frame.megaSamplesPerSecond),
                    style = MaterialTheme.typography.bodySmall,
                )
                if (frame.nativeSummary != null) {
                    Text("zynqrx : ${frame.nativeSummary}", style = MaterialTheme.typography.bodySmall)
                    Text(
                        "PLFRAME : ${frame.nativeFramesSeen} vues · ${frame.nativeFramesBad} échecs FEC " +
                            "(dont ${frame.nativeFramesDropped} abandonnées par surcharge)",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(
                        String.format(
                            Locale.FRANCE,
                            "Temps/bloc IQ : lecture %.0f ms · zynqrx %.0f ms · TS/spectre %.0f ms",
                            frame.nativeReadMsPerBlock,
                            frame.nativeFeedMsPerBlock,
                            frame.nativePostMsPerBlock,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    frame.programSummary?.let {
                        Text("TS : $it", style = MaterialTheme.typography.bodySmall)
                    }
                    if (frame.udpTarget != null) {
                        Text(
                            "UDP ${frame.udpTarget} · ${frame.udpSentPackets} paquets envoyés" +
                                if (frame.udpDroppedPackets > 0) " · ${frame.udpDroppedPackets} perdus" else "",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        frame.udpError?.let { Text("Erreur UDP : $it", color = MaterialTheme.colorScheme.error) }
                    }
                    if (frame.nativeDroppedPackets > 0) {
                        Text(
                            "File TS native : ${frame.nativeDroppedPackets} paquet(s) perdus",
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                } else {
                if (frame.lastFullAnalysisMs != null || frame.lastQuickAnalysisMs != null) {
                    Text(
                        String.format(
                            Locale.FRANCE,
                            "Calcul QPSK : complet %s ms",
                            frame.lastFullAnalysisMs?.let { "%.0f".format(Locale.FRANCE, it) } ?: "—",
                        ),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Text(
                    "Fenêtres QPSK : ${frame.qpskAnalyzedBlocks} analysées · ${frame.qpskTrackedBlocks} suivies · ${frame.qpskSkippedBlocks} ignorées (file pleine)",
                    style = MaterialTheme.typography.bodySmall,
                )
                frame.receptionDiagnostics.let { diagnostics ->
                    if (frame.qpskAnalyzedBlocks > 0) {
                        Text(
                            "Diagnostic fenêtres : ${diagnostics.noSofWindows} sans SOF · ${diagnostics.noCompleteFecWindows} sans PLFRAME complète",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    if (diagnostics.attemptedFrames > 0) {
                        Text(
                            "PLFRAME : ${diagnostics.attemptedFrames} tentées · ${diagnostics.validFrames} valides · ${diagnostics.ldpcFailures} échecs LDPC · ${diagnostics.bchFailures} BCH · ${diagnostics.bbHeaderFailures} BBHEADER",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Text(
                            "LDPC : ${diagnostics.ldpcNotAttempted} syndromes aléatoires (non tentés) · ${diagnostics.ldpcNotConverged} tentés sans convergence (${diagnostics.ldpcStoppedAt12} arrêtés à 12 tours · ${diagnostics.ldpcRan30} allés à 30)",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Text(
                            "Trames non tentées estimées : ${diagnostics.missingFrames} · fenêtre ignorée ${diagnostics.missingInSkippedWindows} · ailleurs ${diagnostics.missingElsewhere}",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                frame.lastFullStageTiming?.let { timing ->
                    Text(
                        String.format(
                            Locale.FRANCE,
                            "Étapes QPSK : CFO %.0f · filtre %s %.0f · horloge %.0f · trame %.0f ms",
                            timing.coarseCorrectionMs,
                            if (timing.nativeFilter) "natif" else "Kotlin",
                            timing.matchedFilterMs,
                            timing.clockSearchMs,
                            timing.frameAnalysisMs,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    timing.frameTiming?.let { detail ->
                        Text(
                            String.format(
                                Locale.FRANCE,
                                "Trame : symboles %s %.0f · porteuse/MER %s %.0f · PLHEADER %.0f · FEC %.0f ms",
                                if (detail.nativeTiming) "natifs" else "Kotlin",
                                detail.symbolRecoveryMs,
                                if (detail.nativeCarrier) "natif" else "Kotlin",
                                detail.carrierAndMerMs,
                                detail.plHeaderMs,
                                detail.fecMs,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                }
                Text(
                    String.format(
                        Locale.FRANCE,
                        if (frame.nativeSummary != null)
                            "Depuis le démarrage : %d BBFRAME vérifiée(s) · %d paquets TS · dernière il y a %4\$s s"
                        else
                            "Depuis le démarrage : %d BBFRAME vérifiée(s) · %d paquets TS · dernier bloc %d trame(s) · dernière il y a %s s",
                        frame.verifiedBbFrames,
                        frame.verifiedTsPackets,
                        frame.lastFullDecodedFrames,
                        frame.lastVerifiedFrameAgeSeconds?.let { "%.1f".format(Locale.FRANCE, it) } ?: "—",
                    ),
                    style = MaterialTheme.typography.bodySmall,
                )
                if (frame.verifiedTsPackets > 0) {
                    Text(
                        String.format(
                            Locale.FRANCE,
                            "TS : %d PID(s) actifs · %d rupture(s) de continuité · %d paquets nuls · %d erreur(s) de transport",
                            frame.tsActivePids,
                            frame.tsContinuityErrors,
                            frame.tsNullPackets,
                            frame.tsTransportErrors,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    if (frame.nativeSummary == null) {
                        Text(
                            "Ruptures TS : ${frame.tsBoundaryContinuityErrors} entre BBFRAME · ${frame.tsInternalContinuityErrors} dans une BBFRAME",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                val signal = frame.detectedSignal
                if (signal != null) {
                    Text(
                        String.format(
                            Locale.FRANCE,
                            "Signal : %.6f MHz · bande %.0f kHz · SR estimé %.0f kS/s · S/B %.1f dB",
                            signal.centerFrequencyHz / 1_000_000.0,
                            signal.bandwidthHz / 1_000.0,
                            signal.estimatedSymbolRate / 1_000.0,
                            signal.snrDb,
                        ),
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.SemiBold,
                    )
                    frame.constellation?.let { constellation ->
                        Text(
                            String.format(
                                Locale.FRANCE,
                                "Synchro QPSK · CFO %+.0f Hz · MER %.1f dB",
                                constellation.frequencyOffsetHz,
                                constellation.merDb,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        constellation.plHeader?.let { header ->
                            Text(
                                String.format(
                                    Locale.FRANCE,
                                    "PLHEADER · %s · trame %s · %s · SOF %.2f · %d erreurs",
                                    modcodLabel(header.modcod),
                                    if (header.shortFrame) "courte" else "normale",
                                    if (header.pilots) "pilotes" else "sans pilotes",
                                    header.sofCorrelation,
                                    header.bitErrors,
                                ),
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.SemiBold,
                                style = MaterialTheme.typography.bodySmall,
                            )
                            header.frameLengthSymbols?.let { length ->
                                Text(
                                    if (header.adjacentSofCorrelation != null &&
                                        header.adjacentSofCorrelation >= 0.72
                                    ) {
                                        val measuredLength = header.adjacentSofSymbolIndex?.let {
                                            kotlin.math.abs(it - header.symbolIndex)
                                        }
                                        val phaseDeltaDegrees = header.adjacentSofPhaseRadians?.let {
                                            var delta = Math.toDegrees(it - header.sofPhaseRadians)
                                            while (delta > 180.0) delta -= 360.0
                                            while (delta <= -180.0) delta += 360.0
                                            delta
                                        }
                                        String.format(
                                            Locale.FRANCE,
                                            "PLFRAME verrouillée · %d symboles · mesuré %s · SOF suivant %.2f · Δφ %+.0f°",
                                            length,
                                            measuredLength?.toString() ?: "—",
                                            header.adjacentSofCorrelation,
                                            phaseDeltaDegrees ?: Double.NaN,
                                        )
                                    } else {
                                        "PLFRAME · $length symboles · second SOF en attente"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                            constellation.fecFrame?.let { fec ->
                                if (fec.mappingMs != null && fec.ldpcDecodeMs != null && fec.totalExtractMs != null) {
                                    Text(
                                        String.format(
                                            Locale.FRANCE,
                                            "Calcul FEC : total %.0f ms · mapping %.0f ms · LDPC %s %.0f ms",
                                            fec.totalExtractMs,
                                            fec.mappingMs,
                                            fec.ldpcBackend ?: "",
                                            fec.ldpcDecodeMs,
                                        ),
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                                Text(
                                    String.format(
                                        Locale.FRANCE,
                                        "XFECFRAME extraite · %d LLR · |LLR| %.1f · bits à 1 : %.1f %%",
                                        fec.llr.size,
                                        fec.meanAbsoluteLlr,
                                        fec.hardOneBits * 100.0 / fec.llr.size,
                                    ),
                                    color = MaterialTheme.colorScheme.primary,
                                    style = MaterialTheme.typography.bodySmall,
                                )
                                if (fec.ldpcFailedChecks != null && fec.ldpcTotalChecks != null) {
                                    Text(
                                        String.format(
                                            Locale.FRANCE,
                                            "LDPC 4/5 · syndrome : %d / %d faux (%.1f %%) · %s",
                                            fec.ldpcFailedChecks,
                                            fec.ldpcTotalChecks,
                                            fec.ldpcFailedChecks * 100.0 / fec.ldpcTotalChecks,
                                            fec.ldpcMapping ?: "mapping standard",
                                        ),
                                        color = if (fec.ldpcFailedChecks == 0) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.tertiary
                                        },
                                        fontWeight = FontWeight.SemiBold,
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                    if (fec.ldpcDecodedFailedChecks != null && fec.ldpcIterations != null) {
                                        Text(
                                            String.format(
                                                Locale.FRANCE,
                                                "Décodage min-sum · %d itération(s) · syndrome final : %d / %d · %s",
                                                fec.ldpcIterations,
                                                fec.ldpcDecodedFailedChecks,
                                                fec.ldpcTotalChecks,
                                                if (fec.ldpcConverged) "verrouillé" else "non convergé",
                                            ),
                                            color = if (fec.ldpcConverged) {
                                                MaterialTheme.colorScheme.primary
                                            } else {
                                                MaterialTheme.colorScheme.tertiary
                                            },
                                            fontWeight = FontWeight.SemiBold,
                                            style = MaterialTheme.typography.bodySmall,
                                        )
                                    }
                                    if (fec.bchFailedRemainderBits != null) {
                                        Text(
                                            "BCH 4/5 · reste : ${fec.bchFailedRemainderBits} bit(s) · " +
                                                if (fec.bchValid) "valide" else "invalide",
                                            color = if (fec.bchValid) {
                                                MaterialTheme.colorScheme.primary
                                            } else {
                                                MaterialTheme.colorScheme.error
                                            },
                                            fontWeight = FontWeight.SemiBold,
                                            style = MaterialTheme.typography.bodySmall,
                                        )
                                    }
                                    fec.bbFrame?.let { bb ->
                                        Text(
                                            String.format(
                                                Locale.FRANCE,
                                                "BBHEADER · CRC %s · %s · %s · roll-off %s",
                                                if (bb.crcValid) "valide" else "invalide",
                                                bb.streamType,
                                                if (bb.singleInputStream) "SIS" else "MIS ${bb.inputStreamIdentifier}",
                                                bb.rollOff,
                                            ),
                                            color = if (bb.crcValid) {
                                                MaterialTheme.colorScheme.primary
                                            } else {
                                                MaterialTheme.colorScheme.error
                                            },
                                            fontWeight = FontWeight.SemiBold,
                                            style = MaterialTheme.typography.bodySmall,
                                        )
                                        Text(
                                            String.format(
                                                Locale.FRANCE,
                                                "UPL %d bits · DFL %d bits · SYNC 0x%02X · SYNCD %d bits · %s",
                                                bb.userPacketLengthBits,
                                                bb.dataFieldLengthBits,
                                                bb.syncByte,
                                                bb.syncDistanceBits,
                                                if (bb.constantCoding) "CCM" else "ACM",
                                            ),
                                            style = MaterialTheme.typography.bodySmall,
                                        )
                                        if (bb.completeTsPackets > 0) {
                                            Text(
                                                String.format(
                                                    Locale.FRANCE,
                                                    "MPEG-TS · %d paquets complets · %d / %d CRC de paquets confirmés",
                                                    bb.completeTsPackets,
                                                    bb.verifiedTsPacketCrcs,
                                                    bb.completeTsPackets - 1,
                                                ),
                                                style = MaterialTheme.typography.bodySmall,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        ConstellationChart(constellation)
                    }
                } else {
                    Text(
                        String.format(
                            Locale.FRANCE,
                            "Aucun signal détecté · bruit %.1f dBFS · pic +%.1f dB",
                            frame.noiseFloorDb,
                            frame.peakAboveNoiseDb,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            } else {
                Text("Le tracé apparaîtra après la première FFT.", style = MaterialTheme.typography.bodySmall)
            }
            if (error != null) {
                Text(error, color = MaterialTheme.colorScheme.error)
            }
            Button(
                enabled = enabled,
                onClick = if (running) onStop else onStart,
            ) {
                Text(if (running) "Arrêter le spectre" else "Démarrer le spectre")
            }
        }
    }
}

private fun modcodLabel(modcod: Int): String = when (modcod) {
    0 -> "dummy PLFRAME"
    1 -> "QPSK 1/4"
    2 -> "QPSK 1/3"
    3 -> "QPSK 2/5"
    4 -> "QPSK 1/2"
    5 -> "QPSK 3/5"
    6 -> "QPSK 2/3"
    7 -> "QPSK 3/4"
    8 -> "QPSK 4/5"
    9 -> "QPSK 5/6"
    10 -> "QPSK 8/9"
    11 -> "QPSK 9/10"
    in 12..17 -> "8PSK (MODCOD $modcod)"
    in 18..23 -> "16APSK (MODCOD $modcod)"
    in 24..28 -> "32APSK (MODCOD $modcod)"
    else -> "MODCOD $modcod"
}

@Composable
private fun ConstellationChart(frame: ConstellationFrame) {
    Canvas(
        modifier = Modifier.fillMaxWidth().height(180.dp).background(Color(0xFF071018)),
    ) {
        val centerX = size.width / 2f
        val centerY = size.height / 2f
        drawLine(
            Color(0xFF405465),
            start = androidx.compose.ui.geometry.Offset(centerX, 0f),
            end = androidx.compose.ui.geometry.Offset(centerX, size.height),
        )
        drawLine(
            Color(0xFF405465),
            start = androidx.compose.ui.geometry.Offset(0f, centerY),
            end = androidx.compose.ui.geometry.Offset(size.width, centerY),
        )
        var index = 0
        while (index + 1 < frame.points.size) {
            val x = centerX + frame.points[index] * centerX * 0.92f
            val y = centerY - frame.points[index + 1] * centerY * 0.92f
            drawCircle(
                color = Color(0x994DD0E1),
                radius = 2.2f,
                center = androidx.compose.ui.geometry.Offset(x, y),
            )
            index += 2
        }
    }
}

@Composable
private fun SpectrumChart(frame: SpectrumFrame?) {
    Canvas(
        modifier = Modifier.fillMaxWidth().height(220.dp).background(Color(0xFF071018)),
    ) {
        for (line in 1 until 5) {
            val y = size.height * line / 5f
            drawLine(Color(0xFF263746), start = androidx.compose.ui.geometry.Offset(0f, y), end = androidx.compose.ui.geometry.Offset(size.width, y))
        }
        val bins = frame?.binsDb ?: return@Canvas
        frame.detectedSignal?.let { signal ->
            val leftHz = frame.centerFrequencyHz - frame.sampleRateHz / 2.0
            val startX = ((signal.centerFrequencyHz - signal.bandwidthHz / 2.0 - leftHz) /
                frame.sampleRateHz * size.width).toFloat().coerceIn(0f, size.width)
            val endX = ((signal.centerFrequencyHz + signal.bandwidthHz / 2.0 - leftHz) /
                frame.sampleRateHz * size.width).toFloat().coerceIn(0f, size.width)
            drawRect(
                color = Color(0x334DD0E1),
                topLeft = androidx.compose.ui.geometry.Offset(startX, 0f),
                size = androidx.compose.ui.geometry.Size(endX - startX, size.height),
            )
            val centerX = ((signal.centerFrequencyHz - leftHz) /
                frame.sampleRateHz * size.width).toFloat().coerceIn(0f, size.width)
            drawLine(
                Color(0xFFFFD43B),
                start = androidx.compose.ui.geometry.Offset(centerX, 0f),
                end = androidx.compose.ui.geometry.Offset(centerX, size.height),
                strokeWidth = 2f,
            )
        }
        val path = Path()
        bins.forEachIndexed { index, db ->
            val x = index.toFloat() / (bins.size - 1) * size.width
            val y = ((0f - db.coerceIn(-100f, 0f)) / 100f) * size.height
            if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        drawPath(path, Color(0xFF63E6BE), style = Stroke(width = 2f))
    }
}

@Composable
private fun BenchmarkResultCard(result: IqBenchmark) {
    val details = String.format(
        Locale.FRANCE,
        "%s · Pluto %.3f MS/s\nReçu %.2f MS/s · %.2f Mo/s · %.1f Mio en %.2f s\nRMS %.1f %% · crête %.1f %%",
        result.sampleFormat.label,
        result.configuredSampleRateHz / 1_000_000.0,
        result.megaSamplesPerSecond,
        result.megabytesPerSecond,
        result.bytesReceived / 1_048_576.0,
        result.elapsedSeconds,
        result.rmsPercent,
        result.peakPercent,
    )
    StatusCard("Flux IQ reçu", details)
}

private fun scaledLong(value: String, scale: Double): Long? =
    value.replace(',', '.').toDoubleOrNull()?.takeIf { it > 0.0 }?.let { (it * scale).toLong() }

@Composable
private fun DeviceCard(device: IioDevice) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(device.name ?: device.id, fontWeight = FontWeight.SemiBold)
            if (device.name != null) Text(device.id, style = MaterialTheme.typography.bodySmall)
            Text(
                "${device.channels.size} canal(aux) · " +
                    "${device.channels.count { !it.output }} entrée(s) · " +
                    "${device.channels.count { it.output }} sortie(s)",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@Composable
private fun StatusCard(title: String, message: String, error: Boolean = false) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                title,
                fontWeight = FontWeight.SemiBold,
                color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
            )
            Text(message)
        }
    }
}

