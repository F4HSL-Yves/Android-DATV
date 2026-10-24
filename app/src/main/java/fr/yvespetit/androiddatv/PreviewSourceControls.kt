package fr.yvespetit.androiddatv

import android.content.Context
import android.graphics.BitmapFactory
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.foundation.background
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale

@Composable internal fun PreviewSourceControls(
    source: PreviewVideoSource, audio: PreviewAudioSource, media: PreviewMedia?,
    camera: PreviewCameraSettings, limits: PreviewCameraLimits, streaming: Boolean, status: String, formatLabel: String,
    previewEnabled: Boolean, overlayEnabled: Boolean, overlaySize: Float,
    importing: Boolean, capabilities: DeviceCapabilities?,
    cameraPermission: Boolean, audioPermission: Boolean,
    onHelp: () -> Unit, onPreview: () -> Unit, onSource: (PreviewVideoSource) -> Unit,
    onAudio: (PreviewAudioSource) -> Unit, onCamera: (PreviewCameraSettings) -> Unit,
    onOverlay: () -> Unit, onOverlaySize: (Float) -> Unit, onCameraPermission: () -> Unit,
    onAudioPermission: () -> Unit,
) {
    Column(Modifier.width(260.dp).fillMaxHeight().verticalScroll(rememberScrollState()).padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Column(Modifier.weight(1f)) {
                PreviewText(if(streaming) "● EN ÉMISSION" else "APERÇU", if(streaming) DatvGreen else Color.LightGray)
                PreviewText(formatLabel)
                PreviewText(status, Color.Gray, maxLines = 2)
            }
            PreviewButton("", false, "Aide et état du TS", Modifier.width(30.dp), icon = "help", action = onHelp)
            PreviewButton("", false, "Afficher ou couper l’aperçu", Modifier.width(30.dp), icon = if(previewEnabled) "eye-off" else "eye", action = onPreview)
        }
        HorizontalDivider(color = Color(0xFF38383A))
        Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            PreviewVideoSource.entries.forEach { mode ->
                PreviewButton(mode.title, source == mode, mode.title, Modifier.weight(1f), enabled = !importing,
                    icon = when(mode) { PreviewVideoSource.Camera -> "still-camera"; PreviewVideoSource.File -> "folder"; PreviewVideoSource.Photos -> "photo" }) { onSource(mode) }
            }
        }
        if(source == PreviewVideoSource.Camera) {
            if(!cameraPermission) PreviewButton("Autoriser la caméra", false, "Autoriser la caméra", action = onCameraPermission)
            PreviewToggle(if(camera.front) "Caméra avant" else "Caméra arrière", camera.front,
                enabled = capabilities?.cameras?.any { it.facing == "Avant" } == true) { onCamera(PreviewCameraSettings(front = it)) }
            HorizontalDivider(color = Color(0xFF38383A))
            Row(verticalAlignment = Alignment.CenterVertically) {
                PreviewText("Zoom", modifier = Modifier.width(55.dp))
                PreviewSlider(camera.zoom.coerceIn(1f,maxOf(1f,limits.zoomMax)), { onCamera(camera.copy(zoom = it)) }, Modifier.weight(1f).height(28.dp),
                    enabled = limits.zoomMax > 1f, valueRange = 1f..maxOf(1.1f,limits.zoomMax))
                PreviewText("%.1f×".format(Locale.FRANCE,camera.zoom), modifier = Modifier.width(35.dp))
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                PreviewText("Exposition", modifier = Modifier.width(55.dp))
                PreviewSlider(camera.exposure.toFloat().coerceIn(limits.exposureMin.toFloat(),limits.exposureMax.toFloat()), { onCamera(camera.copy(exposure = it.toInt())) },
                    Modifier.weight(1f).height(28.dp), enabled = limits.exposureMax > limits.exposureMin,
                    valueRange = limits.exposureMin.toFloat()..maxOf(limits.exposureMin + 1,limits.exposureMax).toFloat())
                PreviewText("%+.1f".format(Locale.FRANCE,camera.exposure * limits.exposureStep), modifier = Modifier.width(35.dp))
            }
            if(limits.focus) PreviewToggle("Mise au point automatique",camera.autoFocus) { onCamera(camera.copy(autoFocus = it)) }
            if(limits.exposureLock) PreviewToggle("Exposition automatique",camera.autoExposure) { onCamera(camera.copy(autoExposure = it)) }
            if(limits.whiteBalanceLock) PreviewToggle("Balance des blancs automatique",camera.autoWhiteBalance) { onCamera(camera.copy(autoWhiteBalance = it)) }
            if(limits.torch) PreviewToggle("Torche",camera.torch) { onCamera(camera.copy(torch = it)) }
        } else {
            PreviewText("${if(media?.isVideo == true) "▤" else "▧"}  ${media?.name ?: "Aucun média"}",Color.LightGray)
            PreviewButton(if(overlayEnabled) "Caméra incrustée" else "Incruster la caméra",overlayEnabled,
                "Incruster la caméra avant dans le média et le TS", enabled = media != null && capabilities?.cameras?.isNotEmpty() == true, icon = "window", action = onOverlay)
            if(overlayEnabled) Row(verticalAlignment = Alignment.CenterVertically) {
                PreviewText("Taille",modifier = Modifier.width(38.dp))
                PreviewSlider(overlaySize,onOverlaySize,Modifier.weight(1f).height(28.dp),valueRange = .25f.. .75f)
                PreviewText("${(overlaySize*100).toInt()} %",modifier = Modifier.width(34.dp))
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically,horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            PreviewText("Audio",modifier = Modifier.width(32.dp))
            PreviewAudioSource.entries.filter { it != PreviewAudioSource.Soundtrack || (source != PreviewVideoSource.Camera && media?.hasAudio == true) }.forEach { mode ->
                PreviewButton(mode.title,audio == mode,"Source audio : ${mode.title}",Modifier.weight(1f),small = true) { onAudio(mode) }
            }
        }
        if(audio == PreviewAudioSource.Microphone && !audioPermission) PreviewButton("Autoriser le micro",false,"Autoriser le microphone",action = onAudioPermission)
    }
}
@Composable private fun PreviewText(text: String, color: Color = Color.White, maxLines: Int = 1, modifier: Modifier = Modifier) {
    Text(text,modifier,color,fontSize = 11.sp,lineHeight = 13.sp,maxLines = maxLines,overflow = TextOverflow.Ellipsis)
}
@Composable private fun PreviewButton(text: String,active: Boolean,description: String,modifier: Modifier = Modifier,
                                     enabled: Boolean = true,small: Boolean = false,icon: String? = null,action: () -> Unit) {
    Box(modifier.height(if(small) 27.dp else 32.dp).background(if(active) DatvBlue else Color(0xFF303034),RoundedCornerShape(7.dp))
        .alpha(if(enabled) 1f else .4f).clickable(enabled = enabled,onClick = action).semantics { contentDescription = description }
        .padding(horizontal = 4.dp),contentAlignment = Alignment.Center) {
        Row(verticalAlignment = Alignment.CenterVertically,horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            if(icon != null) DatvIcon(icon,if(active) Color.White else DatvBlue,Modifier.size(15.dp))
            if(text.isNotEmpty()) Text(text,color = Color.White,fontSize = if(small && text=="Bande son") 8.sp else if(small) 9.sp else 11.sp,lineHeight = 12.sp,maxLines = 1,
                overflow = TextOverflow.Ellipsis,fontWeight = if(active) FontWeight.SemiBold else FontWeight.Normal)
        }
    }
}
@Composable private fun PreviewToggle(title: String,checked: Boolean,enabled: Boolean = true,action: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().height(30.dp),verticalAlignment = Alignment.CenterVertically) {
        PreviewText(title,modifier = Modifier.weight(1f))
        Box(Modifier.size(34.dp,20.dp).background(if(checked) DatvGreen else Color(0xFF505055),RoundedCornerShape(12.dp))
            .alpha(if(enabled) 1f else .4f).clickable(enabled = enabled) { action(!checked) }
            .padding(2.dp).semantics { contentDescription = "$title : ${if(checked) "activé" else "désactivé"}" },
            contentAlignment = if(checked) Alignment.CenterEnd else Alignment.CenterStart) {
            Box(Modifier.size(16.dp).background(Color.White,RoundedCornerShape(10.dp)))
        }
    }
}
@Composable private fun PreviewSlider(value: Float,onValueChange: (Float) -> Unit,modifier: Modifier,
    enabled: Boolean = true,valueRange: ClosedFloatingPointRange<Float>) {
    val callback by rememberUpdatedState(onValueChange)
    val fraction = ((value - valueRange.start) / (valueRange.endInclusive - valueRange.start)).coerceIn(0f,1f)
    Canvas(modifier.alpha(if(enabled) 1f else .4f).semantics {
        progressBarRangeInfo = ProgressBarRangeInfo(value,valueRange)
        setProgress { if(enabled) { callback(it.coerceIn(valueRange)); true } else false }
    }.pointerInput(valueRange,enabled) {
        if(enabled) detectTapGestures { p ->
            val f = ((p.x - 10.dp.toPx()) / (size.width - 20.dp.toPx())).coerceIn(0f,1f)
            callback(valueRange.start + f * (valueRange.endInclusive - valueRange.start))
        }
    }.pointerInput(valueRange,enabled) {
        if(enabled) detectDragGestures { change, _ ->
            change.consume()
            val f = ((change.position.x - 10.dp.toPx()) / (size.width - 20.dp.toPx())).coerceIn(0f,1f)
            callback(valueRange.start + f * (valueRange.endInclusive - valueRange.start))
        }
    }) {
        val radius = 9.dp.toPx(); val y = size.height / 2
        val x = radius + (size.width - radius * 2) * fraction
        drawRoundRect(Color(0xFF505055),Offset(radius,y-2.dp.toPx()),Size(size.width-radius*2,4.dp.toPx()),CornerRadius(2.dp.toPx()))
        drawRoundRect(DatvBlue,Offset(radius,y-2.dp.toPx()),Size((x-radius).coerceAtLeast(0f),4.dp.toPx()),CornerRadius(2.dp.toPx()))
        drawCircle(Color(0xFFF2F2F7),radius,Offset(x,y))
    }
}
internal fun previewCameraLimits(context: Context,id: String?): PreviewCameraLimits = if(id == null) PreviewCameraLimits() else runCatching {
    val c = context.getSystemService(CameraManager::class.java).getCameraCharacteristics(id)
    PreviewCameraLimits(c[CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM] ?: 1f,
        c[CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE]?.lower ?: 0,c[CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE]?.upper ?: 0,
        c[CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP]?.toFloat() ?: 0f,
        CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO in (c[CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES] ?: intArrayOf()),
        c[CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE] == true,c[CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE] == true,
        c[CameraCharacteristics.FLASH_INFO_AVAILABLE] == true)
}.getOrDefault(PreviewCameraLimits())

internal fun inspectPreviewMedia(context: Context,uri: Uri): PreviewMedia {
    var name = uri.lastPathSegment ?: "Média"
    context.contentResolver.query(uri,arrayOf(OpenableColumns.DISPLAY_NAME),null,null,null)?.use { if(it.moveToFirst()) name = it.getString(0) }
    if(context.contentResolver.getType(uri)?.startsWith("image/") == true) {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri).use { BitmapFactory.decodeStream(it,null,bounds) }
        check(bounds.outWidth > 0 && bounds.outHeight > 0) { "Format d’image non pris en charge" }
        return PreviewMedia(uri,name,false,false,bounds.outWidth,bounds.outHeight)
    }
    val metadata = MediaMetadataRetriever()
    try {
        metadata.setDataSource(context,uri)
        val width = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
        val height = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
        check(width > 0 && height > 0) { "Aucune piste vidéo lisible" }
        val rotation = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
        val extractor = MediaExtractor()
        val hasAudio = try { extractor.setDataSource(context,uri,null); (0 until extractor.trackCount).any {
            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
        } } finally { extractor.release() }
        return PreviewMedia(uri,name,true,hasAudio,if(rotation % 180 != 0) height else width,if(rotation % 180 != 0) width else height,rotation)
    } finally { metadata.release() }
}
