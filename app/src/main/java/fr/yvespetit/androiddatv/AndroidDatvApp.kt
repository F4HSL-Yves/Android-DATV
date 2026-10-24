package fr.yvespetit.androiddatv

import android.content.SharedPreferences
import android.content.res.Configuration
import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import fr.yvespetit.androiddatv.streaming.UdpEndpoint
import fr.yvespetit.androiddatv.streaming.AdtsHeader

private data class MainTab(val title: String, val shortLabel: String, val symbol: String)

private val mainTabs = listOf(
    MainTab("Aperçu", "Aperçu", "▣"),
    MainTab("BATC + RF", "BATC + RF", "◎"),
    MainTab("Réglages SDR", "SDR", "⌁"),
    MainTab("Réglages TS", "TS", "☷"),
)

@Composable
@OptIn(ExperimentalMaterial3Api::class)
fun AndroidDatvApp(runCodecProbeInitially: Boolean = false) {
    AndroidDatvTheme {
        val localContext = LocalContext.current
        val context = localContext.applicationContext
        val lifecycleOwner = remember(localContext) {
            checkNotNull(localContext.findComponentActivity()) { "Android-DATV doit être hébergé par une activité." }
        }
        val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
        var selectedTab by remember { mutableIntStateOf(0) }
        var showDiagnostics by remember { mutableStateOf(false) }
        var refreshKey by remember { mutableIntStateOf(0) }
        var capabilities by remember { mutableStateOf<DeviceCapabilities?>(null) }
        var probeRequest by remember { mutableIntStateOf(if (runCodecProbeInitially) 1 else 0) }
        var probeRunning by remember { mutableStateOf(false) }
        var probeReport by remember { mutableStateOf<CodecProbeReport?>(null) }
        val preferences = remember {
            context.getSharedPreferences("android_datv_settings", android.content.Context.MODE_PRIVATE)
        }
        val phoneIp = rememberPhoneIpv4Address()
        var longmyndAutomatic by remember { mutableStateOf(preferences.longmyndUsesPhoneAddress()) }
        val initialSdrSettings = remember(preferences) {
            preferences.edit().putBoolean("sdr_longmynd_ts_automatic", longmyndAutomatic).apply()
            preferences.loadSdrSettings(phoneIp)
        }
        var sdrSettings by remember { mutableStateOf(initialSdrSettings) }
        val savedUdpDestination = remember { preferences.getString("udp_destination",null) }
        var udpFollowsSdr by remember { mutableStateOf(tsDestinationFollowsSdr(savedUdpDestination,initialSdrSettings.brokerAddress,
            if(preferences.contains("udp_follows_sdr")) preferences.getBoolean("udp_follows_sdr",false) else null)) }
        var udpDestination by remember {
            mutableStateOf(tsDestinationForSdr(initialSdrSettings.brokerAddress,savedUdpDestination,udpFollowsSdr))
        }
        LaunchedEffect(udpDestination,udpFollowsSdr) {
            preferences.edit().putString("udp_destination",udpDestination).putBoolean("udp_follows_sdr",udpFollowsSdr).apply()
        }
        // Deliberately not persisted: every application launch returns to local-only mode.
        var udpEnabled by remember { mutableStateOf(false) }
        var transmissionSettings by remember {
            mutableStateOf(preferences.loadTransmissionSettings())
        }
        var mqttTelemetry by remember { mutableStateOf(MqttTelemetryState()) }
        var sdrCommandStatus by remember { mutableStateOf("Réglages locaux non envoyés") }
        var sdrInitializationStatus by remember { mutableStateOf("Initialisation non lancée") }
        // A fresh TEST install has its own preferences and must configure the
        // TS transmitter once after connecting, even without an SDR reboot.
        var startupSdrInitializationPending by remember { mutableStateOf(true) }
        var sdrSettingsBusy by remember { mutableStateOf(false) }
        var sdrRebootPending by remember { mutableStateOf(false) }
        // A tuner switch restarts the MQTT connection (new subscriptions): the automatic « Init SDR et TS »
        // must run on the new connection, otherwise the restart aborts it before the Longmynd tune.
        var tunerInitPending by remember { mutableStateOf(false) }
        val tunerInitAction = remember { arrayOf<((Boolean) -> Unit) -> Unit>({ }) }
        var pttRequested by remember { mutableStateOf(false) }
        var pttConfirmed by remember { mutableStateOf(false) }
        var pttBusy by remember { mutableStateOf(false) }
        var pendingPttReportAfter by remember { mutableStateOf<Long?>(null) }
        var pttStatus by remember { mutableStateOf("PTT au repos") }
        var longmyndTuneStatus by remember { mutableStateOf("Accord Longmynd prêt") }
        var receiveTsSource by remember { mutableStateOf(ReceiveTsSource.fromSaved(preferences.getString("receive_ts_source", null))) }
        var zynqStatus by remember { mutableStateOf("ZynqRx prêt · balise 10491,500 MHz / 1500 kS/s") }
        var zynqTuneGeneration by remember { mutableIntStateOf(0) }
        val mqttTelemetryClient = remember { MqttTelemetryClient().apply { selectReceiveSource(receiveTsSource) } }
        val cameraStreamControls = remember { CameraStreamControls() }
        val currentSdrSettings by rememberUpdatedState(sdrSettings)
        LaunchedEffect(phoneIp, longmyndAutomatic, mqttTelemetry.connected) {
            if (longmyndAutomatic && phoneIp != null && sdrSettings.longmyndTsAddress != phoneIp) {
                val previous = sdrSettings
                sdrSettings = previous.copy(longmyndTsAddress = phoneIp)
                preferences.saveSdrSettings(sdrSettings)
                if (mqttTelemetry.connected) {
                    mqttTelemetryClient.applySdrSetting(SdrSettingField.LongmyndAddress, previous, sdrSettings) { result ->
                        longmyndTuneStatus = result.fold(
                            onSuccess = { "Sortie TS Longmynd : $phoneIp:1234" },
                            onFailure = { "Échec sortie TS Longmynd : ${it.message}" },
                        )
                    }
                }
            }
        }
        val currentUdpDestination by rememberUpdatedState(udpDestination)
        LaunchedEffect(sdrRebootPending) {
            if(sdrRebootPending) {
                delay(60_000)
                if(sdrRebootPending) {
                    sdrRebootPending = false; sdrSettingsBusy = false
                    sdrInitializationStatus = "Pluto non reconnecté après le redémarrage · vérifier la connexion MQTT"
                }
            }
        }

        LaunchedEffect(mqttTelemetry.pttReportSequence) {
            if (!sdrSettings.arduinoPresent || !pttRequested) return@LaunchedEffect
            val baseline = pendingPttReportAfter
            if (baseline != null && mqttTelemetry.pttReportSequence > baseline &&
                mqttTelemetry.reportedPttActive == true
            ) {
                pendingPttReportAfter = null
                pttStatus = "PTT confirmé · activation de la sortie RF…"
                mqttTelemetryClient.setSdrMute(false) { result ->
                    pttBusy = false
                    if (result.isSuccess && pttRequested) {
                        pttConfirmed = true
                        pttStatus = "PTT actif · sortie RF active"
                    } else {
                        pttRequested = false
                        pttConfirmed = false
                        pttStatus = "Impossible d’activer la sortie RF"
                        mqttTelemetryClient.forceTransmissionOff(true) { }
                    }
                }
            } else if (pttConfirmed && mqttTelemetry.reportedPttActive == false) {
                pttRequested = false
                pttConfirmed = false
                pttBusy = false
                pttStatus = "PTT coupé par l’Arduino · sortie RF mutée"
                mqttTelemetryClient.forceTransmissionOff(true) { }
            }
        }

        LaunchedEffect(mqttTelemetry.transportBitrateBps,cameraStreamControls.running,sdrSettingsBusy) {
            val budget = mqttTelemetry.transportBitrateBps
            if(budget != null && budget in 100_000..50_000_000 && !cameraStreamControls.running && !sdrSettingsBusy &&
                budget != transmissionSettings.transportBitrateBps) {
                transmissionSettings = transmissionSettings.copy(transportBitrateBps = budget,
                    videoBitrateKbps = proposedVideoBitrateKbps(budget))
                preferences.saveTransmissionSettings(transmissionSettings)
            }
        }

        LaunchedEffect(pttRequested, pendingPttReportAfter) {
            val baseline = pendingPttReportAfter
            if (!pttRequested || baseline == null) return@LaunchedEffect
            delay(4_000)
            if (pttRequested && pendingPttReportAfter == baseline) {
                pttRequested = false
                pttConfirmed = false
                pttBusy = false
                pendingPttReportAfter = null
                pttStatus = "PTT non confirmé par l’Arduino · sortie RF maintenue muette"
                mqttTelemetryClient.forceTransmissionOff(true) { }
            }
        }

        DisposableEffect(
            mqttTelemetryClient,
            lifecycleOwner,
            sdrSettings.brokerAddress,
            sdrSettings.callsign,
            receiveTsSource,
        ) {
            var telemetryStarted = false
            // True once MQTT connected since the last deliberate start: a later onConnected is a reconnection.
            var connectedSinceStart = false
            var connectionGeneration = 0
            val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
            // Wait for the reconnection to settle (retained telemetry, Longmynd/zynqrx back after a boot), then
            // run the blue button init; retried while this connection lasts, since the receiver may start late.
            fun runReconnectInit(context: String, attempt: Int) {
                val generation = connectionGeneration
                if(attempt == 1) { sdrSettingsBusy = true; sdrInitializationStatus = "Initialisation SDR et TS $context…" }
                mainHandler.postDelayed({
                    val stillValid = telemetryStarted && generation == connectionGeneration &&
                        mqttTelemetry.connected && !cameraStreamControls.running && !pttRequested && !pttBusy
                    if(!stillValid) { if(generation == connectionGeneration) sdrSettingsBusy = false; return@postDelayed }
                    tunerInitAction[0] { ok ->
                        if(!ok && attempt < RECONNECT_INIT_ATTEMPTS && generation == connectionGeneration) {
                            sdrInitializationStatus = "Initialisation $context : nouvel essai ${attempt + 1}/$RECONNECT_INIT_ATTEMPTS…"
                            runReconnectInit(context, attempt + 1)
                        }
                    }
                }, if(attempt == 1) TUNER_INIT_DELAY_MS else RECONNECT_INIT_RETRY_MS)
            }
            val startTelemetry = {
                if (!telemetryStarted) {
                    telemetryStarted = true
                    mqttTelemetryClient.start(
                        brokerAddress = sdrSettings.brokerAddress,
                        callsign = sdrSettings.callsign,
                        onState = { mqttTelemetry = it },
                        onConnected = {
                            val settings = currentSdrSettings
                            if(settings.arduinoPresent) {
                                mqttTelemetryClient.applySdrSetting(SdrSettingField.Watchdog,settings,settings) { }
                                mqttTelemetryClient.applySdrSetting(SdrSettingField.Temperature,settings,settings) { }
                            }
                            // A Pluto reboot (ours or not) loses Longmynd's tsip/swport/SR/frequency: after any
                            // reconnection following a lost connection, redo the blue button init (22/10 09:30,
                            // only the 12 SDR parameters were resent and the init had to be done by hand).
                            val reconnectedAfterLoss = connectedSinceStart
                            connectedSinceStart = true
                            connectionGeneration++
                            val rebooted = sdrRebootPending
                            sdrRebootPending = false
                            val transmitting = cameraStreamControls.running || pttRequested || pttBusy
                            val init = mqttConnectInitialization(startupSdrInitializationPending, rebooted,
                                reconnectedAfterLoss, receiveTsSource, transmitting)
                            if(rebooted && init == MqttConnectInit.NONE) sdrSettingsBusy = false
                            if(init != MqttConnectInit.NONE) {
                                val atStartup = startupSdrInitializationPending
                                startupSdrInitializationPending = false
                                tunerInitPending = false
                                val context = when {
                                    rebooted -> "après redémarrage"
                                    atStartup -> "au démarrage"
                                    else -> "après reconnexion"
                                }
                                if(init == MqttConnectInit.FULL) {
                                    // Longmynd / Zynq externe: full init, receiver included. Without it Longmynd
                                    // kept an empty tsip and the wrong LNB port (seen 21/10 18:24).
                                    if(atStartup && !rebooted) tunerInitAction[0] { }
                                    else runReconnectInit(context, 1)
                                } else {
                                    sdrSettingsBusy = true
                                    sdrInitializationStatus = "Initialisation SDR et TS $context…"
                                    mqttTelemetryClient.initializeSdrAndTs(settings,currentUdpDestination) { result ->
                                        sdrSettingsBusy = false
                                        // Zynq interne: a Pluto reboot or lost connection killed the IIOD session,
                                        // restart RX so it reads the clock again and redoes the DDC.
                                        if(result.isSuccess && receiveTsSource == ReceiveTsSource.ZYNQRX) zynqTuneGeneration++
                                        sdrInitializationStatus = result.fold(
                                            onSuccess = { "SDR et TS initialisés $context · Pluto maintenu muet" },
                                            onFailure = { "Échec initialisation $context : ${it.message}" })
                                    }
                                }
                            }
                            if(tunerInitPending && !cameraStreamControls.running && !pttRequested && !pttBusy) {
                                tunerInitPending = false
                                // Let the new connection settle (subscriptions, retained telemetry) before
                                // running exactly what the blue button does.
                                mainHandler.postDelayed({ tunerInitAction[0] { } }, TUNER_INIT_DELAY_MS)
                            }

                        },
                    )
                }
            }
            val observer = LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_START -> startTelemetry()
                    Lifecycle.Event.ON_STOP -> {
                        telemetryStarted = false
                        // A deliberate stop is not a lost connection: no reconnect init on return.
                        connectedSinceStart = false
                        connectionGeneration++
                        pttRequested = false
                        pttConfirmed = false
                        pttBusy = false
                        pendingPttReportAfter = null
                        pttStatus = "Application en arrière-plan · RF coupée"
                        mqttTelemetryClient.forceTransmissionOff(hasArduino = true) {
                            mqttTelemetryClient.stop()
                        }
                    }
                    else -> Unit
                }
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                startTelemetry()
            }
            onDispose {
                telemetryStarted = false
                connectionGeneration++
                lifecycleOwner.lifecycle.removeObserver(observer)
                mqttTelemetryClient.stop()
            }
        }

        LaunchedEffect(refreshKey) {
            capabilities = null
            capabilities = withContext(Dispatchers.Default) {
                DeviceCapabilitiesScanner(context).scan()
            }
        }

        LaunchedEffect(capabilities, probeRequest) {
            val currentCapabilities = capabilities
            if (currentCapabilities != null && probeRequest > 0) {
                probeRunning = true
                probeReport = withContext(Dispatchers.Default) {
                    CodecProbe().run(currentCapabilities)
                }
                probeRunning = false
                probeReport?.let { report ->
                    Log.i(
                        CODEC_PROBE_LOG_TAG,
                        "${report.successfulCount}/${report.results.size} configurations réussies en ${report.elapsedMilliseconds} ms",
                    )
                    report.results.forEach { result ->
                        Log.i(
                            CODEC_PROBE_LOG_TAG,
                            "${if (result.success) "OK" else "ECHEC"} | ${result.configuration} | ${result.codecName} | ${result.detail}",
                        )
                    }
                }
            }
        }

        // Shared by the blue « Init SDR et TS » button and the tuner switch (Longmynd / Zynq externe):
        // switching tuner used to leave the Pluto process unstarted until the button was pressed.
        val initializeSdrAndTs: (onDone: (Boolean) -> Unit) -> Unit = { onDone ->
                        sdrSettingsBusy = true
                        sdrInitializationStatus = "Initialisation SDR et TS en cours…"
                        mqttTelemetryClient.initializeSdrAndTs(
                            settings = sdrSettings,
                            tsDestination = udpDestination,
                        ) { result ->
                            if(result.isFailure) {
                                sdrSettingsBusy = false
                                sdrInitializationStatus = "Échec initialisation SDR : ${result.exceptionOrNull()?.message}"
                                onDone(false)
                            } else {
                                longmyndTuneStatus = "Initialisation ${receiveTsSource.label}…"
                                mqttTelemetryClient.initializeReceiver(
                                    frequencyKHz = sdrSettings.receiveFrequencyKHz,
                                    symbolRateKSymbols = sdrSettings.receiveSymbolRateKSymbols,
                                    lnbOffsetKHz = sdrSettings.lnbOffsetKHz,
                                    tsAddress = sdrSettings.longmyndTsAddress,
                                    lnbPort = sdrSettings.lnbPort,
                                ) { receiverResult ->
                                    sdrSettingsBusy = false
                                    longmyndTuneStatus = receiverResult.fold(
                                        onSuccess = { "${receiveTsSource.label} initialisé · TS ${sdrSettings.longmyndTsAddress}:1234" },
                                        onFailure = { "Échec ${receiveTsSource.label} : ${it.message}" })
                                    sdrInitializationStatus = if(receiverResult.isSuccess)
                                        "SDR, TS et ${receiveTsSource.label} initialisés · Pluto maintenu muet"
                                        else longmyndTuneStatus
                                    onDone(receiverResult.isSuccess)
                                }
                            }
                        }
        }

        tunerInitAction[0] = initializeSdrAndTs

        Scaffold(
            topBar = {
                if (showDiagnostics || !isLandscape) {
                    TopAppBar(
                        title = { Text(if (showDiagnostics) "Diagnostic matériel" else "Android-DATV") },
                        navigationIcon = {
                            if (showDiagnostics) {
                                TextButton(onClick = { showDiagnostics = false }) { Text("Retour") }
                            }
                        },
                        actions = {
                            if (!showDiagnostics) {
                                TextButton(onClick = { showDiagnostics = true }) { Text("Matériel") }
                            }
                        },
                    )
                }
            },
            bottomBar = {
                if (!showDiagnostics) {
                    DatvBottomNavigation(
                        selectedTab = selectedTab,
                        onSelect = { selectedTab = it },
                        onDiagnostics = { showDiagnostics = true },
                        mqttTelemetry = mqttTelemetry,
                        compact = isLandscape,
                        cameraStreamControls = cameraStreamControls,
                    )
                }
            },
            containerColor = MaterialTheme.colorScheme.background,
        ) { padding ->
            if (showDiagnostics) {
                DeviceDiagnosticsScreen(
                    capabilities = capabilities,
                    probeRunning = probeRunning,
                    probeReport = probeReport,
                    onProbe = { probeRequest++ },
                    onRefresh = { refreshKey++ },
                    modifier = Modifier.padding(padding),
                )
            } else {
                MainScreen(
                    selectedTab = selectedTab,
                    cameraStreamControls = cameraStreamControls,
                    onTxFrequencyChange = { frequency ->
                        sdrSettings = sdrSettings.copy(transmitFrequencyKHz = frequency)
                        preferences.saveSdrSettings(sdrSettings)
                        mqttTelemetryClient.setTransmitFrequency(frequency) { result ->
                            sdrCommandStatus = if (result.isSuccess) "Fréquence TX envoyée" else "Échec fréquence TX"
                        }
                    },
                    onGainChange = { gain ->
                        sdrSettings = sdrSettings.copy(gainDb = gain)
                        preferences.saveSdrSettings(sdrSettings)
                        mqttTelemetryClient.setGain(gain) { result ->
                            sdrCommandStatus = if (result.isSuccess) "Gain TX envoyé" else "Échec gain TX"
                        }
                    },
                    capabilities = capabilities,
                    transmissionSettings = transmissionSettings,
                    onTransmissionSettingsChange = { value ->
                        transmissionSettings = value
                        preferences.saveTransmissionSettings(value)
                    },
                    udpEnabled = udpEnabled,
                    udpDestination = udpDestination,
                    onUdpEnabledChange = { udpEnabled = it },
                    onUdpDestinationChange = { value ->
                        udpDestination = value
                        udpFollowsSdr = value.trim() == "${sdrSettings.brokerAddress}:8282"
                        preferences.edit().putString("udp_destination", value).putBoolean("udp_follows_sdr",udpFollowsSdr).apply()
                    },
                    onApplyTsDestination = { value,complete ->
                        if(cameraStreamControls.running || sdrSettingsBusy) {
                            complete(Result.failure(IllegalStateException("Arrêter le TS avant de modifier sa destination")))
                        } else mqttTelemetryClient.applyTsDestination(value) { result ->
                            if(result.isSuccess) {
                                udpDestination = value.trim()
                                udpFollowsSdr = udpDestination == "${sdrSettings.brokerAddress}:8282"
                                preferences.edit().putString("udp_destination",udpDestination)
                                    .putBoolean("udp_follows_sdr",udpFollowsSdr).apply()
                            }
                            complete(result)
                        }
                    },
                    sdrSettings = sdrSettings,
                    receiveTsSource = receiveTsSource,
                    zynqTuneGeneration = zynqTuneGeneration,
                    zynqStatus = zynqStatus,
                    onZynqStatus = { zynqStatus = it },
                    onRestoreTxClock = { complete ->
                        mqttTelemetryClient.applySdrSetting(
                            SdrSettingField.SymbolRate, sdrSettings, sdrSettings, complete)
                    },
                    onReleasePlutoReceivers = { mqttTelemetryClient.stopPlutoReceiversAndWait() },
                    onReceiveTsSourceChange = { source ->
                        sdrSettingsBusy = true
                        cameraStreamControls.beforeReceiverChange { stopped ->
                            if(!stopped) {
                                sdrSettingsBusy = false
                                longmyndTuneStatus = "Arrêt Zynq interne incomplet · tuner inchangé"
                            } else {
                                mqttTelemetryClient.selectReceiveSource(source) { result ->
                                    sdrSettingsBusy = false
                                    if(result.isSuccess) {
                                        receiveTsSource = source
                                        preferences.edit().putString("receive_ts_source", source.name).apply()
                                        mqttTelemetry = mqttTelemetry.copy(mer = null, fec = null, modulation = null, receiveStandard = null, shortFrame = false)
                                        if(source == ReceiveTsSource.ZYNQRX) {
                                            longmyndTuneStatus = "${source.label} sélectionné"
                                            sdrInitializationStatus = "Tuner modifié · Zynq interne démarre seul"
                                            zynqStatus = "ZynqRx interne prêt"
                                            zynqTuneGeneration++
                                        } else {
                                            // Same sequence as the « Init SDR et TS » button (no TX possible here:
                                            // the tuner choice is only enabled while idle).
                                            longmyndTuneStatus = "${source.label} sélectionné · initialisation automatique…"
                                            tunerInitPending = true
                                        }
                                    } else longmyndTuneStatus = "Échec changement tuner : ${result.exceptionOrNull()?.message}"
                                }
                            }
                        }
                    },
                    phoneIp = phoneIp,
                    onSdrSettingsChange = { value ->
                        sdrSettings = value
                        preferences.saveSdrSettings(value)
                    },
                    mqttTelemetry = mqttTelemetry,
                    sdrSettingsBusy = sdrSettingsBusy,
                    onApplySdrField = { field,value,complete ->
                        if(cameraStreamControls.running || sdrSettingsBusy || pttBusy ||
                            ((pttRequested || mqttTelemetry.reportedPttActive == true) && field !in listOf(SdrSettingField.LnbOffset,SdrSettingField.LnbPort,SdrSettingField.LongmyndAddress))) {
                            complete(Result.failure(IllegalStateException("Arrêter l’émission avant de modifier ce réglage")))
                        } else {
                            val previous = sdrSettings
                            if(field == SdrSettingField.Address && (udpFollowsSdr || udpDestination.trim() == "${previous.brokerAddress}:8282")) {
                                udpFollowsSdr = true
                                udpDestination = tsDestinationForSdr(value.brokerAddress,udpDestination,true)
                                preferences.edit().putString("udp_destination",udpDestination).putBoolean("udp_follows_sdr",true).apply()
                                sdrInitializationStatus = "Adresse SDR modifiée · initialisation SDR et TS à refaire"
                            }
                            sdrSettings = value
                            if (field == SdrSettingField.LongmyndAddress) {
                                longmyndAutomatic = false
                                preferences.edit().putBoolean("sdr_longmynd_ts_automatic", false).apply()
                            }
                            preferences.saveSdrSettings(value)
                            if(field == SdrSettingField.Arduino && value.arduinoPresent && mqttTelemetry.connected) {
                                sdrSettingsBusy = true
                                mqttTelemetryClient.forceTransmissionOff(true) { off ->
                                    if(off.isFailure) { sdrSettingsBusy = false; complete(off) }
                                    else mqttTelemetryClient.applySdrSetting(SdrSettingField.Watchdog,value,value) { watchdog ->
                                        if(watchdog.isFailure) { sdrSettingsBusy = false; complete(watchdog) }
                                        else mqttTelemetryClient.applySdrSetting(SdrSettingField.Temperature,value,value) { result -> sdrSettingsBusy = false; complete(result) }
                                    }
                                }
                            } else if(!mqttTelemetry.connected || field in listOf(SdrSettingField.Callsign,SdrSettingField.Address,SdrSettingField.Arduino)) {
                                complete(Result.success(Unit))
                            } else {
                                sdrSettingsBusy = true
                                mqttTelemetryClient.applySdrSetting(field,previous,value) { result -> sdrSettingsBusy = false; complete(result) }
                            }
                        }
                    },
                    onRebootSdr = { complete ->
                        if(cameraStreamControls.running || sdrSettingsBusy || pttBusy || pttRequested || mqttTelemetry.reportedPttActive == true) {
                            complete(Result.failure(IllegalStateException("Arrêter l’émission avant de redémarrer le SDR")))
                        } else {
                            sdrRebootPending = true; sdrSettingsBusy = true
                            mqttTelemetryClient.rebootSdr { result ->
                                if(result.isFailure) { sdrRebootPending = false; sdrSettingsBusy = false }
                                complete(result)
                            }
                        }
                    },
                    sdrCommandStatus = sdrCommandStatus,
                    onApplySdrSettings = {
                        sdrCommandStatus = "Envoi de la configuration SDR…"
                        mqttTelemetryClient.publishSdrSettings(sdrSettings) { result ->
                            sdrCommandStatus = result.fold(
                                onSuccess = { "Configuration SDR envoyée" },
                                onFailure = { "Échec SDR : ${it.message ?: "erreur MQTT"}" },
                            )
                        }
                    },
                    sdrInitializationStatus = sdrInitializationStatus,
                    onInitializeSdrAndTs = { initializeSdrAndTs { } },
                    pttActive = pttRequested || mqttTelemetry.reportedPttActive == true,
                    pttBusy = pttBusy,
                    pttStatus = pttStatus,
                    onTogglePtt = {
                        sdrSettings = sdrSettings.copy(gainDb = -30)
                        preferences.saveSdrSettings(sdrSettings)
                        if (pttRequested || pttConfirmed || mqttTelemetry.reportedPttActive == true) {
                            pttRequested = false
                            pttConfirmed = false
                            pendingPttReportAfter = null
                            pttBusy = true
                            pttStatus = "Coupure RF et PTT…"
                            mqttTelemetryClient.forceTransmissionOff(sdrSettings.arduinoPresent) { result ->
                                pttBusy = false
                                pttStatus = if (result.isSuccess) "PTT au repos · sortie RF muette"
                                else "Échec arrêt RF : ${result.exceptionOrNull()?.message ?: "erreur MQTT"}"
                            }
                        } else {
                            val temperature = mqttTelemetry.paTemperatureCelsius
                            if (sdrSettings.arduinoPresent && temperature != null &&
                                temperature > sdrSettings.paTemperatureSetpoint
                            ) {
                                pttStatus = "PTT bloqué : PA %.1f °C > consigne %d °C".format(
                                    temperature,
                                    sdrSettings.paTemperatureSetpoint,
                                )
                            } else {
                                pttRequested = true
                                pttConfirmed = !sdrSettings.arduinoPresent
                                pttBusy = true
                                pendingPttReportAfter = if (sdrSettings.arduinoPresent) {
                                    mqttTelemetry.pttReportSequence
                                } else null
                                pttStatus = if (sdrSettings.arduinoPresent) {
                                    "Commande PTT ON · attente de confirmation…"
                                } else {
                                    "Activation de la sortie RF…"
                                }
                                mqttTelemetryClient.requestPttOn(sdrSettings.arduinoPresent) { result ->
                                    if (result.isFailure) {
                                        pttRequested = false
                                        pttConfirmed = false
                                        pendingPttReportAfter = null
                                        pttBusy = false
                                        pttStatus = "Échec PTT : ${result.exceptionOrNull()?.message ?: "erreur MQTT"}"
                                    } else if (!sdrSettings.arduinoPresent) {
                                        pttBusy = false
                                        pttStatus = "Sortie RF active sans Arduino"
                                    }
                                }
                            }
                        }
                    },
                    longmyndTuneStatus = longmyndTuneStatus,
                    onTuneLongmynd = {
                        if(receiveTsSource == ReceiveTsSource.ZYNQRX) {
                            zynqTuneGeneration++
                            zynqStatus = "Nouvel accord ZynqRx local…"
                        } else {
                        longmyndTuneStatus = "Accord Longmynd en cours…"
                        mqttTelemetryClient.tuneLongmynd(
                            frequencyKHz = sdrSettings.receiveFrequencyKHz,
                            symbolRateKSymbols = sdrSettings.receiveSymbolRateKSymbols,
                            lnbOffsetKHz = sdrSettings.lnbOffsetKHz,
                            tsAddress = sdrSettings.longmyndTsAddress,
                            lnbPort = sdrSettings.lnbPort,
                        ) { result ->
                            longmyndTuneStatus = result.fold(
                                onSuccess = {
                                    "Accord : %.3f MHz / %d kS/s".format(
                                        sdrSettings.receiveFrequencyKHz / 1_000.0,
                                        sdrSettings.receiveSymbolRateKSymbols,
                                    )
                                },
                                onFailure = { "Échec accord : ${it.message ?: "erreur MQTT"}" },
                            )
                        }
                        }
                    },
                    onBatcSignalSelected = { frequencyMHz, symbolRate, snapToBatcGrid, complete ->
                        val selection = if (snapToBatcGrid) SdrSettings.batcTuneSelection(frequencyMHz, symbolRate)
                            else SdrSettings.manualTuneSelection(kotlin.math.round(frequencyMHz * 1000.0).toInt(), symbolRate)
                        if (selection == null) {
                            longmyndTuneStatus = "Signal BATC hors plage ou SR non pris en charge"
                            complete(Result.failure(IllegalArgumentException(longmyndTuneStatus)))
                        } else {
                            val selectedSettings = sdrSettings.copy(
                                receiveFrequencyKHz = selection.frequencyKHz,
                                receiveSymbolRateKSymbols = selection.symbolRateKSymbols,
                            )
                            sdrSettings = selectedSettings
                            preferences.saveSdrSettings(selectedSettings)
                            if(receiveTsSource == ReceiveTsSource.ZYNQRX) {
                                zynqTuneGeneration++
                                zynqStatus = "Accord ZynqRx local : %.3f MHz / %d kS/s".format(
                                    selection.frequencyKHz / 1_000.0, selection.symbolRateKSymbols)
                                complete(Result.success(Unit))
                            } else {
                            longmyndTuneStatus = "Porteuse BATC sélectionnée · accord en cours…"
                            mqttTelemetryClient.tuneLongmynd(
                                frequencyKHz = selection.frequencyKHz,
                                symbolRateKSymbols = selection.symbolRateKSymbols,
                                lnbOffsetKHz = selectedSettings.lnbOffsetKHz,
                                tsAddress = selectedSettings.longmyndTsAddress,
                                lnbPort = selectedSettings.lnbPort,
                            ) { result ->
                                longmyndTuneStatus = result.fold(
                                    onSuccess = {
                                        "Accord BATC : %.3f MHz / %d kS/s".format(
                                            selection.frequencyKHz / 1_000.0,
                                            selection.symbolRateKSymbols,
                                        )
                                    },
                                    onFailure = { "Échec accord BATC : ${it.message ?: "erreur MQTT"}" },
                                )
                                complete(result)
                            }
                            }
                        }
                    },
                    modifier = Modifier.padding(padding),
                )
            }
        }
    }
}

@Composable
private fun DatvBottomNavigation(
    selectedTab: Int,
    onSelect: (Int) -> Unit,
    onDiagnostics: () -> Unit,
    mqttTelemetry: MqttTelemetryState,
    compact: Boolean,
    cameraStreamControls: CameraStreamControls,
) {
    if (!compact) {
        NavigationBar(containerColor = Color(0xFF111113)) {
            mainTabs.forEachIndexed { index, tab ->
                NavigationBarItem(
                    selected = selectedTab == index,
                    onClick = { onSelect(index) },
                    icon = { Text(tab.symbol) },
                    label = { Text(tab.shortLabel) },
                )
            }
        }
        return
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(Color(0xEB101012))
            .navigationBarsPadding()
            .height(38.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if(selectedTab == 0 || selectedTab == 1) {
            Column(Modifier.size(76.dp,32.dp).background(Color(0xFF303034),RoundedCornerShape(7.dp))
                .clickable(enabled=cameraStreamControls.microphoneAvailable,onClick=cameraStreamControls.togglePreviewMute),
                horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.Center) {
                val color=if(cameraStreamControls.previewMuted) DatvRed else DatvGreen
                DatvIcon(if(cameraStreamControls.previewMuted) "muted" else "sound",color,Modifier.size(16.dp))
                Text("Aperçu",color=color,fontSize=11.sp,lineHeight=12.sp)
            }
            Column(Modifier.padding(start=4.dp).size(76.dp,32.dp)
                .background(Color(0xFF303034),RoundedCornerShape(7.dp))
                .clickable(enabled=cameraStreamControls.microphoneAvailable,onClick=cameraStreamControls.toggleMicrophone),
                horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.Center) {
                val color=if(cameraStreamControls.microphoneMuted) DatvRed else DatvGreen
                DatvIcon(if(cameraStreamControls.microphoneMuted) "muted" else "sound",color,Modifier.size(16.dp))
                Text("Émission",color=color,fontSize=11.sp,lineHeight=12.sp)
            }
            Box(Modifier.padding(horizontal=10.dp).width(1.dp).height(30.dp).background(Color(0xFF77777B)))
        }
        mainTabs.forEachIndexed { index, tab ->
            val selected = selectedTab == index
            Column(
                modifier = Modifier
                    .widthIn(min = 92.dp, max = 150.dp)
                    .height(38.dp)
                    .clickable { onSelect(index) }
                    .padding(vertical = 1.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                DatvIcon(listOf("camera","globe","radio","sliders")[index],
                    if(selected) DatvBlue else MaterialTheme.colorScheme.onSurface,Modifier.size(20.dp))
                Text(
                    tab.shortLabel,
                    color = if (selected) DatvBlue else MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.labelSmall,
                    lineHeight = 12.sp,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                )
            }
        }
    }
}

@Composable
private fun MainScreen(
    selectedTab: Int,
    phoneIp: String?,
    cameraStreamControls: CameraStreamControls,
    onTxFrequencyChange: (Int) -> Unit,
    onGainChange: (Int) -> Unit,
    capabilities: DeviceCapabilities?,
    transmissionSettings: TransmissionSettings,
    onTransmissionSettingsChange: (TransmissionSettings) -> Unit,
    udpEnabled: Boolean,
    udpDestination: String,
    onUdpEnabledChange: (Boolean) -> Unit,
    onUdpDestinationChange: (String) -> Unit,
    onApplyTsDestination: (String,(Result<Unit>) -> Unit) -> Unit,
    sdrSettings: SdrSettings,
    receiveTsSource: ReceiveTsSource,
    zynqTuneGeneration: Int,
    zynqStatus: String,
    onZynqStatus: (String) -> Unit,
    onRestoreTxClock: ((Result<Unit>) -> Unit) -> Unit,
    onReleasePlutoReceivers: () -> Boolean,
    onReceiveTsSourceChange: (ReceiveTsSource) -> Unit,
    onSdrSettingsChange: (SdrSettings) -> Unit,
    mqttTelemetry: MqttTelemetryState,
    sdrSettingsBusy: Boolean,
    onApplySdrField: (SdrSettingField,SdrSettings,(Result<Unit>) -> Unit) -> Unit,
    onRebootSdr: ((Result<Unit>) -> Unit) -> Unit,
    sdrCommandStatus: String,
    onApplySdrSettings: () -> Unit,
    sdrInitializationStatus: String,
    onInitializeSdrAndTs: () -> Unit,
    pttActive: Boolean,
    pttBusy: Boolean,
    pttStatus: String,
    onTogglePtt: () -> Unit,
    longmyndTuneStatus: String,
    onTuneLongmynd: () -> Unit,
    onBatcSignalSelected: (Double, Int, Boolean, (Result<Unit>) -> Unit) -> Unit,
    modifier: Modifier = Modifier,
) {
    var batcVisited by remember { mutableStateOf(false) }
    if (selectedTab == 1) batcVisited = true
    Box(modifier.fillMaxSize()) {
    // Keep the one capture session and its SurfaceTexture at a stable size
    // when switching tabs. BATC must not dispose the transmitting camera.
    CameraPreviewCard(capabilities, transmissionSettings, udpEnabled, udpDestination,
        cameraStreamControls, { onUdpEnabledChange(true) },
        Modifier.fillMaxSize().alpha(if (selectedTab == 0) 1f else 0f),
        tsBudgetAvailable = mqttTelemetry.transportBitrateBps?.let { it > 0 } == true)
    // Retain the receive session, WebView and floating-window state after the
    // first visit. Off-screen placement prevents hidden controls intercepting
    // touches, while keeping the native decoder Surface and its size stable.
    if (batcVisited) {
        BatcScreen(
            pageVisible = selectedTab == 1,
            telemetry = mqttTelemetry,
            settings = sdrSettings,
            receiveTsSource = receiveTsSource,
            zynqTuneGeneration = zynqTuneGeneration,
            onZynqStatus = onZynqStatus,
            onRestoreTxClock = onRestoreTxClock,
            onReleasePlutoReceivers = onReleasePlutoReceivers,
            tuneStatus = if(receiveTsSource == ReceiveTsSource.ZYNQRX) zynqStatus else longmyndTuneStatus,
            onSettingsChange = onSdrSettingsChange,
            onTune = onTuneLongmynd,
            onBatcSignalSelected = onBatcSignalSelected,
            streamControls = cameraStreamControls,
            pttActive = pttActive,
            pttBusy = pttBusy,
            onTogglePtt = onTogglePtt,
            onTxFrequencyChange = onTxFrequencyChange,
            onGainChange = onGainChange,
            modifier = Modifier.fillMaxSize().retainedPageVisibility(selectedTab == 1),
        )
    }
    if(selectedTab == 2) {
        SdrSettingsPage(sdrSettings,mqttTelemetry,cameraStreamControls.running,sdrSettingsBusy,
            pttActive,pttBusy,udpDestination,sdrInitializationStatus,
            if(receiveTsSource == ReceiveTsSource.ZYNQRX) zynqStatus else longmyndTuneStatus,
            receiveTsSource,onReceiveTsSourceChange,
            onApplySdrField,onInitializeSdrAndTs,onRebootSdr,phoneIp)
    } else if (selectedTab == 3) {
        TsSettingsPage(capabilities,transmissionSettings,mqttTelemetry,cameraStreamControls,
            sdrSettingsBusy,udpDestination,onTransmissionSettingsChange,onApplyTsDestination)
    }
    }
}

/** Hide without disposing the page or changing its native surface dimensions. */
private fun Modifier.retainedPageVisibility(visible: Boolean): Modifier =
    this.alpha(if (visible) 1f else 0f)
        .then(if (visible) Modifier else Modifier.clearAndSetSemantics { })
        .layout { measurable, constraints ->
            val placeable = measurable.measure(constraints)
            layout(placeable.width, placeable.height) {
                placeable.placeRelative(if (visible) 0 else -2 * placeable.width, 0)
            }
        }


@Composable
internal fun <T> CycleSettingRow(
    title: String,
    value: T,
    options: List<T>,
    display: (T) -> String,
    onChange: (T) -> Unit,
) {
    val currentIndex = options.indexOf(value).coerceAtLeast(0)
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.SemiBold)
            Text(display(value))
        }
        Button(
            enabled = options.size > 1,
            onClick = { onChange(options[(currentIndex - 1 + options.size) % options.size]) },
        ) { Text("−") }
        Button(
            enabled = options.size > 1,
            onClick = { onChange(options[(currentIndex + 1) % options.size]) },
        ) { Text("+") }
    }
}

@Composable
internal fun StepperSettingRow(
    title: String,
    value: Int,
    range: IntRange,
    step: Int,
    unit: String,
    onChange: (Int) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.SemiBold)
            Text("$value $unit")
        }
        Button(
            enabled = value > range.first,
            onClick = { onChange((value - step).coerceAtLeast(range.first)) },
        ) { Text("−") }
        Button(
            enabled = value < range.last,
            onClick = { onChange((value + step).coerceAtMost(range.last)) },
        ) { Text("+") }
    }
}

@Composable
private fun TransportBitrateSettingRow(
    valueBps: Int,
    onChange: (Int) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text("Débit MPEG-TS", fontWeight = FontWeight.SemiBold)
            Text("%.3f kbit/s".format(valueBps / 1_000.0))
        }
        Button(
            enabled = valueBps > 100_000,
            onClick = { onChange((valueBps - 10_000).coerceAtLeast(100_000)) },
        ) { Text("−") }
        Button(
            enabled = valueBps < 50_000_000,
            onClick = { onChange((valueBps + 10_000).coerceAtMost(50_000_000)) },
        ) { Text("+") }
    }
}

@Composable
private fun CapabilitySummaryCard(capabilities: DeviceCapabilities?) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("Compatibilité de l’appareil", style = MaterialTheme.typography.titleMedium)
            if (capabilities == null) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    CircularProgressIndicator()
                    Text("Analyse du matériel…")
                }
            } else {
                val status = if (capabilities.readyForTransmitPrototype) {
                    "Socle HEVC/AAC détecté"
                } else {
                    "Compatibilité d’émission limitée"
                }
                Text(status, fontWeight = FontWeight.SemiBold)
                Text("${capabilities.cameras.size} caméra(s) • ${capabilities.hevcEncoders.size} encodeur(s) HEVC • ${capabilities.aacEncoders.size} encodeur(s) AAC")
                Text("La validation active de chaque combinaison sera ajoutée avant d’autoriser l’émission.")
            }
        }
    }
}

@Composable
private fun DeviceDiagnosticsScreen(
    capabilities: DeviceCapabilities?,
    probeRunning: Boolean,
    probeReport: CodecProbeReport?,
    onProbe: () -> Unit,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (capabilities == null) {
        Column(
            modifier = modifier
                .fillMaxSize()
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            CircularProgressIndicator()
            Text("Inventaire des caméras et codecs…")
        }
        return
    }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    "${capabilities.manufacturer} ${capabilities.model}",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text("Android ${capabilities.androidRelease} • API ${capabilities.apiLevel}")
                Text("Wi-Fi : ${yesNo(capabilities.network.wifi)} • Ethernet : ${yesNo(capabilities.network.ethernet)} • Réseau mobile : ${yesNo(capabilities.network.mobileData)}")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = onRefresh, enabled = !probeRunning) { Text("Réanalyser") }
                    Button(onClick = onProbe, enabled = !probeRunning) {
                        Text(if (probeRunning) "Test en cours…" else "Tester les encodeurs")
                    }
                }
            }
        }

        if (probeRunning) {
            item {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.padding(16.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        CircularProgressIndicator()
                        Column {
                            Text("Validation active", fontWeight = FontWeight.SemiBold)
                            Text("Initialisation HEVC et encodage AAC en cours…")
                        }
                    }
                }
            }
        } else if (probeReport != null) {
            item {
                SectionTitle(
                    "Validation active (${probeReport.successfulCount}/${probeReport.results.size})"
                )
            }
            items(
                items = probeReport.results,
                key = { "${it.category}-${it.configuration}-${it.codecName}" },
            ) { result ->
                DiagnosticCard(
                    title = "${if (result.success) "Compatible" else "Indisponible"} • ${result.configuration}",
                    lines = listOf(result.codecName, result.detail),
                )
            }
        }

        if (capabilities.warnings.isNotEmpty()) {
            item { SectionTitle("Points d’attention") }
            items(capabilities.warnings) { warning ->
                DiagnosticCard(title = "Attention", lines = listOf(warning))
            }
        }

        item { SectionTitle("Caméras (${capabilities.cameras.size})") }
        items(capabilities.cameras, key = { it.id }) { camera ->
            DiagnosticCard(
                title = "Caméra ${camera.facing} • ${camera.id}",
                lines = listOf(
                    "Niveau : ${camera.hardwareLevel}",
                    "Résolution maximale : ${camera.maximumResolution}",
                    "Cadences : ${camera.fpsRanges.joinToString().ifBlank { "Non annoncées" }}",
                    "Flash : ${yesNo(camera.hasFlash)} • Capteur manuel : ${yesNo(camera.supportsManualSensor)} • Traitement manuel : ${yesNo(camera.supportsManualPostProcessing)}",
                ),
            )
        }

        item { SectionTitle("Codecs vidéo (${capabilities.videoCodecs.size})") }
        items(capabilities.videoCodecs, key = { "${it.name}-${it.mimeType}-${it.isEncoder}" }) { codec ->
            val presets = codec.supportedPresets.entries.joinToString { (name, rates) ->
                "$name ${rates.joinToString("/")} ips"
            }.ifBlank { "Aucun profil DATV annoncé" }
            DiagnosticCard(
                title = "${if (codec.isEncoder) "Encodeur" else "Décodeur"} ${videoCodecName(codec.mimeType)}",
                lines = listOf(
                    codec.name,
                    "Implémentation : ${codec.implementation}",
                    "Entrée Surface : ${yesNo(codec.usesSurfaceInput)}",
                    "Débit : ${codec.bitrateRange}",
                    "Modes : ${codec.bitrateModes.joinToString().ifBlank { "Sans objet ou non annoncés" }}",
                    "Profils DATV : $presets",
                ),
            )
        }

        item { SectionTitle("Codecs audio (${capabilities.audioCodecs.size})") }
        items(capabilities.audioCodecs, key = { "${it.name}-${it.mimeType}-${it.isEncoder}" }) { codec ->
            DiagnosticCard(
                title = "${if (codec.isEncoder) "Encodeur" else "Décodeur"} ${audioCodecName(codec.mimeType)}",
                lines = listOf(
                    codec.name,
                    "Implémentation : ${codec.implementation}",
                    "Fréquences : ${codec.sampleRates.joinToString().ifBlank { "Non annoncées" }} Hz",
                    "Débit : ${codec.bitrateRange}",
                    "Canaux maximum : ${codec.maximumChannels ?: "Non annoncé"}",
                ),
            )
        }
        item { Spacer(Modifier.height(12.dp)) }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Column(modifier = Modifier.padding(top = 8.dp)) {
        Text(text, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
        HorizontalDivider(modifier = Modifier.padding(top = 6.dp))
    }
}

@Composable
private fun DiagnosticCard(title: String, lines: List<String>) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            lines.forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
        }
    }
}

private fun yesNo(value: Boolean) = if (value) "oui" else "non"

private fun videoCodecName(mimeType: String) = when (mimeType) {
    "video/hevc" -> "HEVC/H.265"
    "video/avc" -> "H.264/AVC"
    else -> mimeType
}

private fun audioCodecName(mimeType: String) = when (mimeType) {
    "audio/mp4a-latm" -> "AAC"
    "audio/mpeg" -> "MPEG Audio"
    "audio/mpeg-l2" -> "MPEG-2 Audio"
    else -> mimeType
}

private fun SharedPreferences.loadTransmissionSettings(): TransmissionSettings {
    val defaults = TransmissionSettings()
    val savedResolution = getString("resolution", defaults.resolutionLabel)
        ?.takeIf { label -> datvVideoPresets.any { it.label == label } }
        ?: defaults.resolutionLabel
    return TransmissionSettings(
        resolutionLabel = savedResolution,
        videoFrameRate = getInt("video_frame_rate", defaults.videoFrameRate).coerceIn(5, 30),
        videoBitrateKbps = getInt("video_bitrate_kbps", defaults.videoBitrateKbps).coerceIn(40, 20_000),
        audioSampleRate = getInt("audio_sample_rate", defaults.audioSampleRate)
            .takeIf { it in AdtsHeader.supportedSampleRates && it <= 48_000 }
            ?: defaults.audioSampleRate,
        audioBitrateKbps = getInt("audio_bitrate_kbps", defaults.audioBitrateKbps).coerceIn(8, 320),
        transportBitrateBps = if (contains("transport_bitrate_bps")) {
            getInt("transport_bitrate_bps", defaults.transportBitrateBps)
                .coerceIn(100_000, 50_000_000)
        } else {
            getInt("transport_bitrate_kbps", defaults.transportBitrateKbps)
                .coerceIn(100, 50_000) * 1_000
        },
        videoPtsPcrDelayMilliseconds = getInt(
            "video_pts_pcr_delay_ms",
            defaults.videoPtsPcrDelayMilliseconds,
        ).coerceIn(500, 3_000),
        audioDelayMilliseconds = getInt("audio_delay_ms", defaults.audioDelayMilliseconds)
            .coerceIn(-1_000, 3_000),
        antiDriftSafetyMarginMilliseconds = getInt("anti_drift_margin_ms",defaults.antiDriftSafetyMarginMilliseconds)
            .coerceIn(0,getInt("video_pts_pcr_delay_ms",defaults.videoPtsPcrDelayMilliseconds).coerceIn(500,3000)),
        videoBurstConstraint = VideoBurstConstraint.entries.firstOrNull { it.name == getString("video_burst_constraint",null) } ?: defaults.videoBurstConstraint,
        bannerEnabled = getBoolean("banner_enabled",defaults.bannerEnabled),
        bannerText = getString("banner_text",defaults.bannerText).orEmpty().take(300),
        bannerCrossingDuration = getInt("banner_duration",10).coerceIn(3,60),
    )
}

private fun SharedPreferences.saveTransmissionSettings(settings: TransmissionSettings) {
    edit()
        .putString("resolution", settings.resolutionLabel)
        .putInt("video_frame_rate", settings.videoFrameRate)
        .putInt("video_bitrate_kbps", settings.videoBitrateKbps)
        .putInt("audio_sample_rate", settings.audioSampleRate)
        .putInt("audio_bitrate_kbps", settings.audioBitrateKbps)
        .putInt("transport_bitrate_bps", settings.transportBitrateBps)
        .putInt("video_pts_pcr_delay_ms", settings.videoPtsPcrDelayMilliseconds)
        .putInt("audio_delay_ms", settings.audioDelayMilliseconds)
        .putInt("anti_drift_margin_ms",settings.antiDriftSafetyMarginMilliseconds)
        .putString("video_burst_constraint",settings.videoBurstConstraint.name)
        .putBoolean("banner_enabled",settings.bannerEnabled)
        .putString("banner_text",settings.bannerText.take(300))
        .putInt("banner_duration",settings.bannerCrossingDuration)
        .apply()
}

private const val CODEC_PROBE_LOG_TAG = "AndroidDatvCodecProbe"

/** Delay between the MQTT reconnection that follows a tuner switch and the automatic « Init SDR et TS ». */
private const val TUNER_INIT_DELAY_MS = 1_500L
private const val RECONNECT_INIT_ATTEMPTS = 3
private const val RECONNECT_INIT_RETRY_MS = 5_000L
