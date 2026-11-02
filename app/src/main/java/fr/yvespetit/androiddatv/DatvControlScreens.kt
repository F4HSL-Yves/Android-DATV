package fr.yvespetit.androiddatv

import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.Gravity
import android.widget.FrameLayout
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import java.util.Locale
import kotlin.math.roundToInt
import fr.yvespetit.androiddatv.streaming.LongmyndTsReceiver
import fr.yvespetit.androiddatv.streaming.LongmyndTsState
import fr.yvespetit.androiddatv.streaming.LongmyndAudioDecoder
import fr.yvespetit.androiddatv.streaming.LongmyndVideoDecoder
import fr.yvespetit.androiddatv.streaming.LongmyndVideoState
import fr.yvespetit.androiddatv.streaming.ReturnPlaybackClock
import fr.yvespetit.androiddatv.streaming.UdpEndpoint
import fr.yvespetit.dvbs2rx.iio.PlutoDdc

@Composable
internal fun BatcScreen(
    pageVisible: Boolean,
    telemetry: MqttTelemetryState,
    settings: SdrSettings,
    receiveTsSource: ReceiveTsSource,
    zynqTuneGeneration: Int,
    onZynqStatus: (String) -> Unit,
    onRestoreTxClock: ((Result<Unit>) -> Unit) -> Unit,
    onReleasePlutoReceivers: () -> Boolean,
    tuneStatus: String,
    onSettingsChange: (SdrSettings) -> Unit,
    onTune: () -> Unit,
    /** (MHz, kS/s, snap to the BATC grid, completion) */
    onBatcSignalSelected: (Double, Int, Boolean, (Result<Unit>) -> Unit) -> Unit,
    streamControls: CameraStreamControls,
    pttActive: Boolean,
    pttBusy: Boolean,
    onTogglePtt: () -> Unit,
    onTxFrequencyChange: (Int) -> Unit,
    onGainChange: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val activity = remember(context) { context.findComponentActivity() }
    var tsState by remember { mutableStateOf(LongmyndTsState()) }
    var videoState by remember { mutableStateOf(LongmyndVideoState()) }
    var zynqMerDb by remember { mutableStateOf<Float?>(null) }
    var zynqMerThresholdDb by remember { mutableStateOf<String?>(null) }
    var receiverEnabled by remember { mutableStateOf(true) }
    var tuning by remember { mutableStateOf(false) }
    var txPending by remember { mutableStateOf(false) }
    // FPGA DDC at the TX clock: RX and TX run together (full duplex).
    var zynqFullDuplex by remember { mutableStateOf(false) }
    // AD9361 clock imposed by the running TX (32 × SR TX); the RX session restarts when it changes.
    var zynqTxClockHz by remember { mutableStateOf<Long?>(null) }
    // Bumped after each TX clock: the RX stopped before the PTT must restart even when the
    // clock value is unchanged (camera TS still running between two PTTs).
    var zynqRxRestart by remember { mutableIntStateOf(0) }
    val transmitting = streamControls.running || pttActive || pttBusy || txPending
    val rxSuspendedForTx = receiveTsSource == ReceiveTsSource.ZYNQRX && !zynqFullDuplex && transmitting
    var tuneGeneration by remember { mutableIntStateOf(0) }
    var windowMode by remember { mutableStateOf(RfWindowMode.Standard) }
    var returnWindowRequested by remember { mutableStateOf(false) }
    var returnWindowPosition by remember { mutableStateOf<Offset?>(null) }
    var returnCanvasSize by remember { mutableStateOf(IntSize.Zero) }
    var returnWindowSize by remember { mutableStateOf(IntSize.Zero) }
    var returnAudioMuted by remember { mutableStateOf(false) }
    val returnWindowInsetPx = with(LocalDensity.current) { 8.dp.toPx() }
    val playbackClock = remember(receiveTsSource) { ReturnPlaybackClock() }
    val videoDecoder = remember(playbackClock) { LongmyndVideoDecoder(playbackClock) { videoState = it } }
    val audioDecoder = remember(playbackClock) { LongmyndAudioDecoder(playbackClock) { } }
    val tsReceiver = remember(context.applicationContext, videoDecoder, audioDecoder) {
        LongmyndTsReceiver(
            context = context.applicationContext,
            onState = { tsState = it },
            onVideoAccessUnit = videoDecoder::consume,
            onAudioAccessUnit = audioDecoder::consume,
            onStreamRestart = {
                playbackClock.reset()
                videoDecoder.reset()
                audioDecoder.reset()
            },
        )
    }
    val currentOnZynqStatus by rememberUpdatedState(onZynqStatus)
    val currentReleasePlutoReceivers by rememberUpdatedState(onReleasePlutoReceivers)
    val zynqSource = remember {
        ZynqRxTsSource(
            onStatus = { currentOnZynqStatus(it) },
            onMer = { mer, threshold ->
                zynqMerDb = mer
                zynqMerThresholdDb = threshold
            },
            onFullDuplex = { zynqFullDuplex = it },
            releasePlutoReceivers = { currentReleasePlutoReceivers() },
        )
    }
    fun prepareTxAfterRx(onReady: (Boolean) -> Unit) {
        txPending = true
        zynqSource.stopAndThen { stopped ->
            if (!stopped) {
                onReady(false)
                txPending = false
            } else onRestoreTxClock { result ->
                if (result.isFailure) onZynqStatus("Horloge TX non rétablie · émission non lancée")
                else {
                    // Restart RX at the TX clock: full duplex if the DDC still fits (D >= 2).
                    zynqFullDuplex = true
                    zynqTxClockHz = PlutoDdc.expectedTxClockHz(settings.symbolRate)
                    zynqRxRestart++
                }
                onReady(result.isSuccess)
                txPending = false
            }
        }
    }
    SideEffect {
        zynqSource.transmitting = transmitting
        tsReceiver.streamRestartGapNanos = tsRestartGapNanos(receiveTsSource, settings.receiveSymbolRateKSymbols)
        streamControls.beforeReceiverChange = zynqSource::stopAndThen
        streamControls.beforeTransmission = { done ->
            if (txPending) done(false)
            // The TX clock is always applied, as in the normal app; never kept at 8 MS/s.
            else if (receiveTsSource == ReceiveTsSource.ZYNQRX) prepareTxAfterRx(done)
            else done(true)
        }
    }
    LaunchedEffect(rxSuspendedForTx) {
        if (rxSuspendedForTx) onZynqStatus("ZynqRx suspendu pendant l’émission")
    }
    // End of TX: restart RX so it re-reads the clock (the Pluto may change it again).
    LaunchedEffect(transmitting) {
        if (!transmitting) zynqTxClockHz = null
    }
    val receiveAddress = if(receiveTsSource == ReceiveTsSource.ZYNQRX) "127.0.0.1" else settings.longmyndTsAddress
    DisposableEffect(videoDecoder) {
        onDispose { videoDecoder.release() }
    }
    DisposableEffect(audioDecoder) {
        audioDecoder.setMuted(false)
        onDispose { audioDecoder.release() }
    }
    DisposableEffect(tsReceiver, activity, receiveAddress, receiverEnabled, tuning, tuneGeneration, rxSuspendedForTx) {
        var started = false
        val startReceiver = {
            if (!started && receiverEnabled && !tuning && !rxSuspendedForTx) {
                started = true
                tsReceiver.start(receiveAddress)
            }
        }
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> startReceiver()
                Lifecycle.Event.ON_STOP -> {
                    started = false
                    tsReceiver.stop()
                }
                else -> Unit
            }
        }
        activity?.lifecycle?.addObserver(observer)
        if (activity?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.STARTED) != false) {
            startReceiver()
        }
        onDispose {
            activity?.lifecycle?.removeObserver(observer)
            tsReceiver.stop()
        }
    }
    DisposableEffect(zynqSource, activity, receiveTsSource, settings.brokerAddress,
        settings.receiveFrequencyKHz, settings.receiveSymbolRateKSymbols, settings.lnbOffsetKHz, zynqTuneGeneration, tuning,
        rxSuspendedForTx, zynqTxClockHz, zynqRxRestart) {
        val startSource = {
            if(receiveTsSource == ReceiveTsSource.ZYNQRX && !tuning && !rxSuspendedForTx)
                zynqSource.start(settings.brokerAddress, settings.receiveFrequencyKHz,
                    settings.receiveSymbolRateKSymbols, settings.lnbOffsetKHz, zynqTxClockHz)
        }
        val observer = LifecycleEventObserver { _, event ->
            when(event) {
                Lifecycle.Event.ON_START -> startSource()
                Lifecycle.Event.ON_STOP -> zynqSource.stop()
                else -> Unit
            }
        }
        activity?.lifecycle?.addObserver(observer)
        if(activity?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.STARTED) != false) startSource()
        onDispose {
            activity?.lifecycle?.removeObserver(observer)
            zynqSource.stop()
        }
    }
    fun selectStation(frequency: Double, sr: Int, snapToBatcGrid: Boolean = true) {
        val valid = if (snapToBatcGrid) SdrSettings.batcTuneSelection(frequency,sr)
            else SdrSettings.manualTuneSelection(kotlin.math.round(frequency * 1000.0).toInt(), sr)
        if(valid == null) return
        val generation = ++tuneGeneration
        tuning = true
        receiverEnabled = true
        // Close the old socket before invalidating decode tasks; any residual
        // datagrams and queued compressed/decoded pictures belong to the old tune.
        tsReceiver.stop()
        videoDecoder.reset()
        audioDecoder.reset()
        playbackClock.reset()
        tsState = LongmyndTsState(status = "En attente du TS",address = receiveAddress)
        videoState = LongmyndVideoState(status = "En attente du TS")
        onBatcSignalSelected(frequency,sr,snapToBatcGrid) { result ->
            if(generation == tuneGeneration) {
                if(result.isSuccess) tuning = false
                else videoState = LongmyndVideoState(status = "Erreur accord : ${result.exceptionOrNull()?.message}")
            }
        }
    }
    val browserController = remember { BatcWebController() }
    Column(modifier.background(Color.Black)) {
        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f).onSizeChanged { returnCanvasSize = it }) {
            BatcWebView(controller = browserController, onSignalSelected = { frequency, sr ->
                if (!pageVisible) return@BatcWebView
                returnWindowRequested = true
                selectStation(frequency, sr)
            }, modifier = Modifier.fillMaxSize())
            if (returnWindowRequested) {
                val fullScreen = windowMode == RfWindowMode.FullScreen
                val pipWidth = minOf(maxWidth * 0.38f, 420.dp,
                    ((maxHeight - 90.dp).coerceAtLeast(0.dp) * (16f / 9f))).coerceAtLeast(210.dp)
                val windowWidth = if(windowMode == RfWindowMode.Minimized) minOf(290.dp, maxWidth - 16.dp) else pipWidth
                val defaultPosition = Offset(
                    (returnCanvasSize.width - returnWindowSize.width - returnWindowInsetPx).coerceAtLeast(returnWindowInsetPx),
                    returnWindowInsetPx)
                val displayedPosition = clampReturnWindowPosition(returnWindowPosition ?: defaultPosition,
                    returnCanvasSize, returnWindowSize, returnWindowInsetPx)
                val windowModifier = if(fullScreen) Modifier.fillMaxSize() else Modifier
                    .offset { IntOffset(displayedPosition.x.roundToInt(), displayedPosition.y.roundToInt()) }
                    .sizeIn(maxHeight = maxHeight - 16.dp).width(windowWidth)
                    .onSizeChanged { returnWindowSize = it }
                    .pointerInput(returnCanvasSize, returnWindowSize) {
                        var dragPosition = displayedPosition
                        detectDragGestures(onDragStart = { dragPosition = returnWindowPosition ?: displayedPosition },
                            onDrag = { change, amount ->
                                change.consume()
                                dragPosition = clampReturnWindowPosition(dragPosition + amount,
                                    returnCanvasSize, returnWindowSize, returnWindowInsetPx)
                                returnWindowPosition = dragPosition
                            })
                    }
                RfReturnWindow(mode = windowMode, settings = settings, telemetry = telemetry, ts = tsState,
                    receiveTsSource = receiveTsSource, zynqMerDb = zynqMerDb,
                    zynqMerThresholdDb = zynqMerThresholdDb,
                    video = videoState, muted = returnAudioMuted,
                    onMode = { windowMode = it },
                    onTune = { frequency, sr ->
                        // Manual stepper: exact kHz, not rounded back to the BATC 12.5/25 kHz grid.
                        selectStation(frequency / 1000.0, sr, snapToBatcGrid = false)
                    },
                    onMute = { returnAudioMuted = !returnAudioMuted; audioDecoder.setMuted(returnAudioMuted) },
                    onReceiver = {
                        receiverEnabled = !receiverEnabled
                        if(!receiverEnabled) {
                            playbackClock.reset()
                            videoDecoder.reset()
                            audioDecoder.reset()
                        }
                    }, modifier = windowModifier) { pictureModifier ->
                    LongmyndReturnVideo(decoder = videoDecoder, state = videoState,
                        pageVisible = pageVisible,
                        zoomEnabled = fullScreen,
                        zoomResetKey = tuneGeneration,
                        onSingleTap = { windowMode = RfWindowMode.Standard },
                        waitingStatus = when {
                            !receiverEnabled -> "Retour RF arrêté"
                            videoState.status.startsWith("Erreur accord") -> videoState.status
                            tuning || tsState.datagrams == 0L -> "En attente du TS"
                            tsState.videoCodec == null -> "TS reçu • attente de la piste vidéo"
                            else -> videoState.status
                        }, modifier = pictureModifier)
                }
            }
        }
        BatcTransmissionBar(settings, telemetry, streamControls, pttActive, pttBusy,
            onTxFrequencyChange, onGainChange, {
                if (txPending) Unit
                else if (!pttActive && receiveTsSource == ReceiveTsSource.ZYNQRX) {
                    prepareTxAfterRx { ready -> if (ready) onTogglePtt() }
                } else onTogglePtt()
            })
    }
}
@Composable
private fun LongmyndReturnVideo(
    decoder: LongmyndVideoDecoder,
    state: LongmyndVideoState,
    pageVisible: Boolean,
    zoomEnabled: Boolean,
    zoomResetKey: Int,
    onSingleTap: () -> Unit,
    waitingStatus: String,
    modifier: Modifier = Modifier,
) {
    var zoomScale by remember(zoomEnabled, zoomResetKey) { mutableStateOf(1f) }
    var zoomOffset by remember(zoomEnabled, zoomResetKey) { mutableStateOf(Offset.Zero) }
    var viewportSize by remember { mutableStateOf(IntSize.Zero) }
    val zoomGestures = if (zoomEnabled) Modifier
        .pointerInput(zoomResetKey) {
            detectTapGestures(onDoubleTap = { zoomScale = 1f; zoomOffset = Offset.Zero },
                onTap = { onSingleTap() })
        }
        .pointerInput(zoomResetKey) {
            detectTransformGestures { _, pan, zoom, _ ->
                zoomScale = (zoomScale * zoom).coerceIn(1f,4f)
                zoomOffset = boundedRfZoomOffset(zoomOffset + pan, zoomScale, viewportSize)
            }
        } else Modifier
    Card(
        modifier = modifier,
        shape = RoundedCornerShape(0.dp),
        colors = CardDefaults.cardColors(containerColor = Color.Black),
    ) {
        BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black)
            .onSizeChanged { viewportSize = it }.then(zoomGestures)) {
            val ratio = state.displayAspectRatio.takeIf { it.isFinite() && it > 0f } ?: (16f / 9f)
            val pictureWidth = minOf(maxWidth, maxHeight * ratio)
            val pictureHeight = pictureWidth / ratio
            val pictureWidthPx = with(LocalDensity.current) { pictureWidth.roundToPx() }
            val pictureHeightPx = with(LocalDensity.current) { pictureHeight.roundToPx() }
            // A tuner change creates a new decoder (new playback clock): recreate the SurfaceView
            // so its callbacks hand the surface to that decoder, not to the released one
            // ("H264 reçu • aperçu RF non disponible" after switching to Longmynd).
            key(decoder) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { context ->
                    // Transform the native SurfaceView inside a clipped viewport:
                    // no TextureView copy and no decoder restart for zoom/pan.
                    FrameLayout(context).apply {
                        clipChildren = true
                        clipToPadding = true
                        addView(SurfaceView(context).apply {
                        // Let SurfaceFlinger present decoded frames directly.
                        // TextureView adds a GPU-copy/composition step which
                        // visibly judders for the 50 fps H.264 beacon.
                        setZOrderMediaOverlay(true)
                        keepScreenOn = true
                        holder.addCallback(object : SurfaceHolder.Callback {
                            override fun surfaceCreated(holder: SurfaceHolder) {
                                decoder.setSurface(holder.surface, ownsSurface = false)
                            }

                            override fun surfaceChanged(
                                holder: SurfaceHolder,
                                format: Int,
                                width: Int,
                                height: Int,
                            ) = Unit

                            override fun surfaceDestroyed(holder: SurfaceHolder) {
                                decoder.setSurface(null, ownsSurface = false)
                            }
                        })
                        }, FrameLayout.LayoutParams(pictureWidthPx, pictureHeightPx, Gravity.CENTER))
                    }
                },
                update = { viewport ->
                    val surface = viewport.getChildAt(0) as SurfaceView
                    val params = surface.layoutParams as FrameLayout.LayoutParams
                    if (params.width != pictureWidthPx || params.height != pictureHeightPx) {
                        params.width = pictureWidthPx; params.height = pictureHeightPx
                        surface.layoutParams = params
                    }
                    surface.scaleX = zoomScale
                    surface.scaleY = zoomScale
                    val offset = boundedRfZoomOffset(zoomOffset, zoomScale, viewportSize)
                    surface.translationX = offset.x
                    surface.translationY = offset.y
                    // Keep the decoder Surface alive while making the waiting
                    // message visible until a first picture is rendered.
                    surface.alpha = if (pageVisible && state.decodedFrames > 0L) 1f else 0f
                    surface.keepScreenOn = pageVisible
                },
            )
            }
            if (state.decodedFrames == 0L || state.status.startsWith("Erreur") ||
                state.status.contains("indisponible")
            ) {
                Text(
                    waitingStatus,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .background(Color(0xB0000000))
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    color = Color.White,
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                )
            }
        }
    }
}

internal fun clampReturnWindowPosition(
    requested: Offset,
    canvasSize: IntSize,
    windowSize: IntSize,
    insetPx: Float,
): Offset {
    if (canvasSize == IntSize.Zero || windowSize == IntSize.Zero) return requested
    val maximumX = (canvasSize.width - windowSize.width - insetPx).coerceAtLeast(insetPx)
    val maximumY = (canvasSize.height - windowSize.height - insetPx).coerceAtLeast(insetPx)
    return Offset(
        x = requested.x.coerceIn(insetPx, maximumX),
        y = requested.y.coerceIn(insetPx, maximumY),
    )
}


internal fun LazyListScope.sdrItems(
    settings: SdrSettings,
    transportBitrateBps: Int,
    telemetry: MqttTelemetryState,
    commandStatus: String,
    onApplySettings: () -> Unit,
    tsDestination: String,
    initializationStatus: String,
    onInitialize: () -> Unit,
    pttActive: Boolean,
    pttBusy: Boolean,
    pttStatus: String,
    onTogglePtt: () -> Unit,
    onSettingsChange: (SdrSettings) -> Unit,
) {
    item {
        StatusCard(
            title = "Connexion SDR",
            status = telemetry.status + (telemetry.queueValue?.let { " • Queue $it" } ?: ""),
        ) {
            OutlinedTextField(
                value = settings.callsign,
                onValueChange = { onSettingsChange(settings.copy(callsign = it.uppercase(Locale.ROOT).take(16))) },
                modifier = Modifier.weight(1f),
                label = { Text("Call") },
                singleLine = true,
            )
            OutlinedTextField(
                value = settings.brokerAddress,
                onValueChange = { onSettingsChange(settings.copy(brokerAddress = it.take(64))) },
                modifier = Modifier.weight(1.35f),
                label = { Text("Adresse SDR") },
                singleLine = true,
            )
        }
    }
    item {
        DatvSectionCard("Émission") {
            FrequencySettingRow(
                valueKHz = settings.transmitFrequencyKHz,
                onChange = { onSettingsChange(settings.copy(transmitFrequencyKHz = it)) },
            )
            StepperSettingRow(
                title = "Gain",
                value = settings.gainDb,
                range = -50..0,
                step = 1,
                unit = "dB",
                onChange = { onSettingsChange(settings.copy(gainDb = it)) },
            )
            CycleSettingRow(
                title = "Mode",
                value = settings.transmissionMode,
                options = SdrSettings.transmissionModes,
                display = { it },
                onChange = { onSettingsChange(settings.copy(transmissionMode = it)) },
            )
            CycleSettingRow(
                title = "Modulation",
                value = settings.modulation,
                options = SdrSettings.modulations,
                display = { it.uppercase(Locale.ROOT) },
                onChange = { modulation ->
                    val allowed = SdrSettings.allowedFecs(modulation, settings.frame)
                    onSettingsChange(settings.copy(modulation = modulation, fec = settings.fec.takeIf { it in allowed } ?: "56"))
                },
            )
            CycleSettingRow(
                title = "FEC",
                value = settings.fec,
                options = settings.allowedFecs,
                display = { "${it.first()}/${it.drop(1)}" },
                onChange = { onSettingsChange(settings.copy(fec = it)) },
            )
            CycleSettingRow(
                title = "SR",
                value = settings.symbolRate,
                options = SdrSettings.symbolRates,
                display = { "${it / 1_000} kS/s" },
                onChange = { onSettingsChange(settings.copy(symbolRate = it)) },
            )
            CycleSettingRow(
                title = "Trame",
                value = settings.frame,
                options = SdrSettings.frameTypes,
                display = { if (it == "long") "Longue" else "Courte" },
                onChange = { frame ->
                    val allowed = SdrSettings.allowedFecs(settings.modulation, frame)
                    onSettingsChange(settings.copy(frame = frame, fec = settings.fec.takeIf { it in allowed } ?: allowed.first()))
                },
            )
            ToggleSettingRow("Pilotes", settings.pilotsEnabled) {
                onSettingsChange(settings.copy(pilotsEnabled = it))
            }
            Button(
                onClick = onApplySettings,
                enabled = telemetry.connected,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Appliquer au Pluto")
            }
            Text(commandStatus, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    item {
        DatvSectionCard("Commande PTT") {
            ToggleSettingRow("Arduino présent", settings.arduinoPresent) {
                onSettingsChange(settings.copy(arduinoPresent = it))
            }
            Text(
                if (settings.arduinoPresent) {
                    "PTT piloté par l’Arduino avec confirmation de son état."
                } else {
                    "Sans Arduino, le PTT commandera directement le mute du Pluto."
                },
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Button(
                onClick = onTogglePtt,
                enabled = telemetry.connected && !pttBusy,
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (pttActive) DatvRed else DatvGreen,
                    contentColor = Color.White,
                ),
            ) {
                Text(if (pttActive) "PTT ON · Couper" else "PTT OFF · Activer")
            }
            Text(pttStatus, color = MaterialTheme.colorScheme.onSurfaceVariant)
            HorizontalDivider()
            Text("Budget TS", fontWeight = FontWeight.SemiBold)
            Text(
                telemetry.transportBitrateBps?.let {
                    "%.1f kbit/s reçus par MQTT".format(Locale.FRANCE, it / 1_000.0)
                } ?: "%.3f kbit/s (valeur locale Android)".format(Locale.FRANCE, transportBitrateBps / 1_000.0),
            )
        }
    }
    item {
        DatvSectionCard("Longmynd") {
            StepperSettingRow(
                title = "Offset LNB",
                value = settings.lnbOffsetKHz,
                range = 9_000_000..10_000_000,
                step = 10,
                unit = "kHz",
                onChange = { onSettingsChange(settings.copy(lnbOffsetKHz = it)) },
            )
            Text(
                "Offset mémorisé : %.3f MHz".format(Locale.FRANCE, settings.lnbOffsetKHz / 1_000.0),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = settings.longmyndTsAddress,
                onValueChange = { onSettingsChange(settings.copy(longmyndTsAddress = it.take(64))) },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("Sortie TS Longmynd — port 1234") },
                singleLine = true,
            )
        }
    }
    if (settings.arduinoPresent) {
        item {
            DatvSectionCard("Protections PA") {
                StepperSettingRow(
                    title = "Watchdog PTT",
                    value = settings.watchdogMinutes,
                    range = 1..1_440,
                    step = 1,
                    unit = "min",
                    onChange = { onSettingsChange(settings.copy(watchdogMinutes = it)) },
                )
                StepperSettingRow(
                    title = "Coupure PTT",
                    value = settings.paTemperatureSetpoint,
                    range = 0..150,
                    step = 1,
                    unit = "°C",
                    onChange = { onSettingsChange(settings.copy(paTemperatureSetpoint = it)) },
                )
            }
        }
    }
    item {
        DatvSectionCard("Initialisation") {
            Button(
                onClick = onInitialize,
                enabled = telemetry.connected && UdpEndpoint.parse(tsDestination) != null,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Init SDR et TS")
            }
            Text(
                initializationStatus,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                if (UdpEndpoint.parse(tsDestination) != null) {
                    "Source TS : $tsDestination · le Pluto reste muet après l’initialisation."
                } else {
                    "Renseigner une destination UDP valide dans l’onglet TS."
                },
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun FrequencySettingRow(valueKHz: Int, onChange: (Int) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text("Fréquence TX", fontWeight = FontWeight.SemiBold)
            Text("%.3f MHz".format(Locale.FRANCE, valueKHz / 1_000.0))
            Text(
                "QO-100 : %.3f MHz".format(Locale.FRANCE, valueKHz / 1_000.0 + 8_089.5),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Button(
            enabled = valueKHz > 1_000,
            onClick = { onChange((valueKHz - 250).coerceAtLeast(1_000)) },
        ) { Text("−") }
        Button(
            enabled = valueKHz < 6_000_000,
            onClick = { onChange((valueKHz + 250).coerceAtMost(6_000_000)) },
        ) { Text("+") }
    }
}

@Composable
private fun StatusCard(
    title: String,
    status: String,
    content: @Composable RowScope.() -> Unit,
) {
    DatvSectionCard(title) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            content = content,
        )
        Text(status, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun DatvSectionCard(
    title: String,
    content: @Composable ColumnScope.() -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = Color(0xD92C2C2E)),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            content()
        }
    }
}

@Composable
private fun ToggleSettingRow(title: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, fontWeight = FontWeight.SemiBold)
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
