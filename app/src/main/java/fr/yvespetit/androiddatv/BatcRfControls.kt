package fr.yvespetit.androiddatv

import kotlin.math.roundToInt
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import fr.yvespetit.androiddatv.streaming.LongmyndTsState
import fr.yvespetit.androiddatv.streaming.LongmyndVideoState
import java.util.Locale

internal enum class RfWindowMode(val label: String) {
    Standard("Fenêtre normale"), Minimized("Fenêtre réduite"), FullScreen("Plein écran")
}

/** iOS uses small, labelled steppers rather than full-width Android buttons. */
@Composable
internal fun RfStepper(title: String, value: String, detail: String? = null,
    minusEnabled: Boolean, plusEnabled: Boolean, onMinus: () -> Unit, onPlus: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        RfIconButton("minus", "Diminuer $title", enabled = minusEnabled, onClick = onMinus)
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(title, fontSize = 8.sp, lineHeight = 9.sp, color = Color(0xFFD1D1D6), maxLines = 1)
            Text(value, fontSize = 11.sp, lineHeight = 13.sp, fontWeight = FontWeight.SemiBold,
                fontFamily = FontFamily.Monospace, maxLines = 1)
            if (detail != null) Text(detail, fontSize = 8.sp, lineHeight = 9.sp, fontFamily = FontFamily.Monospace, maxLines = 1)
        }
        RfIconButton("plus", "Augmenter $title", enabled = plusEnabled, onClick = onPlus)
    }
}

@Composable
internal fun RfIconButton(icon: String, description: String, enabled: Boolean = true,
    background: Color = Color(0xFF38383C), tint: Color = DatvBlue, onClick: () -> Unit) {
    Box(Modifier.size(width = 36.dp, height = 27.dp)
        .background(background, RoundedCornerShape(20.dp))
        .semantics { contentDescription = description }
        .clickable(enabled = enabled, onClick = onClick), contentAlignment = Alignment.Center) {
        DatvIcon(icon, if (enabled) tint else Color(0xFF77777B), Modifier.size(18.dp))
    }
}

/** Small code-native line icons, shared by RF controls and bottom navigation. */
@Composable
internal fun DatvIcon(icon: String, tint: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val w = size.width; val h = size.height; val stroke = 1.6.dp.toPx()
        fun line(x1: Float, y1: Float, x2: Float, y2: Float) =
            drawLine(tint, Offset(x1*w,y1*h), Offset(x2*w,y2*h), stroke)
        when (icon) {
            "minus", "plus" -> { line(.18f,.5f,.82f,.5f); if(icon == "plus") line(.5f,.18f,.5f,.82f) }
            "stop" -> drawRoundRect(tint, Offset(w*.22f,h*.22f), androidx.compose.ui.geometry.Size(w*.56f,h*.56f), androidx.compose.ui.geometry.CornerRadius(2.dp.toPx()))
            "play" -> drawPath(Path().apply { moveTo(w*.3f,h*.18f); lineTo(w*.82f,h*.5f); lineTo(w*.3f,h*.82f); close() },tint)
            "window" -> {
                drawRoundRect(tint, Offset(w*.06f,h*.13f), androidx.compose.ui.geometry.Size(w*.62f,h*.53f), style=Stroke(stroke))
                drawRoundRect(tint, Offset(w*.35f,h*.4f), androidx.compose.ui.geometry.Size(w*.59f,h*.47f), style=Stroke(stroke))
            }
            "analysis" -> { line(.02f,.5f,.25f,.5f); line(.25f,.5f,.37f,.15f); line(.37f,.15f,.48f,.85f); line(.48f,.85f,.63f,.3f); line(.63f,.3f,.75f,.5f); line(.75f,.5f,.98f,.5f) }
            "sound", "muted" -> {
                drawPath(Path().apply { moveTo(w*.1f,h*.38f); lineTo(w*.3f,h*.38f); lineTo(w*.55f,h*.16f); lineTo(w*.55f,h*.84f); lineTo(w*.3f,h*.62f); lineTo(w*.1f,h*.62f); close() },tint)
                if(icon == "muted") line(.08f,.08f,.93f,.92f)
                else { drawArc(tint,-50f,100f,false,Offset(w*.4f,h*.12f),androidx.compose.ui.geometry.Size(w*.5f,h*.76f),style=Stroke(stroke)) }
            }
            "camera" -> { drawRoundRect(tint,Offset(w*.03f,h*.23f),androidx.compose.ui.geometry.Size(w*.62f,h*.55f),style=Stroke(stroke)); line(.65f,.4f,.94f,.24f);line(.94f,.24f,.94f,.77f);line(.94f,.77f,.65f,.6f) }
            "still-camera" -> { drawRoundRect(tint,Offset(w*.07f,h*.25f),androidx.compose.ui.geometry.Size(w*.86f,h*.6f),androidx.compose.ui.geometry.CornerRadius(w*.12f),style=Stroke(stroke));drawCircle(tint,w*.19f,Offset(w*.5f,h*.55f),style=Stroke(stroke));line(.25f,.25f,.32f,.13f);line(.32f,.13f,.64f,.13f);line(.64f,.13f,.71f,.25f) }
            "folder" -> { drawPath(Path().apply {moveTo(w*.08f,h*.24f);lineTo(w*.4f,h*.24f);lineTo(w*.5f,h*.35f);lineTo(w*.92f,h*.35f);lineTo(w*.92f,h*.85f);lineTo(w*.08f,h*.85f);close()},tint,style=Stroke(stroke)) }
            "photo" -> { drawRoundRect(tint,Offset(w*.08f,h*.13f),androidx.compose.ui.geometry.Size(w*.84f,h*.74f),style=Stroke(stroke));drawCircle(tint,w*.07f,Offset(w*.65f,h*.33f));line(.15f,.78f,.4f,.47f);line(.4f,.47f,.6f,.7f);line(.6f,.7f,.75f,.56f);line(.75f,.56f,.87f,.75f) }
            "eye", "eye-off" -> {drawOval(tint,Offset(w*.05f,h*.28f),androidx.compose.ui.geometry.Size(w*.9f,h*.44f),style=Stroke(stroke));drawCircle(tint,w*.13f,style=Stroke(stroke));if(icon=="eye-off")line(.08f,.08f,.92f,.92f)}
            "help" -> {drawCircle(tint,w*.43f,style=Stroke(stroke));drawArc(tint,195f,210f,false,Offset(w*.34f,h*.25f),androidx.compose.ui.geometry.Size(w*.32f,h*.28f),style=Stroke(stroke));line(.51f,.49f,.51f,.62f);drawCircle(tint,w*.025f,Offset(w*.51f,h*.74f))}
            "power" -> { drawArc(tint,-45f,270f,false,Offset(w*.12f,h*.14f),androidx.compose.ui.geometry.Size(w*.76f,h*.76f),style=Stroke(stroke));line(.5f,.05f,.5f,.52f) }
            "chevrons" -> { line(.25f,.35f,.5f,.1f);line(.5f,.1f,.75f,.35f);line(.25f,.65f,.5f,.9f);line(.5f,.9f,.75f,.65f) }
            "globe" -> { drawCircle(tint,w*.42f,style=Stroke(stroke)); drawOval(tint,Offset(w*.29f,h*.08f),androidx.compose.ui.geometry.Size(w*.42f,h*.84f),style=Stroke(stroke));line(.08f,.5f,.92f,.5f);line(.18f,.28f,.82f,.28f);line(.18f,.72f,.82f,.72f) }
            "radio" -> { drawCircle(tint,w*.07f,Offset(w*.5f,h*.35f));line(.5f,.44f,.5f,.9f); for (r in listOf(.28f,.43f)) { drawArc(tint,140f,80f,false,Offset(w*(.5f-r),h*(.35f-r)),androidx.compose.ui.geometry.Size(w*r*2,h*r*2),style=Stroke(stroke));drawArc(tint,-40f,80f,false,Offset(w*(.5f-r),h*(.35f-r)),androidx.compose.ui.geometry.Size(w*r*2,h*r*2),style=Stroke(stroke)) } }
            else -> { for (i in 1..3) { val y=i*.25f;line(.08f,y,.92f,y);drawCircle(tint,w*.08f,Offset(w*(if(i==2) .65f else .35f),h*y)) } }
        }
    }
}

@Composable
internal fun BatcTransmissionBar(settings: SdrSettings, telemetry: MqttTelemetryState,
    stream: CameraStreamControls, pttActive: Boolean, pttBusy: Boolean,
    onTxFrequency: (Int) -> Unit, onGain: (Int) -> Unit, onTogglePtt: () -> Unit) {
    Row(Modifier.fillMaxWidth().height(40.dp).background(Color(0xFF19191D))
        .padding(horizontal=10.dp), horizontalArrangement=Arrangement.spacedBy(8.dp),
        verticalAlignment=Alignment.CenterVertically) {
        RfStepper("TX QO-100 MHz", "%.2f".format(Locale.US, settings.transmitFrequencyKHz/1000.0+8089.5),
            "SDR %.2f".format(Locale.US,settings.transmitFrequencyKHz/1000.0),
            telemetry.connected && !stream.running && settings.transmitFrequencyKHz>1000,
            telemetry.connected && !stream.running && settings.transmitFrequencyKHz<6_000_000,
            {onTxFrequency((settings.transmitFrequencyKHz-250).coerceAtLeast(1000))},
            {onTxFrequency((settings.transmitFrequencyKHz+250).coerceAtMost(6_000_000))})
        Text("Gain ${settings.gainDb} dB",fontSize=12.sp,lineHeight=14.sp,fontWeight=FontWeight.SemiBold)
        Slider(value=settings.gainDb.toFloat(), onValueChange={ sliderGainDb(it).let { gain -> if(gain != settings.gainDb) onGain(gain) } },
            valueRange=-50f..0f, steps=49, enabled=telemetry.connected && pttActive && !pttBusy,
            modifier=Modifier.weight(1f).height(36.dp),
            colors=SliderDefaults.colors(thumbColor=Color(0xFFF2F2F7),activeTrackColor=DatvBlue))
        Text(if(telemetry.connected) telemetry.paTemperatureCelsius?.let {"PA %.1f °C".format(Locale.FRANCE,it)} ?: "PA — °C" else "PA — °C",
            fontSize=12.sp,lineHeight=14.sp,fontWeight=FontWeight.SemiBold,maxLines=1)
        BatcPill(if(stream.running) "TS ON" else "TS OFF",stream.running,
            telemetry.connected && (stream.running || stream.canStartNetwork),stream.toggleNetwork)
        BatcPill(if(pttActive) "PTT ON" else "PTT OFF",pttActive,telemetry.connected && !pttBusy,onTogglePtt)
    }
}

@Composable
private fun BatcPill(label: String, active: Boolean, enabled: Boolean, onClick: () -> Unit) {
    Box(Modifier.height(30.dp).background(if(enabled) {if(active) DatvRed else DatvGreen} else Color(0xFF38383C), RoundedCornerShape(20.dp))
        .clickable(enabled=enabled,onClick=onClick).padding(horizontal=12.dp),contentAlignment=Alignment.Center) {
        Text(label,fontSize=13.sp,lineHeight=16.sp,fontWeight=FontWeight.SemiBold,color=Color.White)
    }
}

@Composable
internal fun RfReturnWindow(mode: RfWindowMode, settings: SdrSettings, telemetry: MqttTelemetryState,
    ts: LongmyndTsState, video: LongmyndVideoState, muted: Boolean,
    receiveTsSource: ReceiveTsSource, zynqMerDb: Float?, zynqMerThresholdDb: String?,
    onMode: (RfWindowMode) -> Unit, onTune: (Int, Int) -> Unit,
    onMute: () -> Unit, onReceiver: () -> Unit, modifier: Modifier,
    picture: @Composable (Modifier) -> Unit) {
    var choices by remember { mutableStateOf(false) }
    var analysis by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(if(mode==RfWindowMode.FullScreen) 0.dp else 10.dp)
    Column(modifier.background(Color(0xF02D2D38),shape).border(1.dp,Color(0x59FFFFFF),shape)) {
        if(mode!=RfWindowMode.Minimized) {
            val pictureModifier = if(mode==RfWindowMode.FullScreen) Modifier.weight(1f).fillMaxWidth()
                else Modifier.fillMaxWidth().aspectRatio(16f/9f)
            picture(if (mode == RfWindowMode.FullScreen) pictureModifier else pictureModifier.clickable {
                onMode(if(mode==RfWindowMode.FullScreen) RfWindowMode.Standard else RfWindowMode.FullScreen)
            })
        }
        Row(Modifier.fillMaxWidth().height(34.dp).background(Color(0xFF323044)).padding(horizontal=5.dp),
            verticalAlignment=Alignment.CenterVertically) {
            // 1 kHz steps for fine tuning of narrow signals (66 kS/s 8PSK); sent only when the value changes.
            RfStepper("RX kHz","${settings.receiveFrequencyKHz}",
                minusEnabled=telemetry.connected && settings.receiveFrequencyKHz>SdrSettings.receiveFrequencyRangeKHz.first,
                plusEnabled=telemetry.connected && settings.receiveFrequencyKHz<SdrSettings.receiveFrequencyRangeKHz.last,
                onMinus={SdrSettings.steppedReceiveFrequencyKHz(settings.receiveFrequencyKHz,-1).let { f ->
                    if(f != settings.receiveFrequencyKHz) onTune(f,settings.receiveSymbolRateKSymbols) }},
                onPlus={SdrSettings.steppedReceiveFrequencyKHz(settings.receiveFrequencyKHz,1).let { f ->
                    if(f != settings.receiveFrequencyKHz) onTune(f,settings.receiveSymbolRateKSymbols) }})
            Spacer(Modifier.weight(1f))
            val rates=SdrSettings.receiveSymbolRatesKSymbols
            val index=rates.indexOf(settings.receiveSymbolRateKSymbols).coerceAtLeast(0)
            RfStepper("SR kS/s","${settings.receiveSymbolRateKSymbols}",
                minusEnabled=telemetry.connected && index>0,plusEnabled=telemetry.connected && index<rates.lastIndex,
                onMinus={onTune(settings.receiveFrequencyKHz,rates[(index-1).coerceAtLeast(0)])},
                onPlus={onTune(settings.receiveFrequencyKHz,rates[(index+1).coerceAtMost(rates.lastIndex)])})
        }
        if(mode!=RfWindowMode.Minimized && (ts.program.isNotEmpty() || ts.provider.isNotEmpty())) {
            Text(listOfNotNull(ts.program.takeIf{it.isNotEmpty()}?.let{"Programme : $it"},
                ts.provider.takeIf{it.isNotEmpty()}?.let{"Fournisseur : $it"}).joinToString("   "),
                fontSize=10.sp,lineHeight=12.sp,maxLines=1,modifier=Modifier.fillMaxWidth().background(Color(0xFF42414C)).padding(horizontal=7.dp,vertical=2.dp))
        }
        Row(Modifier.fillMaxWidth().height(38.dp).background(Color(0xFF42414C)).padding(horizontal=6.dp),
            verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(4.dp)) {
            Text("●",fontSize=10.sp,lineHeight=12.sp,color=if(ts.listening) DatvGreen else Color.Gray)
            val merLabel = if (receiveTsSource == ReceiveTsSource.ZYNQRX) {
                "MER ${zynqMerDb?.let { "%.1f".format(Locale.FRANCE, it) } ?: "—"}/${zynqMerThresholdDb ?: "—"} dB"
            } else {
                "MER ${telemetry.mer ?: "—"}/${receivedMerThreshold(telemetry) ?: "—"} dB"
            }
            if(ts.listening) Text(merLabel,
                fontSize=10.sp,lineHeight=12.sp,maxLines=1,modifier=Modifier.weight(1f)) else Spacer(Modifier.weight(1f))
            if(mode==RfWindowMode.FullScreen) Text("${video.codec ?: "Vidéo —"} · ${video.width ?: "—"}×${video.height ?: "—"} · ${receivedFpsLabel(video.frameRate)} · ${if (receiveTsSource == ReceiveTsSource.ZYNQRX) "ZynqRx" else "${telemetry.modulation ?: "—"} · FEC ${telemetry.fec ?: "—"}"}",fontSize=10.sp,lineHeight=12.sp,maxLines=1)
            Box {
                RfIconButton("window","Affichage du retour RF : ${mode.label}",onClick={choices=true})
                DropdownMenu(expanded=choices,onDismissRequest={choices=false}) {
                    RfWindowMode.entries.forEach { choice -> DropdownMenuItem(text={Text(choice.label)},
                        onClick={onMode(choice);choices=false}) }
                }
            }
            RfIconButton("analysis","Analyser le flux TS reçu",onClick={analysis=true})
            RfIconButton(if(muted) "muted" else "sound",if(muted) "Réactiver le son du retour RF" else "Couper le son du retour RF",onClick=onMute)
            RfIconButton(if(ts.listening) "stop" else "play",if(ts.listening) "Arrêter le retour RF" else "Écouter le retour RF",
                background=if(ts.listening) DatvRed else DatvBlue,tint=Color.White,onClick=onReceiver)
        }
    }
    if(analysis) RfAnalysisDialog(ts){analysis=false}
}

// Thresholds and short-frame correction copied from iOS MQTTController.
internal fun receivedMerThreshold(telemetry: MqttTelemetryState): String? {
    return receivedMerThreshold(telemetry.receiveStandard, telemetry.modulation,
        telemetry.fec, telemetry.shortFrame)
}

/** Only native demodulator metadata is used for ZynqRx, never LongMynd MQTT. */
internal fun zynqMerThreshold(summary: String?): String? {
    val match = nativeSignalSummary.find(summary ?: return null) ?: return null
    return receivedMerThreshold(match.groupValues[1], match.groupValues[2],
        match.groupValues[3], match.groupValues[4].isNotEmpty())
}

private val nativeSignalSummary = Regex("""^(DVB-S2|DVB-S) (QPSK|8PSK|16APSK|32APSK) (\d+/\d+)( short)?(?:\s|$)""")

internal fun receivedMerThreshold(standard: String?, modulationName: String?,
    codeRate: String?, shortFrame: Boolean): String? {
    val modulation = modulationName?.uppercase() ?: return null
    val raw = codeRate ?: return null
    val fec = if("/" in raw) raw else if(raw.length >= 2) raw.take(1)+"/"+raw.drop(1) else raw
    val threshold = when(standard?.uppercase()) {
        "DVB-S2" -> dvbS2MerThresholds["$modulation $fec"]?.let { it + if(shortFrame) 0.25 else 0.0 }
        "DVB-S" -> if(modulation == "QPSK") dvbSMerThresholds[fec] else null
        else -> null
    } ?: return null
    return "%.1f".format(Locale.FRANCE, threshold)
}
private val dvbS2MerThresholds = mapOf(
        "QPSK 1/4" to -2.35,
        "QPSK 1/3" to -1.24,
        "QPSK 2/5" to -0.30,
        "QPSK 1/2" to 1.00,
        "QPSK 3/5" to 2.23,
        "QPSK 2/3" to 3.10,
        "QPSK 3/4" to 4.03,
        "QPSK 4/5" to 4.68,
        "QPSK 5/6" to 5.18,
        "QPSK 8/9" to 6.20,
        "QPSK 9/10" to 6.42,
        "8PSK 3/5" to 5.50,
        "8PSK 2/3" to 6.62,
        "8PSK 3/4" to 7.91,
        "8PSK 5/6" to 9.35,
        "8PSK 8/9" to 10.69,
        "8PSK 9/10" to 10.98,
        "16APSK 2/3" to 8.97,
        "16APSK 3/4" to 10.21,
        "16APSK 4/5" to 11.03,
        "16APSK 5/6" to 11.61,
        "16APSK 8/9" to 12.89,
        "16APSK 9/10" to 13.13,
        "32APSK 3/4" to 12.73,
        "32APSK 4/5" to 13.64,
        "32APSK 5/6" to 14.28,
        "32APSK 8/9" to 15.69,
        "32APSK 9/10" to 16.05
)
private val dvbSMerThresholds = mapOf(
        "1/2" to 4.1,
        "2/3" to 5.9,
        "3/4" to 6.9,
        "5/6" to 7.9,
        "7/8" to 8.5
)

/** toInt() truncates toward zero: -3.9999998 from the slider became -3 and -4 dB was unreachable. */
internal fun sliderGainDb(value: Float): Int = value.roundToInt().coerceIn(-50, 0)
