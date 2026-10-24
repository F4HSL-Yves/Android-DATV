package fr.yvespetit.androiddatv

import android.Manifest
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.net.Uri
import android.view.TextureView
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import fr.yvespetit.androiddatv.streaming.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

@Composable
internal fun CameraPreviewCard(
    capabilities: DeviceCapabilities?, settings: TransmissionSettings,
    udpEnabled: Boolean, udpDestination: String, streamControls: CameraStreamControls,
    onNetworkEnabled: () -> Unit, modifier: Modifier = Modifier,
    tsBudgetAvailable: Boolean = true,
) {
    val context = LocalContext.current
    val activity = remember(context) { context.findComponentActivity() }
    var cameraPermission by remember { mutableStateOf(context.hasPermission(Manifest.permission.CAMERA)) }
    var audioPermission by remember { mutableStateOf(context.hasPermission(Manifest.permission.RECORD_AUDIO)) }
    var texture by remember { mutableStateOf<SurfaceTexture?>(null) }
    var displayRotation by remember { mutableIntStateOf(1) }
    var source by rememberSaveable { mutableStateOf(PreviewVideoSource.Camera) }
    val preferences = remember { context.getSharedPreferences("preview_sources",Context.MODE_PRIVATE) }
    var audio by rememberSaveable { mutableStateOf(PreviewAudioSource.entries.firstOrNull {
        it.name == preferences.getString("audio",null) && it != PreviewAudioSource.Soundtrack
    } ?: PreviewAudioSource.Microphone) }
    var media by rememberSaveable(stateSaver = listSaver<PreviewMedia?,Any>(
        save = { value -> value?.let { listOf(it.uri.toString(),it.name,it.isVideo,it.hasAudio,it.width,it.height,it.rotation) } ?: emptyList() },
        restore = { if(it.isEmpty()) null else PreviewMedia(Uri.parse(it[0] as String),it[1] as String,it[2] as Boolean,it[3] as Boolean,it[4] as Int,it[5] as Int,it[6] as Int) }
    )) { mutableStateOf<PreviewMedia?>(null) }
    var picked by remember { mutableStateOf<Pair<Uri, PreviewVideoSource>?>(null) }
    var importing by remember { mutableStateOf(false) }
    var cameraSettings by remember { mutableStateOf(PreviewCameraSettings()) }
    var previewEnabled by remember { mutableStateOf(true) }
    var overlayEnabled by remember { mutableStateOf(false) }
    var overlaySize by remember { mutableFloatStateOf(.35f) }
    var overlayX by remember { mutableFloatStateOf(.78f) }
    var overlayY by remember { mutableFloatStateOf(.75f) }
    var streaming by remember { mutableStateOf(false) }
    var started by remember { mutableStateOf(activity?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.STARTED) == true) }
    var status by remember { mutableStateOf("Préparation de l’aperçu…") }
    var audioStatus by remember { mutableStateOf("Microphone") }
    var previewMuted by remember { mutableStateOf(true) }
    var emissionMuted by remember { mutableStateOf(false) }
    var details by remember { mutableStateOf(false) }
    var tsState by remember { mutableStateOf(LocalTsPipelineState()) }
    var networkState by remember { mutableStateOf(UdpSenderStatus("Réseau inactif")) }
    var engine by remember { mutableStateOf<PreviewVideoEngine?>(null) }
    var microphone by remember { mutableStateOf<MicrophoneAacController?>(null) }
    var externalAudio by remember { mutableStateOf<ExternalAudioController?>(null) }
    val main = remember { android.os.Handler(android.os.Looper.getMainLooper()) }
    val askCamera = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { cameraPermission = it }
    val askAudio = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { audioPermission = it }
    val files = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { if (it != null) picked = it to PreviewVideoSource.File }
    val photos = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { if (it != null) picked = it to PreviewVideoSource.Photos }
    LaunchedEffect(audio) { preferences.edit().putString("audio",audio.name).apply() }
    DisposableEffect(activity) {
        val manager = context.getSystemService(android.hardware.display.DisplayManager::class.java)
        fun updateRotation() { @Suppress("DEPRECATION") val display = activity?.windowManager?.defaultDisplay; displayRotation = display?.rotation ?: 1 }
        val listener = object : android.hardware.display.DisplayManager.DisplayListener {
            override fun onDisplayAdded(id: Int) = Unit
            override fun onDisplayRemoved(id: Int) = Unit
            override fun onDisplayChanged(id: Int) { updateRotation() }
        }
        updateRotation(); manager.registerDisplayListener(listener,main)
        onDispose { manager.unregisterDisplayListener(listener) }
    }
    LaunchedEffect(picked) {
        val selection = picked ?: return@LaunchedEffect
        importing = true
        runCatching { withContext(Dispatchers.IO) { inspectPreviewMedia(context, selection.first) } }
            .onSuccess {
                media = it; source = selection.second
                // Import changes the picture, not an independently selected radio/micro.
                if(audio == PreviewAudioSource.Soundtrack && !it.hasAudio) audio = PreviewAudioSource.Microphone
                overlayEnabled = false
                runCatching { context.contentResolver.takePersistableUriPermission(it.uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            }.onFailure { status = "Import impossible : ${it.message}" }
        importing = false
    }
    DisposableEffect(activity) {
        val observer = LifecycleEventObserver { _, event -> when(event) {
            Lifecycle.Event.ON_START -> started = true
            Lifecycle.Event.ON_STOP -> { started = false; streaming = false }
            else -> Unit
        } }
        activity?.lifecycle?.addObserver(observer)
        onDispose { activity?.lifecycle?.removeObserver(observer) }
    }
    val preset = settings.preset
    val mediaMode = source != PreviewVideoSource.Camera
    val selectedMedia = media.takeIf { mediaMode }
    val front = mediaMode || cameraSettings.front
    val cameraId = if (cameraPermission && (!mediaMode || overlayEnabled)) {
        capabilities?.cameras?.firstOrNull { it.facing == if(front) "Avant" else "Arrière" }?.id ?: capabilities?.cameras?.firstOrNull()?.id
    } else null
    val limits = remember(cameraId) { previewCameraLimits(context, cameraId) }
    val hevcCodec = capabilities?.hevcEncoders?.sortedWith(
        compareBy<VideoCodecCapability> { it.implementation != "Matériel" }
            .thenBy { when {
                "CBR" in it.bitrateModes -> 0
                "VBR" in it.bitrateModes -> 1
                "CBR avec rejet d’images" in it.bitrateModes -> 2
                else -> 3
            } }.thenBy { it.name })
        ?.firstOrNull { settings.videoFrameRate in it.supportedPresets[preset.label].orEmpty() && it.usesSurfaceInput }
    val audioConfig = capabilities.preferredAudioConfiguration(settings.audioSampleRate, settings.audioBitrateKbps)
    val endpoint = if(udpEnabled) UdpEndpoint.parse(udpDestination) else null
    val ready = texture != null && (if(mediaMode) selectedMedia != null else cameraId != null)
    val canStart = ready && hevcCodec != null && settings.hasSufficientTransportBitrate && (!udpEnabled || endpoint != null) && !importing

    // Rebuild the muxer and source together on a source switch; mutes/dragging stay live.
    DisposableEffect(texture, started, source, selectedMedia, cameraId, displayRotation, streaming, settings.encodingSettings, audio,
        audioPermission, previewMuted && !streaming, udpEnabled, udpDestination) {
        val surface = texture
        val valid = AtomicBoolean(true)
        val pipelineStarted = AtomicBoolean(false)
        val pipelineLock = Any()
        var pipeline: LocalTsPipeline? = null
        var video: PreviewVideoEngine? = null
        var mic: MicrophoneAacController? = null
        var external: ExternalAudioController? = null
        if(started && surface != null && ready) {
            status = "Préparation de la source…"
            if(streaming) {
                tsState = LocalTsPipelineState()
                pipeline = LocalTsPipeline(settings.transportBitrateBps,
                    settings.videoPtsPcrDelayMilliseconds / 1000.0, settings.audioDelayMilliseconds / 1000.0, endpoint,
                    { if(valid.get()) networkState = it },
                    { main.post { if(valid.get()) { streaming = false; status = "Échec de la sortie TS" } } },
                    { if(valid.get()) tsState = it }, settings.antiDriftSafetyMarginMilliseconds / 1000.0)
            }
            val output = pipeline
            video = PreviewVideoEngine(context.applicationContext, surface, preset, settings.videoFrameRate,
                settings.videoBitrateKbps * 1000, hevcCodec?.name, selectedMedia, cameraId, displayRotation, streaming,
                { message -> main.post { if(valid.get()) status = message } }, { unit ->
                    synchronized(pipelineLock) { if(valid.get() && output != null) {
                        // PCR and the shared elementary-stream origin must begin at
                        // the first VIDEO frame, not while an old EGL/codec is closing.
                        if(!pipelineStarted.get()) {
                            if(output.start()) { output.pushVideo(unit); pipelineStarted.set(true) }
                        } else output.pushVideo(unit)
                    } }
                }, { main.post { if(valid.get()) streaming = false } },
                { !pipelineStarted.get() ||
                    (valid.get() && output?.canAcceptVideoFrame == true) },
                settings.videoBurstConstraint.encoderLatencyFrames)
            video.bannerSettings = ScrollingBannerSettings(settings.bannerEnabled,settings.bannerText,settings.bannerCrossingDuration)
            video.setCameraSettings(cameraSettings)
            video.previewEnabled = previewEnabled
            video.overlayEnabled = overlayEnabled; video.overlaySize = overlaySize; video.overlayX = overlayX; video.overlayY = overlayY
            engine = video; video.start()
            val config = audioConfig
            if(config != null && (streaming || !previewMuted)) {
                if(audio == PreviewAudioSource.Microphone && audioPermission) {
                    mic = MicrophoneAacController(context.applicationContext, { if(valid.get()) audioStatus = it.status }, { if(valid.get() && pipelineStarted.get()) output?.pushAudio(it) })
                    mic.setPreviewMuted(previewMuted); mic.start(config.sampleRate, config.bitrate, config.codecName); mic.setMuted(emissionMuted)
                } else if(audio != PreviewAudioSource.Microphone) {
                    val activeVideo = video
                    external = ExternalAudioController(context.applicationContext,
                        if(audio == PreviewAudioSource.Soundtrack) selectedMedia?.uri else null, audio.radioUrl,
                        config.sampleRate, config.bitrate, config.codecName, { activeVideo.playbackEpochNs },
                        { message -> main.post { if(valid.get()) audioStatus = message } }, { if(valid.get() && pipelineStarted.get()) output?.pushAudio(it) })
                    external.previewMuted = previewMuted; external.emissionMuted = emissionMuted; external.start()
                }
            }
            microphone = mic; externalAudio = external
        }
        onDispose {
            valid.set(false)
            mic?.close(); external?.close(); video?.close()
            synchronized(pipelineLock) { pipeline?.close() }
            if(engine === video) engine = null
            if(microphone === mic) microphone = null
            if(externalAudio === external) externalAudio = null
        }
    }
    // Keys are read DURING composition. Reading positions only inside SideEffect
    // does not subscribe the parent to changes made by its gesture subcomposition.
    LaunchedEffect(engine,cameraSettings,previewEnabled,overlayEnabled,overlaySize,overlayX,overlayY,previewMuted,emissionMuted,
        settings.bannerEnabled,settings.bannerText,settings.bannerCrossingDuration) {
        engine?.bannerSettings = ScrollingBannerSettings(settings.bannerEnabled,settings.bannerText,settings.bannerCrossingDuration)
        engine?.setCameraSettings(cameraSettings)
        engine?.previewEnabled = previewEnabled
        engine?.overlayEnabled = overlayEnabled; engine?.overlaySize = overlaySize; engine?.overlayX = overlayX; engine?.overlayY = overlayY
        microphone?.setPreviewMuted(previewMuted); microphone?.setMuted(emissionMuted)
        externalAudio?.previewMuted = previewMuted; externalAudio?.emissionMuted = emissionMuted
    }
    SideEffect {
        streamControls.status = "$status • ${if(udpEnabled) networkState.message else "Réseau inactif"}"
        streamControls.timingStatus = if(streaming && tsState.running)
            "TS : ${"%.1f".format(tsState.measuredBitrateKbps)} kbit/s • PTS−PCR : ${tsState.videoPtsMinusPcrMilliseconds?.let { "$it ms" } ?: "—"} • file : ${tsState.queuedVideoMilliseconds} ms • nulls : ${tsState.nullPacketPercent} %"
            else ""
        streamControls.running = streaming
        streamControls.canStartNetwork = canStart && tsBudgetAvailable && UdpEndpoint.parse(udpDestination) != null
        streamControls.microphoneMuted = emissionMuted
        streamControls.microphoneAvailable = audioConfig != null && (audio != PreviewAudioSource.Microphone || audioPermission)
        streamControls.previewMuted = previewMuted
        streamControls.toggleNetwork = {
            if(streaming) streaming = false
            else if(streamControls.canStartNetwork) streamControls.beforeTransmission { ready ->
                if(ready && !streaming && streamControls.canStartNetwork) {
                    onNetworkEnabled()
                    streaming = true
                    streamControls.running = true
                }
            }
        }
        streamControls.toggleMicrophone = { emissionMuted = !emissionMuted }
        streamControls.togglePreviewMute = { previewMuted = !previewMuted }
    }
    Row(modifier.fillMaxSize().background(Color.Black)) {
        BoxWithConstraints(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.Center) {
            val aspect = preset.width.toFloat() / preset.height
            val pictureWidth = minOf(maxWidth, maxHeight * aspect)
            val pictureWidthPx = with(LocalDensity.current) { pictureWidth.toPx() }
            Box(Modifier.size(pictureWidth, pictureWidth / aspect)
                .pointerInput(pictureWidthPx,overlaySize,mediaMode,overlayEnabled,previewEnabled) {
                    if(mediaMode && overlayEnabled && previewEnabled) awaitEachGesture {
                        // Read and consume in Initial pass, BEFORE native TextureView's
                        // pointer interop filter. Otherwise Android swallows the drag.
                        val down = awaitFirstDown(requireUnconsumed = false,pass = PointerEventPass.Initial)
                        val x = down.position.x / size.width
                        val y = down.position.y / size.height
                        if(x in (overlayX-overlaySize/2)..(overlayX+overlaySize/2) &&
                            y in (overlayY-overlaySize/2)..(overlayY+overlaySize/2)) {
                            down.consume()
                            var previous = down.position
                            do {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                val drag = change.position - previous
                                overlayX = clampOverlayCenter(overlayX + drag.x / size.width,overlaySize)
                                overlayY = clampOverlayCenter(overlayY + drag.y / size.height,overlaySize)
                                previous = change.position
                                change.consume()
                            } while(change.pressed)
                        }
                    }
                }) {
                AndroidView(modifier = Modifier.fillMaxSize().alpha(if(previewEnabled) 1f else 0f), factory = { viewContext ->
                    TextureView(viewContext).apply {
                        surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                            override fun onSurfaceTextureAvailable(value: SurfaceTexture, w: Int, h: Int) { texture = value; displayRotation = display?.rotation ?: 1 }
                            override fun onSurfaceTextureSizeChanged(value: SurfaceTexture, w: Int, h: Int) { displayRotation = display?.rotation ?: 1 }
                            override fun onSurfaceTextureDestroyed(value: SurfaceTexture): Boolean { texture = null; return true }
                            override fun onSurfaceTextureUpdated(value: SurfaceTexture) = Unit
                        }
                    }
                })
            }
            if(!previewEnabled || !ready || importing) Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(if(!previewEnabled) "Aperçu coupé" else if(importing) "Chargement du média…" else if(mediaMode) "Aucun média" else "Caméra…", color = Color.LightGray, fontSize = 18.sp)
                Text(if(!previewEnabled && streaming) "L’émission continue" else if(!cameraPermission && !mediaMode) "Autoriser la caméra à droite" else "", color = Color.Gray, fontSize = 11.sp)
            }
        }
        Box(Modifier.width(1.dp).fillMaxHeight().background(Color(0xFF38383A)))
        PreviewSourceControls(source, audio, selectedMedia, cameraSettings, limits, streaming, status,
            "${preset.label} · ${settings.videoFrameRate} ips",
            previewEnabled, overlayEnabled, overlaySize, importing, capabilities, cameraPermission, audioPermission,
            onHelp = { details = true }, onPreview = { previewEnabled = !previewEnabled },
            onSource = { mode -> when(mode) {
                PreviewVideoSource.Camera -> { source = mode; if(audio == PreviewAudioSource.Soundtrack) audio = PreviewAudioSource.Microphone }
                PreviewVideoSource.File -> files.launch(arrayOf("image/*","video/*"))
                PreviewVideoSource.Photos -> photos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
            } }, onAudio = { audio = it }, onCamera = { cameraSettings = it },
            onOverlay = { if(!cameraPermission) askCamera.launch(Manifest.permission.CAMERA) else overlayEnabled = !overlayEnabled },
            onOverlaySize = { overlaySize = it; overlayX = clampOverlayCenter(overlayX,it); overlayY = clampOverlayCenter(overlayY,it) },
            onCameraPermission = { askCamera.launch(Manifest.permission.CAMERA) }, onAudioPermission = { askAudio.launch(Manifest.permission.RECORD_AUDIO) })
    }
    if(details) PreviewHelpDialog { details = false }
}

private fun Context.hasPermission(permission: String) = ContextCompat.checkSelfPermission(this,permission) == PackageManager.PERMISSION_GRANTED
private data class AudioConfiguration(val codecName: String, val sampleRate: Int, val bitrate: Int)
private fun DeviceCapabilities?.preferredAudioConfiguration(rate: Int, kbps: Int): AudioConfiguration? =
    this?.aacEncoders?.sortedWith(compareBy<AudioCodecCapability> { it.implementation != "Matériel" }.thenBy { it.name })?.firstNotNullOfOrNull {
        val b = kbps * 1000
        if((it.maximumChannels != null && it.maximumChannels < 1) || (it.minimumBitrate != null && b < it.minimumBitrate) ||
            (it.maximumBitrate != null && b > it.maximumBitrate) || rate !in AdtsHeader.supportedSampleRates || (it.sampleRates.isNotEmpty() && rate !in it.sampleRates)) null
        else AudioConfiguration(it.name,rate,b)
    }
internal tailrec fun Context.findComponentActivity(): ComponentActivity? = when(this) {
    is ComponentActivity -> this
    is ContextWrapper -> baseContext.findComponentActivity()
    else -> null
}
