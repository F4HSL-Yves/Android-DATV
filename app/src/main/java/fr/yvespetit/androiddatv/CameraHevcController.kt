package fr.yvespetit.androiddatv

import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Range
import android.view.Surface
import fr.yvespetit.androiddatv.streaming.EncodedVideoAccessUnit
import fr.yvespetit.androiddatv.streaming.SurfaceHevcEncoder
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

data class CameraEncodingState(
    val running: Boolean = false,
    val status: String = "Caméra arrêtée",
    val encodedFrames: Long = 0,
    val keyFrames: Long = 0,
    val encodedBytes: Long = 0,
    val elapsedMilliseconds: Long = 0,
) {
    val measuredFrameRate: Double
        get() = if (elapsedMilliseconds > 0) encodedFrames * 1_000.0 / elapsedMilliseconds else 0.0

    val measuredBitrateKbps: Double
        get() = if (elapsedMilliseconds > 0) encodedBytes * 8.0 / elapsedMilliseconds else 0.0
}

/** Opens Camera2 with simultaneous preview and MediaCodec HEVC output surfaces. */
class CameraHevcController(
    context: Context,
    private val stateHandler: (CameraEncodingState) -> Unit,
    private val accessUnitHandler: (EncodedVideoAccessUnit) -> Unit = {},
) : Closeable {
    private val cameraManager = context.getSystemService(CameraManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val active = AtomicBoolean(false)
    private val generation = AtomicInteger(0)
    private val encodedFrames = AtomicLong(0)
    private val keyFrames = AtomicLong(0)
    private val encodedBytes = AtomicLong(0)

    private val resourceLock = Any()
    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewSurface: Surface? = null
    private var encoder: SurfaceHevcEncoder? = null
    private var startedAtMilliseconds = 0L
    @Volatile private var latestStatus = "Caméra arrêtée"

    fun start(
        previewTexture: SurfaceTexture,
        cameraId: String,
        width: Int,
        height: Int,
        frameRate: Int,
        bitrate: Int,
        codecName: String? = null,
    ) {
        check(active.compareAndSet(false, true)) { "La caméra est déjà active." }
        val currentGeneration = generation.incrementAndGet()
        encodedFrames.set(0)
        keyFrames.set(0)
        encodedBytes.set(0)
        startedAtMilliseconds = android.os.SystemClock.elapsedRealtime()
        publish("Préparation de l’encodeur HEVC…")

        try {
            previewTexture.setDefaultBufferSize(width, height)
            val newPreviewSurface = Surface(previewTexture)
            val newEncoder = SurfaceHevcEncoder(
                width = width,
                height = height,
                frameRate = frameRate,
                bitrate = bitrate,
                codecName = codecName,
                statusHandler = { message ->
                    if (isCurrent(currentGeneration)) publish(message)
                },
                outputHandler = { accessUnit ->
                    if (isCurrent(currentGeneration)) {
                        encodedFrames.incrementAndGet()
                        if (accessUnit.isKeyFrame) keyFrames.incrementAndGet()
                        encodedBytes.addAndGet(accessUnit.annexB.size.toLong())
                        accessUnitHandler(accessUnit)
                        if (encodedFrames.get() % STATUS_FRAME_INTERVAL == 0L) publish(latestStatus)
                    }
                },
            )
            val encoderSurface = newEncoder.start()
            val thread = HandlerThread("datv-camera").apply { start() }
            val handler = Handler(thread.looper)
            synchronized(resourceLock) {
                previewSurface = newPreviewSurface
                encoder = newEncoder
                cameraThread = thread
                cameraHandler = handler
            }
            publish("Ouverture de la caméra…")
            openCamera(
                generation = currentGeneration,
                cameraId = cameraId,
                preview = newPreviewSurface,
                encoderInput = encoderSurface,
                targetFrameRate = frameRate,
                handler = handler,
            )
        } catch (error: Throwable) {
            publish("Caméra/HEVC : ${errorMessage(error)}")
            stop()
        }
    }

    @Suppress("MissingPermission")
    private fun openCamera(
        generation: Int,
        cameraId: String,
        preview: Surface,
        encoderInput: Surface,
        targetFrameRate: Int,
        handler: Handler,
    ) {
        cameraManager.openCamera(
            cameraId,
            object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (!isCurrent(generation)) {
                        camera.close()
                        return
                    }
                    synchronized(resourceLock) { cameraDevice = camera }
                    createCaptureSession(generation, camera, preview, encoderInput, targetFrameRate, handler)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    if (isCurrent(generation)) fail("Caméra déconnectée")
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    if (isCurrent(generation)) fail("Erreur caméra $error")
                }
            },
            handler,
        )
    }

    @Suppress("DEPRECATION")
    private fun createCaptureSession(
        generation: Int,
        camera: CameraDevice,
        preview: Surface,
        encoderInput: Surface,
        targetFrameRate: Int,
        handler: Handler,
    ) {
        camera.createCaptureSession(
            listOf(preview, encoderInput),
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (!isCurrent(generation)) {
                        session.close()
                        return
                    }
                    synchronized(resourceLock) { captureSession = session }
                    try {
                        val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                            addTarget(preview)
                            addTarget(encoderInput)
                            set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                            chooseFpsRange(camera.id, targetFrameRate)?.let {
                                set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it)
                            }
                            setContinuousVideoFocusIfSupported(camera.id, this)
                        }.build()
                        session.setRepeatingRequest(request, null, handler)
                        publish("Caméra et encodage HEVC actifs")
                    } catch (error: Throwable) {
                        fail("Configuration caméra : ${errorMessage(error)}")
                    }
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    session.close()
                    if (isCurrent(generation)) fail("Combinaison aperçu/HEVC refusée par la caméra")
                }
            },
            handler,
        )
    }

    private fun chooseFpsRange(cameraId: String, target: Int): Range<Int>? {
        val ranges = cameraManager.getCameraCharacteristics(cameraId)[
            CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES
        ].orEmpty()
        return ranges
            .filter { target in it.lower..it.upper }
            .minWithOrNull(compareBy<Range<Int>> { it.upper - it.lower }.thenByDescending { it.lower })
            ?: ranges.minByOrNull { kotlin.math.abs(it.upper - target) }
    }

    private fun setContinuousVideoFocusIfSupported(
        cameraId: String,
        builder: CaptureRequest.Builder,
    ) {
        val modes = cameraManager.getCameraCharacteristics(cameraId)[
            CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES
        ] ?: intArrayOf()
        if (CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO in modes) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
        }
    }

    fun stop() {
        if (!active.getAndSet(false)) return
        generation.incrementAndGet()
        val resources = synchronized(resourceLock) {
            Resources(
                captureSession = captureSession.also { captureSession = null },
                cameraDevice = cameraDevice.also { cameraDevice = null },
                previewSurface = previewSurface.also { previewSurface = null },
                encoder = encoder.also { encoder = null },
                cameraThread = cameraThread.also { cameraThread = null },
            ).also { cameraHandler = null }
        }
        publish("Arrêt de la caméra…", running = false)
        Thread({
            runCatching { resources.captureSession?.stopRepeating() }
            resources.captureSession?.close()
            resources.cameraDevice?.close()
            resources.encoder?.close()
            resources.previewSurface?.release()
            resources.cameraThread?.quitSafely()
            publish("Caméra arrêtée", running = false)
        }, "datv-camera-stop").start()
    }

    override fun close() = stop()

    private fun fail(message: String) {
        publish(message)
        stop()
    }

    private fun isCurrent(value: Int): Boolean = active.get() && generation.get() == value

    private fun publish(message: String, running: Boolean = active.get()) {
        latestStatus = message
        val state = CameraEncodingState(
            running = running,
            status = message,
            encodedFrames = encodedFrames.get(),
            keyFrames = keyFrames.get(),
            encodedBytes = encodedBytes.get(),
            elapsedMilliseconds = if (startedAtMilliseconds == 0L) 0L else {
                android.os.SystemClock.elapsedRealtime() - startedAtMilliseconds
            },
        )
        mainHandler.post { stateHandler(state) }
    }

    private fun errorMessage(error: Throwable): String =
        if (error is android.media.MediaCodec.CodecException) error.diagnosticInfo
        else error.message ?: error.javaClass.simpleName

    private data class Resources(
        val captureSession: CameraCaptureSession?,
        val cameraDevice: CameraDevice?,
        val previewSurface: Surface?,
        val encoder: SurfaceHevcEncoder?,
        val cameraThread: HandlerThread?,
    )

    private companion object {
        const val STATUS_FRAME_INTERVAL = 15L
    }
}
