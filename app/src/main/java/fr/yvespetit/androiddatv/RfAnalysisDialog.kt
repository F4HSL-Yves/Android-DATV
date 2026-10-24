package fr.yvespetit.androiddatv

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import fr.yvespetit.androiddatv.streaming.*
import java.util.Locale
import kotlin.math.abs

private val AnalysisPanel = Color(0xFF2C2C2E)
private val AnalysisCyan = Color(0xFF32D7F5)
private val AnalysisOrange = Color(0xFFFF9F0A)
internal fun analysisPid(pid: Int?): String = pid?.let { String.format(Locale.US,"0x%04X (%d)",it,it) } ?: "—"
internal fun analysisBitrate(value: Double): String = when {
    value <= 0 -> "0 kb/s"
    value >= 1_000_000 -> String.format(Locale.US,"%.2f Mb/s",value / 1_000_000)
    else -> String.format(Locale.US,"%.1f kb/s",value / 1000)
}
private fun clockDelta(value: Double?): String = value?.let { String.format(Locale.US,"%+.1f ms",it) } ?: "—"

@Composable
internal fun RfAnalysisDialog(ts: LongmyndTsState, onDismiss: () -> Unit) {
    val analysis = ts.analysis
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxSize().background(Color(0xFA101012)).padding(vertical = 8.dp)) {
            Box(Modifier.fillMaxWidth().height(48.dp).padding(horizontal = 20.dp)) {
                Text("Analyse du TS reçu", color = Color.White, fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold, modifier = Modifier.align(Alignment.Center))
                TextButton(onClick = onDismiss, modifier = Modifier.align(Alignment.CenterEnd),
                    colors = ButtonDefaults.textButtonColors(contentColor = Color.White, containerColor = Color(0xFF3A3A3C)),
                    shape = RoundedCornerShape(24.dp)) { Text("Fermer") }
            }
            HorizontalDivider(color = Color(0xFF454548))
            LazyColumn(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 32.dp),
                contentPadding = PaddingValues(vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
                item {
                    AnalysisSection("Flux reçu") {
                        AnalysisRow("Débit TS", analysisBitrate(analysis.totalBitrate))
                        AnalysisRow("Débit vidéo", analysis.pids.find { it.pid == ts.videoPid }?.let { analysisBitrate(it.bitrate) } ?: "—")
                        AnalysisRow("Débit audio", analysis.pids.find { it.pid == ts.audioPid }?.let { analysisBitrate(it.bitrate) } ?: "—")
                        AnalysisRow("Codec audio", analysis.audioCodec ?: "—")
                        AnalysisRow("Échantillonnage", analysis.audioSampleRate?.let { "$it Hz" } ?: "—")
                        if (analysis.audioCodec == "AAC") AnalysisRow("Débit AAC utile", analysis.aacBitrate?.let(::analysisBitrate) ?: "—")
                        AnalysisCaption("Vidéo et audio : débit des PID TS, moyenne glissante sur 60 s.")
                        if (analysis.audioCodec == "AAC") AnalysisCaption("Débit AAC utile : trames reçues hors en-têtes et remplissage TS, mesuré sur environ 10 s.")
                        AnalysisRow("Paquets TS", String.format(Locale.US,"%.0f/s",analysis.packetRate))
                        AnalysisRow("Erreurs de continuité", "${ts.continuityErrors}")
                    }
                }
                item {
                    AnalysisSection("Horloges • fenêtre glissante 60 s") {
                        AnalysisRow("PID PCR", analysisPid(ts.pcrPid))
                        TsClockChart(analysis.history)
                        AnalysisRow("●  Vidéo", clockDelta(analysis.videoMilliseconds), AnalysisCyan)
                        AnalysisRow("●  Audio", clockDelta(analysis.audioMilliseconds), AnalysisOrange)
                    }
                }
                item { Text("Répartition moyenne des PID • 60 s",color = Color.White,fontWeight = FontWeight.SemiBold) }
                if (analysis.pids.isEmpty()) item {
                    AnalysisSection(null) { AnalysisCaption(if(ts.listening) "En attente des paquets TS…" else "Réception arrêtée") }
                }
                // One rounded group, with separators, just like the iOS List.
                item {
                    Column(Modifier.fillMaxWidth().background(AnalysisPanel,RoundedCornerShape(20.dp)).padding(horizontal = 16.dp)) {
                        analysis.pids.forEachIndexed { index, pid ->
                            if (index > 0) HorizontalDivider(color = Color(0xFF555558))
                            Column(Modifier.padding(vertical = 12.dp)) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Column {
                                        Text(analysisPid(pid.pid),color = Color.White,fontWeight = FontWeight.SemiBold)
                                        Text(pid.role,color = Color(0xFFD1D1D6),fontSize = 12.sp)
                                    }
                                    Column(horizontalAlignment = Alignment.End) {
                                        Text(analysisBitrate(pid.bitrate),color = Color.White)
                                        Text(String.format(Locale.US,"%.1f %% • %.0f pkt/s",pid.share * 100,pid.packetsPerSecond),
                                            color = Color(0xFFD1D1D6),fontSize = 12.sp)
                                    }
                                }
                                Canvas(Modifier.fillMaxWidth().height(4.dp).padding(top = 1.dp)) {
                                    drawLine(Color(0xFF77777D),Offset(0f,size.height / 2),Offset(size.width,size.height / 2),3.dp.toPx())
                                    drawLine(if(pid.pid == 0x1FFF) Color.Gray else Color(0xFF0A84FF),
                                        Offset(0f,size.height / 2),Offset(size.width * pid.share.toFloat().coerceIn(0f,1f),size.height / 2),3.dp.toPx())
                                }
                                if (pid.continuityErrors > 0) Text("${pid.continuityErrors} erreur(s) de continuité",color = AnalysisOrange,fontSize = 12.sp)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AnalysisSection(title: String?, content: @Composable ColumnScope.() -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (title != null) Text(title,color = Color.White,fontWeight = FontWeight.SemiBold)
        Column(Modifier.fillMaxWidth().background(AnalysisPanel,RoundedCornerShape(20.dp)).padding(horizontal = 16.dp),content = content)
    }
}
@Composable
private fun AnalysisRow(label: String, value: String, labelColor: Color = Color.White) {
    Row(Modifier.fillMaxWidth().padding(vertical = 11.dp),verticalAlignment = Alignment.CenterVertically) {
        Text(label,color = labelColor,modifier = Modifier.weight(1f))
        Text(value,color = Color.White)
    }
    HorizontalDivider(color = Color(0xFF555558), thickness = .5.dp)
}
@Composable
private fun AnalysisCaption(text: String) {
    Text(text,color = Color(0xFFD1D1D6),fontSize = 12.sp,modifier = Modifier.padding(vertical = 12.dp))
}

@Composable
private fun TsClockChart(history: List<TsClockPoint>) {
    Column(Modifier.padding(vertical = 10.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Audio (ms)",color = AnalysisOrange,fontSize = 11.sp)
            Text("Sous 0 : rouge",color = Color.Red,fontSize = 11.sp)
            Text("Vidéo (ms)",color = AnalysisCyan,fontSize = 11.sp)
        }
        Canvas(Modifier.fillMaxWidth().height(160.dp)) {
            val left = 50.dp.toPx(); val right = size.width - left
            val top = 10.dp.toPx(); val bottom = size.height - 12.dp.toPx()
            val audio = tsClockRange(history.mapNotNull { it.audioMilliseconds })
            val video = tsClockRange(history.mapNotNull { it.videoMilliseconds })
            val end = history.lastOrNull()?.seconds ?: 60.0
            fun point(time: Double, value: Double, range: ClosedFloatingPointRange<Double>) = Offset(
                (left + (time - (end - 60)) / 60 * (right - left)).toFloat(),
                (bottom - ((value - range.start) / (range.endInclusive - range.start)).coerceIn(0.0,1.0) * (bottom - top)).toFloat())
            val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = android.graphics.Color.LTGRAY; textSize = 9.sp.toPx()
                typeface = android.graphics.Typeface.MONOSPACE
            }
            for (tick in 0..4) {
                val y = bottom - tick / 4f * (bottom - top)
                drawLine(Color(0x557A8AB0),Offset(left,y),Offset(right,y),1.dp.toPx())
                fun label(range: ClosedFloatingPointRange<Double>): String {
                    val value = range.start + (range.endInclusive - range.start) * tick / 4
                    return String.format(Locale.US,if(abs(value) >= 1000) "%.0f" else "%.1f",value)
                }
                paint.textAlign = android.graphics.Paint.Align.RIGHT
                drawContext.canvas.nativeCanvas.drawText(label(audio),left - 4.dp.toPx(),y + paint.textSize / 3,paint)
                paint.textAlign = android.graphics.Paint.Align.LEFT
                drawContext.canvas.nativeCanvas.drawText(label(video),right + 4.dp.toPx(),y + paint.textSize / 3,paint)
            }
            clipRect(left,top,right,bottom) {
                fun track(range: ClosedFloatingPointRange<Double>, color: Color, value: (TsClockPoint) -> Double?) {
                    history.zipWithNext().forEach { (a,b) ->
                        val first = value(a)?.takeIf { it.isFinite() } ?: return@forEach
                        val second = value(b)?.takeIf { it.isFinite() } ?: return@forEach
                        val p1 = point(a.seconds,first,range); val p2 = point(b.seconds,second,range)
                        if ((first < 0 && second > 0) || (first > 0 && second < 0)) {
                            val fraction = -first / (second - first)
                            val zero = point(a.seconds + (b.seconds - a.seconds) * fraction,0.0,range)
                            drawLine(if(first < 0) Color.Red else color,p1,zero,2.dp.toPx())
                            drawLine(if(second < 0) Color.Red else color,zero,p2,2.dp.toPx())
                        } else drawLine(if(first < 0 || second < 0) Color.Red else color,p1,p2,2.dp.toPx())
                    }
                }
                track(audio,AnalysisOrange) { it.audioMilliseconds }
                track(video,AnalysisCyan) { it.videoMilliseconds }
            }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 50.dp),horizontalArrangement = Arrangement.SpaceBetween) {
            Text("−60 s",color = Color.LightGray,fontSize = 10.sp)
            Text("maintenant",color = Color.LightGray,fontSize = 10.sp)
        }
    }
}
