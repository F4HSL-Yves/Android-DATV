package fr.yvespetit.androiddatv

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.media.MediaPlayer
import android.opengl.*
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import fr.yvespetit.androiddatv.streaming.EncodedVideoAccessUnit
import fr.yvespetit.androiddatv.streaming.SurfaceHevcEncoder
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min

/** One compositor for BOTH the visible preview and the encoded TS picture. */
internal class PreviewVideoEngine(
    private val context: Context,
    private val preview: SurfaceTexture,
    private val preset: VideoPreset,
    private val fps: Int,
    private val bitrate: Int,
    private val codec: String?,
    private val media: PreviewMedia?,
    private val cameraId: String?,
    private val displayRotation: Int,
    private val encode: Boolean,
    private val onStatus: (String) -> Unit,
    private val onVideo: (EncodedVideoAccessUnit) -> Unit,
    private val onFailure: () -> Unit = {},
    private val canEncodeFrame: () -> Boolean = { true },
    private val requestedLatencyFrames: Int? = null,
) : Closeable {
    private val closed = AtomicBoolean(false)
    // All source replacements share one GL queue: the previous EGL window must be
    // released before the next one attaches to the same TextureView native window.
    private val thread = renderThread
    private val handler = Handler(thread.looper)
    private var display = EGL14.EGL_NO_DISPLAY
    private var eglContext = EGL14.EGL_NO_CONTEXT
    private var previewEgl = EGL14.EGL_NO_SURFACE
    private var encoderEgl = EGL14.EGL_NO_SURFACE
    private var previewSurface: Surface? = null
    private var encoder: SurfaceHevcEncoder? = null
    private var player: MediaPlayer? = null
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var cameraInput: Surface? = null
    private var mediaInput: Surface? = null
    private var cameraTexture: SurfaceTexture? = null
    private var mediaTexture: SurfaceTexture? = null
    private var cameraTextureId = 0
    private var mediaTextureId = 0
    private var imageTextureId = 0
    private var oesProgram = 0
    private var imageProgram = 0
    private var cameraReady = false
    private var mediaReady = false
    private var cameraFramePending = false
    private var mediaFramePending = false
    private var cameraRotation = 0
    private var front = false
    private var cameraAspect = preset.width.toFloat() / preset.height
    private var mediaAspect = media?.let { it.width.toFloat() / it.height.coerceAtLeast(1) } ?: cameraAspect
    private val cameraMatrix = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
    private val mediaMatrix = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
    @Volatile private var adjustments = PreviewCameraSettings()
    @Volatile var previewEnabled = true
    @Volatile var overlayEnabled = false
    @Volatile var overlaySize = .35f
    @Volatile var overlayX = .78f
    @Volatile var overlayY = .75f
    @Volatile var playbackEpochNs = 0L
        private set
    private var nextFrameNs = 0L
    private var encodingReportNs = 0L
    private var encodedInputs = 0
    private var skippedInputs = 0
    @Volatile var bannerSettings = ScrollingBannerSettings()
    private val banner = ScrollingBannerRenderer(preset.height)
    private val bannerEpochNs = System.nanoTime()

    fun start() { handler.post {
        if (closed.get()) return@post
        try {
            initializeGl()
            if (encode) {
                encoder = SurfaceHevcEncoder(preset.width, preset.height, fps, bitrate, codec,
                    statusHandler = {
                        Log.i("AndroidDATV-TXEncoder", it)
                        if (it.contains("VBR")) onStatus(it)
                    },
                    outputHandler = { if (!closed.get()) onVideo(it) },
                    requestedLatencyFrames = requestedLatencyFrames)
                encoderEgl = createWindow(checkNotNull(encoder).start())
            }
            EGL14.eglMakeCurrent(display, previewEgl, previewEgl, eglContext)
            if (media != null) openMedia(media)
            if (cameraId != null) openCamera(cameraId)
            nextFrameNs = System.nanoTime()
            handler.post(renderLoop)
        } catch (error: Throwable) { fail(error) }
    } }

    fun setCameraSettings(value: PreviewCameraSettings) {
        if (adjustments == value) return
        adjustments = value
        handler.post { if (!closed.get()) runCatching { repeatCameraRequest() }.onFailure(::fail) }
    }

    private fun initializeGl() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(EGL14.eglInitialize(display, IntArray(2), 0, IntArray(2), 0))
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        check(EGL14.eglChooseConfig(display, intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8, EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT, 0x3142, 1, EGL14.EGL_NONE
        ), 0, configs, 0, 1, count, 0) && count[0] > 0) { "Compositing OpenGL indisponible" }
        config = checkNotNull(configs[0])
        eglContext = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        check(eglContext != EGL14.EGL_NO_CONTEXT)
        previewSurface = Surface(preview)
        previewEgl = createWindow(checkNotNull(previewSurface))
        check(EGL14.eglMakeCurrent(display, previewEgl, previewEgl, eglContext))
        oesProgram = program("#extension GL_OES_EGL_image_external : require\nprecision mediump float; uniform samplerExternalOES picture; varying vec2 uv; void main(){gl_FragColor=texture2D(picture,uv);}")
        imageProgram = program("precision mediump float; uniform sampler2D picture; varying vec2 uv; void main(){gl_FragColor=texture2D(picture,uv);}")
    }
    private var config: EGLConfig? = null
    private fun createWindow(surface: Surface): EGLSurface = EGL14.eglCreateWindowSurface(
        display, config, surface, intArrayOf(EGL14.EGL_NONE), 0
    ).also { check(it != EGL14.EGL_NO_SURFACE) { "Surface OpenGL refusée" } }

    private fun texture(external: Boolean): Int {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        val target = if (external) GLES11Ext.GL_TEXTURE_EXTERNAL_OES else GLES20.GL_TEXTURE_2D
        GLES20.glBindTexture(target, ids[0])
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        return ids[0]
    }
    private fun openMedia(source: PreviewMedia) {
        if (source.isVideo) {
            mediaTextureId = texture(true)
            mediaTexture = SurfaceTexture(mediaTextureId).apply {
                setOnFrameAvailableListener({ mediaFramePending = true }, handler)
            }
            mediaInput = Surface(mediaTexture)
            player = MediaPlayer().apply {
                setDataSource(context, source.uri)
                setSurface(mediaInput)
                setVolume(0f, 0f) // soundtrack is separately decoded to AAC, never leaked to the speaker
                isLooping = true
                setOnPreparedListener {
                    if (!closed.get()) {
                        playbackEpochNs = System.nanoTime()
                        it.start()
                        onStatus("Fichier prêt")
                    }
                }
                setOnErrorListener { _, what, extra -> fail(IllegalStateException("Lecture vidéo : $what/$extra")); true }
                prepareAsync()
            }
        } else {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(source.uri).use { BitmapFactory.decodeStream(it, null, bounds) }
            val options = BitmapFactory.Options().apply {
                inSampleSize = 1
                while (bounds.outWidth / inSampleSize > 4096 || bounds.outHeight / inSampleSize > 4096) inSampleSize *= 2
            }
            val bitmap = if(android.os.Build.VERSION.SDK_INT >= 28) {
                android.graphics.ImageDecoder.decodeBitmap(android.graphics.ImageDecoder.createSource(context.contentResolver,source.uri)) { decoder, info, _ ->
                    decoder.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
                    val scale = min(1f,2048f / maxOf(info.size.width,info.size.height))
                    decoder.setTargetSize((info.size.width*scale).toInt().coerceAtLeast(1),(info.size.height*scale).toInt().coerceAtLeast(1))
                }
            } else context.contentResolver.openInputStream(source.uri).use {
                checkNotNull(BitmapFactory.decodeStream(it, null, options)) { "Image illisible" }
            }
            mediaAspect = bitmap.width.toFloat() / bitmap.height
            imageTextureId = texture(false)
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)
            bitmap.recycle()
            mediaReady = true
            playbackEpochNs = System.nanoTime()
            onStatus("Image prête")
        }
    }

    @Suppress("MissingPermission")
    private fun openCamera(id: String) {
        val manager = context.getSystemService(CameraManager::class.java)
        val characteristics = manager.getCameraCharacteristics(id)
        front = characteristics[CameraCharacteristics.LENS_FACING] == CameraCharacteristics.LENS_FACING_FRONT
        // Camera2 embeds sensor orientation in SurfaceTexture's producer matrix.
        // Only compensate the display here, rather than rotating the sensor twice.
        cameraRotation = displayRotation * 90
        cameraTextureId = texture(true)
        cameraTexture = SurfaceTexture(cameraTextureId).apply {
            setDefaultBufferSize(preset.width, preset.height)
            setOnFrameAvailableListener({ cameraFramePending = true }, handler)
        }
        cameraInput = Surface(cameraTexture)
        manager.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(device: CameraDevice) {
                if (closed.get()) { device.close(); return }
                camera = device
                @Suppress("DEPRECATION")
                device.createCaptureSession(listOf(checkNotNull(cameraInput)), object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(value: CameraCaptureSession) {
                        if (closed.get()) { value.close(); return }
                        session = value
                        runCatching { repeatCameraRequest() }.onFailure(::fail)
                    }
                    override fun onConfigureFailed(value: CameraCaptureSession) { fail(IllegalStateException("Aperçu caméra refusé")) }
                }, handler)
            }
            override fun onDisconnected(device: CameraDevice) { device.close(); if (!closed.get()) fail(IllegalStateException("Caméra déconnectée")) }
            override fun onError(device: CameraDevice, error: Int) { device.close(); if (!closed.get()) fail(IllegalStateException("Erreur caméra $error")) }
        }, handler)
    }

    private fun repeatCameraRequest() {
        val device = camera ?: return
        val capture = session ?: return
        val c = context.getSystemService(CameraManager::class.java).getCameraCharacteristics(device.id)
        val value = adjustments
        val request = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
            addTarget(checkNotNull(cameraInput))
            set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            c[CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES]?.minByOrNull {
                if (fps in it.lower..it.upper) it.upper - it.lower else 1000 + kotlin.math.abs(it.upper - fps)
            }?.let { set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
            val modes = c[CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES] ?: intArrayOf()
            if (CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO in modes) {
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
            }
            if (c[CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE] == true) set(CaptureRequest.CONTROL_AE_LOCK, !value.autoExposure)
            if (c[CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE] == true) set(CaptureRequest.CONTROL_AWB_LOCK, !value.autoWhiteBalance)
            c[CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE]?.let {
                set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, value.exposure.coerceIn(it.lower, it.upper))
            }
            c[CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE]?.let { sensor ->
                val zoom = value.zoom.coerceIn(1f, c[CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM] ?: 1f)
                val dx = ((sensor.width() - sensor.width() / zoom) / 2).toInt()
                val dy = ((sensor.height() - sensor.height() / zoom) / 2).toInt()
                set(CaptureRequest.SCALER_CROP_REGION, android.graphics.Rect(sensor.left + dx, sensor.top + dy, sensor.right - dx, sensor.bottom - dy))
            }
            if (c[CameraCharacteristics.FLASH_INFO_AVAILABLE] == true) set(CaptureRequest.FLASH_MODE,
                if (value.torch) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF)
        }
        if (lastAutoFocus != value.autoFocus) {
            request.set(CaptureRequest.CONTROL_AF_TRIGGER,
                if(value.autoFocus) CaptureRequest.CONTROL_AF_TRIGGER_CANCEL else CaptureRequest.CONTROL_AF_TRIGGER_START)
            capture.capture(request.build(), null, handler)
            request.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
            lastAutoFocus = value.autoFocus
        }
        capture.setRepeatingRequest(request.build(), null, handler)
    }
    private var lastAutoFocus = true

    private val renderLoop = object : Runnable {
        override fun run() {
            if (closed.get()) return
            try {
                EGL14.eglMakeCurrent(display, previewEgl, previewEgl, eglContext)
                if (cameraFramePending) {
                    cameraTexture?.updateTexImage(); cameraTexture?.getTransformMatrix(cameraMatrix)
                    cameraAspect = transformedCameraAspect(preset.width, preset.height, cameraMatrix, cameraRotation)
                    cameraFramePending = false; cameraReady = true
                    if (media == null && playbackEpochNs == 0L) { playbackEpochNs = System.nanoTime(); onStatus("Caméra prête") }
                }
                if (mediaFramePending) {
                    mediaTexture?.updateTexImage(); mediaTexture?.getTransformMatrix(mediaMatrix)
                    mediaFramePending = false; mediaReady = true
                }
                val now = System.nanoTime()
                if (previewEnabled) renderTo(previewEgl, null)
                if (encode && (if (media == null) cameraReady else mediaReady)) {
                    if (canEncodeFrame()) {
                        renderTo(encoderEgl, now)
                        encodedInputs++
                    } else skippedInputs++
                    if (encodingReportNs == 0L) encodingReportNs = now
                    if (now - encodingReportNs >= 1_000_000_000L) {
                        Log.i("AndroidDATV-TXInput", "envoyées=$encodedInputs sautéesTS=$skippedInputs")
                        encodingReportNs = now
                        encodedInputs = 0
                        skippedInputs = 0
                    }
                }
                nextFrameNs = (nextFrameNs + 1_000_000_000L / fps).coerceAtLeast(now)
                handler.postDelayed(this, ((nextFrameNs - System.nanoTime()) / 1_000_000L).coerceAtLeast(1))
            } catch (error: Throwable) { fail(error) }
        }
    }
    private fun renderTo(target: EGLSurface, pts: Long?) {
        check(EGL14.eglMakeCurrent(display, target, target, eglContext))
        val w = IntArray(1); val h = IntArray(1)
        EGL14.eglQuerySurface(display, target, EGL14.EGL_WIDTH, w, 0)
        EGL14.eglQuerySurface(display, target, EGL14.EGL_HEIGHT, h, 0)
        GLES20.glViewport(0, 0, w[0], h[0]); GLES20.glClearColor(0f, 0f, 0f, 1f); GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        val aspect = preset.width.toFloat() / preset.height
        val pictureW = min(w[0].toFloat(), h[0] * aspect).toInt()
        val pictureH = (pictureW / aspect).toInt()
        val left = (w[0] - pictureW) / 2; val bottom = (h[0] - pictureH) / 2
        GLES20.glViewport(left, bottom, pictureW, pictureH)
        if (media == null) {
            if (cameraReady) draw(cameraTextureId, true, cameraMatrix, cameraAspect, aspect, cameraRotation, false)
        } else {
            if (mediaReady) draw(if (media.isVideo) mediaTextureId else imageTextureId, media.isVideo,
                if (media.isVideo) mediaMatrix else identity, mediaAspect, aspect, 0, false)
            if (overlayEnabled && cameraReady) {
                val size = overlaySize.coerceIn(.25f, .75f)
                val x = clampOverlayCenter(overlayX, size); val y = clampOverlayCenter(overlayY, size)
                val iw = (pictureW * size).toInt(); val ih = (pictureH * size).toInt()
                val ix = left + (pictureW * x - iw / 2).toInt()
                val iy = bottom + (pictureH * (1 - y) - ih / 2).toInt()
                GLES20.glEnable(GLES20.GL_SCISSOR_TEST); GLES20.glScissor(ix - 1, iy - 1, iw + 2, ih + 2)
                GLES20.glClearColor(.85f, .85f, .85f, 1f); GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
                GLES20.glViewport(ix, iy, iw, ih)
                draw(cameraTextureId, true, cameraMatrix, cameraAspect, aspect, cameraRotation, false)
            }
        }
        banner.draw(bannerSettings, (System.nanoTime() - bannerEpochNs) / 1_000_000_000.0,
            left,bottom,pictureW,pictureH) { id -> draw(id,false,identity,1f,1f,0,false) }
        if (pts != null) {
            check(EGLExt.eglPresentationTimeANDROID(display, target, pts))
        }
        check(EGL14.eglSwapBuffers(display, target))
    }
    private val identity = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
    private fun draw(id: Int, external: Boolean, transform: FloatArray, sourceAspect: Float, targetAspect: Float, rotation: Int, mirror: Boolean) {
        val sx = min(1f, sourceAspect / targetAspect); val sy = min(1f, targetAspect / sourceAspect)
        val positions = floatArrayOf(-sx, -sy, sx, -sy, -sx, sy, sx, sy)
        val coords = if (external) floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)
            else floatArrayOf(0f, 1f, 1f, 1f, 0f, 0f, 1f, 0f)
        for (i in 0..3) {
            var x = coords[i * 2]; var y = coords[i * 2 + 1]
            if (mirror) x = 1 - x
            val oldX = x
            when (rotation) { 90 -> { x = y; y = 1 - oldX }; 180 -> { x = 1 - x; y = 1 - y }; 270 -> { x = 1 - y; y = oldX } }
            coords[i * 2] = x; coords[i * 2 + 1] = y
        }
        val program = if (external) oesProgram else imageProgram
        GLES20.glUseProgram(program)
        val pos = GLES20.glGetAttribLocation(program, "position"); val uv = GLES20.glGetAttribLocation(program, "coordinate")
        GLES20.glEnableVertexAttribArray(pos); GLES20.glEnableVertexAttribArray(uv)
        GLES20.glVertexAttribPointer(pos, 2, GLES20.GL_FLOAT, false, 0, floats(positions))
        GLES20.glVertexAttribPointer(uv, 2, GLES20.GL_FLOAT, false, 0, floats(coords))
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(program, "transform"), 1, false, transform, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(if (external) GLES11Ext.GL_TEXTURE_EXTERNAL_OES else GLES20.GL_TEXTURE_2D, id)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "picture"), 0)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(pos); GLES20.glDisableVertexAttribArray(uv)
    }
    private fun floats(values: FloatArray) = ByteBuffer.allocateDirect(values.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(values); position(0) }
    private fun program(fragment: String): Int {
        fun shader(type: Int, source: String): Int = GLES20.glCreateShader(type).also {
            GLES20.glShaderSource(it, source); GLES20.glCompileShader(it)
            val ok = IntArray(1); GLES20.glGetShaderiv(it, GLES20.GL_COMPILE_STATUS, ok, 0)
            check(ok[0] != 0) { GLES20.glGetShaderInfoLog(it) }
        }
        val vertex = shader(GLES20.GL_VERTEX_SHADER, "attribute vec2 position; attribute vec2 coordinate; uniform mat4 transform; varying vec2 uv; void main(){gl_Position=vec4(position,0.,1.);uv=(transform*vec4(coordinate,0.,1.)).xy;}")
        val pixel = shader(GLES20.GL_FRAGMENT_SHADER, fragment)
        return GLES20.glCreateProgram().also {
            GLES20.glAttachShader(it, vertex); GLES20.glAttachShader(it, pixel); GLES20.glLinkProgram(it)
            val ok = IntArray(1); GLES20.glGetProgramiv(it, GLES20.GL_LINK_STATUS, ok, 0)
            check(ok[0] != 0) { GLES20.glGetProgramInfoLog(it) }
            GLES20.glDeleteShader(vertex); GLES20.glDeleteShader(pixel)
        }
    }
    private fun fail(error: Throwable) {
        if (!closed.get()) {
            onStatus("Source vidéo : ${error.message ?: error.javaClass.simpleName}")
            onFailure()
        }
        close()
    }
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        handler.post {
            handler.removeCallbacks(renderLoop)
            runCatching { session?.close() }; runCatching { camera?.close() }
            runCatching { player?.release() }
            runCatching { cameraInput?.release() }; runCatching { mediaInput?.release() }
            runCatching { cameraTexture?.release() }; runCatching { mediaTexture?.release() }
            if (display != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(display,previewEgl,previewEgl,eglContext)
                banner.release()
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (encoderEgl != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, encoderEgl)
                if (previewEgl != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, previewEgl)
                EGL14.eglDestroyContext(display, eglContext); EGL14.eglTerminate(display)
            }
            runCatching { encoder?.close() }; runCatching { previewSurface?.release() }
        }
    }
    private companion object {
        val renderThread = HandlerThread("datv-source-compositor").apply { start() }
    }
}
