package fr.yvespetit.androiddatv

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import fr.yvespetit.androiddatv.streaming.AdtsHeader
import fr.yvespetit.androiddatv.streaming.UdpEndpoint
import java.util.Locale

@Composable internal fun TsSettingsPage(
    capabilities: DeviceCapabilities?, settings: TransmissionSettings, telemetry: MqttTelemetryState,
    controls: CameraStreamControls, busy: Boolean, destination: String,
    onSettingsChange: (TransmissionSettings) -> Unit,
    onApplyDestination: (String,(Result<Unit>) -> Unit) -> Unit,
) {
    val editable = !controls.running && !busy
    val focus = LocalFocusManager.current
    var draft by rememberSaveable(destination) { mutableStateOf(destination) }
    var destinationStatus by rememberSaveable { mutableStateOf("") }
    var sending by remember { mutableStateOf(false) }
    val presets = datvVideoPresets.filter { preset -> capabilities?.hevcEncoders?.any {
        it.usesSurfaceInput && it.supportedPresets[preset.label]?.isNotEmpty() == true
    } == true }
    val rates = capabilities?.hevcEncoders?.filter { it.usesSurfaceInput }
        ?.flatMap { it.supportedPresets[settings.resolutionLabel].orEmpty() }?.distinct()?.sorted().orEmpty()
    val audioRates = capabilities?.aacEncoders?.flatMap { it.sampleRates.ifEmpty { AdtsHeader.supportedSampleRates } }
        ?.filter { it in AdtsHeader.supportedSampleRates && it <= 48_000 }?.distinct()?.sorted().orEmpty()
    val audioBitrates = supportedTsAudioBitrates(capabilities,settings.audioSampleRate)
    fun applyDestination() {
        if(!editable || !telemetry.connected || sending) return
        val normalized = draft.trim()
        if(UdpEndpoint.parse(normalized) == null) { destinationStatus = "Adresse UDP invalide"; return }
        focus.clearFocus(); sending = true; destinationStatus = "Envoi de la source TS…"
        onApplyDestination(normalized) { result ->
            sending = false
            destinationStatus = result.fold({ "Source TS : $normalized" },{ "Erreur : ${it.message}" })
        }
    }
    Column(Modifier.fillMaxSize().background(Color.Black).clipToBounds()
        .verticalScroll(rememberScrollState()).padding(horizontal = 46.dp,vertical = 18.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)) {
        TsGroup("Vidéo") {
            TsChoice("Résolution",settings.resolutionLabel,presets.map { it.label },editable,
                { label -> datvVideoPresets.firstOrNull { it.label == label }?.let { "$label · ${it.width}×${it.height}" } ?: label }) { label ->
                val validRates = capabilities?.hevcEncoders?.filter { it.usesSurfaceInput }?.flatMap { it.supportedPresets[label].orEmpty() }?.distinct()?.sorted().orEmpty()
                onSettingsChange(settings.copy(resolutionLabel = label,videoFrameRate = settings.videoFrameRate.takeIf { it in validRates } ?: validRates.lastOrNull() ?: settings.videoFrameRate))
            }
            TsStepper("Débit vidéo",settings.videoBitrateKbps,40..20_000,10,"kbit/s",editable) { onSettingsChange(settings.copy(videoBitrateKbps = it)) }
            TsNote("Valeur proposée à 70 % du budget TS MQTT, puis ajustable par pas de 10 kbit/s. Recalculée si le budget change.")
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Color(0xFF45454B)).alpha(if(editable) 1f else .45f)) {
                VideoBurstConstraint.entries.forEach { level ->
                    Box(Modifier.weight(1f).height(32.dp).clip(RoundedCornerShape(16.dp))
                        .background(if(settings.videoBurstConstraint == level) Color(0xFF77777F) else Color.Transparent)
                        .clickable(enabled = editable) { onSettingsChange(settings.copy(videoBurstConstraint = level)) },contentAlignment = Alignment.Center) {
                        Text(level.label,color = Color.White,fontSize = 13.sp)
                    }
                }
            }
            TsNote(settings.videoBurstConstraint.explanation)
            TsNote("Android : latence selon le codec ; le tampon VBV iOS n’est pas garanti.")
            TsStepper("Cadence",settings.videoFrameRate,5..30,1,"ips",editable,allowedValues = rates) { onSettingsChange(settings.copy(videoFrameRate = it)) }
            TsStepper("PTS−PCR",settings.videoPtsPcrDelayMilliseconds,500..3_000,100,"ms",editable) {
                onSettingsChange(settings.copy(videoPtsPcrDelayMilliseconds = it,antiDriftSafetyMarginMilliseconds = minOf(settings.antiDriftSafetyMarginMilliseconds,it)))
            }
            TsStepper("Marge anti-dérive",settings.antiDriftSafetyMarginMilliseconds,0..settings.videoPtsPcrDelayMilliseconds,50,"ms",editable) {
                onSettingsChange(settings.copy(antiDriftSafetyMarginMilliseconds = it))
            }
            TsNote("Rejet à partir de ${settings.antiDriftQueueThresholdMilliseconds} ms de file. Réduire la marge rend l’anti-dérive moins agressif.")
        }
        TsGroup("Audio AAC-LC mono") {
            TsChoice("Débit audio",settings.audioBitrateKbps,audioBitrates,editable,{ "$it kbit/s" }) { onSettingsChange(settings.copy(audioBitrateKbps = it)) }
            TsChoice("Échantillonnage",settings.audioSampleRate,audioRates,editable,{ "$it Hz" }) { rate ->
                val bitrates = supportedTsAudioBitrates(capabilities,rate)
                onSettingsChange(settings.copy(audioSampleRate = rate,audioBitrateKbps = settings.audioBitrateKbps.takeIf { it in bitrates } ?: bitrates.minByOrNull { kotlin.math.abs(it-settings.audioBitrateKbps) } ?: settings.audioBitrateKbps))
            }
            TsNote("Pour réduire le débit, choisir une fréquence plus basse. Les débits affichés sont ceux acceptés par le codec sur cet appareil.")
            TsStepper("Retard",settings.audioDelayMilliseconds,-1_000..3_000,100,"ms",editable) { onSettingsChange(settings.copy(audioDelayMilliseconds = it)) }
        }
        TsGroup("Bandeau défilant") {
            Row(Modifier.fillMaxWidth().height(40.dp),verticalAlignment = Alignment.CenterVertically) {
                Text("Incruster dans la vidéo émise",color = Color.White,fontSize = 15.sp,modifier = Modifier.weight(1f))
                TsToggle(settings.bannerEnabled,!busy) { onSettingsChange(settings.copy(bannerEnabled = it)) }
            }
            TsInput(settings.bannerText,{ onSettingsChange(settings.copy(bannerText = it.take(300))) },!busy,"Texte du bandeau",KeyboardType.Text)
            TsStepper("Traversée de l’écran",settings.bannerCrossingDuration,3..60,1,"s",!busy) { onSettingsChange(settings.copy(bannerCrossingDuration = it)) }
            TsNote("Blanc, une ligne en haut, de droite à gauche. Une durée courte accélère le défilement. Modifiable pendant l’émission. ${settings.bannerText.length}/300 caractères.",false)
            TsNote("Le bandeau est visible dans l’aperçu et dans le flux émis, même si l’aperçu est ensuite coupé.",false)
        }
        TsGroup("Sortie MPEG-TS") {
            val budget = telemetry.transportBitrateBps
            if(budget != null && budget > 0) {
                Text("Budget TS MQTT : ${String.format(Locale.FRANCE,"%.1f",budget / 1000.0)} kbit/s",color = Color.White,fontSize = 15.sp)
                TsNote("$budget bit/s • minimum conseillé : ${settings.minimumTransportBitrateKbps} kbit/s",false,
                    if(settings.hasSufficientTransportBitrate) Color(0xFFD0D0D4) else Color(0xFFFFAD43))
            } else {
                Text("En attente du budget TS MQTT",color = Color(0xFFFFAD43),fontSize = 15.sp)
                TsNote("L’émission sera disponible après réception de la valeur du modulateur.",false)
            }
            Row(Modifier.fillMaxWidth(),verticalAlignment = Alignment.CenterVertically,horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("UDP",color = Color.White,fontSize = 15.sp)
                Box(Modifier.weight(1f)) { TsInput(draft,{ draft = it },editable && !sending,"Adresse:port",KeyboardType.Ascii,::applyDestination) }
                TextButton(onClick = ::applyDestination,enabled = editable && telemetry.connected && !sending) { Text("Appliquer",fontSize = 13.sp) }
            }
            if(destinationStatus.isNotEmpty()) TsNote(destinationStatus,false)
        }
        if(controls.timingStatus.isNotBlank()) Text(controls.timingStatus,color = Color(0xFFD0D0D4),fontSize = 11.sp,lineHeight = 15.sp)
        if(controls.status.isNotBlank()) Text(controls.status,color = Color(0xFFD0D0D4),fontSize = 11.sp,lineHeight = 15.sp)
    }
}

internal fun supportedTsAudioBitrates(capabilities: DeviceCapabilities?, sampleRate: Int): List<Int> =
    listOf(8,12,16,24,32,48,64,96,128,192,256,320).filter { kbps ->
        capabilities?.aacEncoders?.any {
            (it.sampleRates.isEmpty() || sampleRate in it.sampleRates) &&
                (it.maximumChannels ?: 1) >= 1 &&
                (it.minimumBitrate == null || kbps*1000 >= it.minimumBitrate) &&
                (it.maximumBitrate == null || kbps*1000 <= it.maximumBitrate)
        } == true
    }

@Composable private fun TsGroup(title: String,content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().background(Color(0xFF29292D),RoundedCornerShape(12.dp)).padding(14.dp),verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title,color = Color.White,fontSize = 16.sp,fontWeight = FontWeight.SemiBold)
        content()
    }
}
@Composable private fun TsNote(text: String,centered: Boolean = true,color: Color = Color(0xFFD0D0D4)) {
    Text(text,color = color,fontSize = 11.sp,lineHeight = 15.sp,textAlign = if(centered) TextAlign.Center else TextAlign.Start,modifier = Modifier.fillMaxWidth())
}
@Composable private fun <T> TsChoice(label: String,value: T,options: List<T>,enabled: Boolean,display: (T) -> String,onChange: (T) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().height(32.dp).alpha(if(enabled) 1f else .45f)
        .clickable(enabled = enabled && options.isNotEmpty()) { expanded = true },verticalAlignment = Alignment.CenterVertically) {
        Text(label,color = Color.White,fontSize = 15.sp,modifier = Modifier.weight(1f))
        Box {
            Row(verticalAlignment = Alignment.CenterVertically,horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(display(value),color = Color.White,fontSize = 15.sp)
                DatvIcon("chevrons",Color.White,Modifier.size(10.dp,15.dp))
            }
            DropdownMenu(expanded,onDismissRequest = { expanded = false }) {
                options.forEach { option -> DropdownMenuItem(text = { Text(display(option),color = if(value == option) DatvBlue else Color.White) },onClick = { expanded = false; onChange(option) }) }
            }
        }
    }
}
@Composable private fun TsStepper(label: String,value: Int,range: IntRange,step: Int,unit: String,enabled: Boolean,allowedValues: List<Int>? = null,onChange: (Int) -> Unit) {
    val lower = allowedValues?.lastOrNull { it < value } ?: if(allowedValues == null) (value-step).takeIf { it >= range.first } else null
    val upper = allowedValues?.firstOrNull { it > value } ?: if(allowedValues == null) (value+step).takeIf { it <= range.last } else null
    Row(Modifier.fillMaxWidth().heightIn(min = 36.dp).alpha(if(enabled) 1f else .45f),verticalAlignment = Alignment.CenterVertically) {
        Text("$label : $value $unit",color = Color.White,fontSize = 15.sp,modifier = Modifier.weight(1f))
        Row(Modifier.clip(RoundedCornerShape(16.dp)).background(Color(0xFF49494F)),verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(40.dp,32.dp).clickable(enabled = enabled && lower != null) { lower?.let(onChange) },contentAlignment = Alignment.Center) { Text("−",color = if(enabled && lower != null) Color.White else Color.Gray,fontSize = 24.sp) }
            Box(Modifier.size(1.dp,20.dp).background(Color(0xFF77777D)))
            Box(Modifier.size(40.dp,32.dp).clickable(enabled = enabled && upper != null) { upper?.let(onChange) },contentAlignment = Alignment.Center) { Text("+",color = if(enabled && upper != null) Color.White else Color.Gray,fontSize = 24.sp) }
        }
    }
}
@Composable private fun TsInput(value: String,onChange: (String) -> Unit,enabled: Boolean,placeholder: String,keyboard: KeyboardType,onDone: () -> Unit = {}) {
    val focus = LocalFocusManager.current
    BasicTextField(value,onChange,enabled = enabled,singleLine = true,textStyle = TextStyle(color = Color.White,fontSize = 15.sp),
        cursorBrush = SolidColor(DatvBlue),modifier = Modifier.fillMaxWidth().background(Color(0xFF171719),RoundedCornerShape(5.dp)).padding(horizontal = 8.dp,vertical = 8.dp),
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false,keyboardType = keyboard,imeAction = ImeAction.Done),keyboardActions = KeyboardActions(onDone = { focus.clearFocus(); onDone() }),
        decorationBox = { inner -> Box { if(value.isEmpty()) Text(placeholder,color = Color.Gray,fontSize = 15.sp); inner() } })
}
@Composable private fun TsToggle(value: Boolean,enabled: Boolean,onChange: (Boolean) -> Unit) {
    Box(Modifier.size(42.dp,26.dp).alpha(if(enabled) 1f else .45f).background(if(value) DatvGreen else Color(0xFF626267),RoundedCornerShape(13.dp))
        .clickable(enabled = enabled) { onChange(!value) }.padding(2.dp),contentAlignment = if(value) Alignment.CenterEnd else Alignment.CenterStart) {
        Box(Modifier.size(22.dp).background(Color.White,RoundedCornerShape(11.dp)))
    }
}
