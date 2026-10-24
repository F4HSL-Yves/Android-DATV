package fr.yvespetit.androiddatv

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale

@Composable internal fun SdrSettingsPage(
    settings: SdrSettings, telemetry: MqttTelemetryState, streamRunning: Boolean,
    busy: Boolean, pttActive: Boolean, pttBusy: Boolean, tsDestination: String,
    initializationStatus: String, receiveStatus: String,
    receiveTsSource: ReceiveTsSource, onReceiveTsSourceChange: (ReceiveTsSource) -> Unit,
    onApply: (SdrSettingField,SdrSettings,(Result<Unit>) -> Unit) -> Unit,
    onInitialize: () -> Unit, onReboot: ((Result<Unit>) -> Unit) -> Unit,
    phoneIp: String?,
) {
    val focus = LocalFocusManager.current
    val statuses = remember { mutableStateMapOf<SdrSettingField,String>() }
    var rebootConfirmation by remember { mutableStateOf(false) }
    var rebootStatus by remember { mutableStateOf("") }
    val idle = !streamRunning && !busy
    val rfIdle = !pttActive && !pttBusy
    val emissionEnabled = telemetry.connected && idle && rfIdle
    fun apply(field: SdrSettingField,value: SdrSettings) {
        focus.clearFocus()
        statuses[field] = "Envoi…"
        onApply(field,value) { result ->
            statuses[field] = result.fold(onSuccess = {
                when(field) {
                    SdrSettingField.Callsign -> "Call mémorisé : ${value.callsign}"
                    SdrSettingField.Address -> ""
                    SdrSettingField.LnbOffset -> "Offset LNB : ${"%.3f".format(Locale.FRANCE,value.lnbOffsetKHz/1000.0)} MHz"
                    SdrSettingField.LnbPort -> "Port LNB : ${value.lnbPort.name} • ${if(telemetry.connected) "commande envoyée" else "mémorisé • en attente de MQTT"}"
                    SdrSettingField.LongmyndAddress -> "Sortie TS Longmynd : ${value.longmyndTsAddress}:1234"
                    SdrSettingField.Watchdog -> "Watchdog : ${value.watchdogMinutes} min ${if(telemetry.connected) "envoyées" else "mémorisées • en attente de MQTT"}"
                    SdrSettingField.Temperature -> "Consigne PA : ${value.paTemperatureSetpoint} °C ${if(telemetry.connected) "envoyée" else "mémorisée • en attente de MQTT"}"
                    else -> "Paramètre envoyé"
                }
            },onFailure = { "Erreur : ${it.message}" })
        }
    }
    fun draft(field: SdrSettingField,text: String) {
        parseSdrDraft(field,text,settings).onSuccess { apply(field,it) }
            .onFailure { statuses[field] = "Erreur : ${it.message.orEmpty()}" }
    }
    Column(Modifier.fillMaxSize().background(Color.Black)) {
        Box(Modifier.fillMaxWidth().height(44.dp),contentAlignment = Alignment.Center) {
            Text("Réglages SDR",color = Color.White,fontSize = 17.sp,fontWeight = FontWeight.SemiBold)
        }
        HorizontalDivider(color = SdrDivider)
        Column(Modifier.weight(1f).fillMaxWidth().clipToBounds().verticalScroll(rememberScrollState())
            .padding(horizontal = 46.dp,vertical = 18.dp),verticalArrangement = Arrangement.spacedBy(20.dp)) {
            SdrSection("Connexion SDR • Queue ${if(telemetry.connected) telemetry.queueValue ?: "—" else "—"}") {
                SdrDraftRow("Call :",settings.callsign,idle && rfIdle,KeyboardType.Ascii,uppercase = true) { draft(SdrSettingField.Callsign,it) }
                statuses[SdrSettingField.Callsign]?.let { SdrCaption(it) }
                if(statuses[SdrSettingField.Callsign] == null) HorizontalDivider(color = SdrDivider,thickness = .5.dp)
                SdrDraftRow("Adresse SDR :",settings.brokerAddress,idle && rfIdle,KeyboardType.Decimal,applyOnlyWhenChanged = true) { draft(SdrSettingField.Address,it) }
                SdrValueRow("Adresse IP du téléphone : ${phoneIp ?: "Non disponible (Wi-Fi / Ethernet)"}")
                // A draft/apply message must never hide connection state updates.
                SdrCaption(telemetry.status)
                statuses[SdrSettingField.Address]?.takeIf { it.startsWith("Erreur") }?.let { SdrCaption(it) }
            }
            SdrSection("Émission") {
                SdrChoice("Mode",settings.transmissionMode,SdrSettings.transmissionModes,emissionEnabled,{ it }) { apply(SdrSettingField.Mode,settings.copy(transmissionMode = it)) }
                SdrChoice("Modulation",settings.modulation,SdrSettings.modulations,emissionEnabled,{ it.uppercase(Locale.ROOT) }) {
                    val allowed = SdrSettings.allowedFecs(it,settings.frame)
                    apply(SdrSettingField.Modulation,settings.copy(modulation = it,fec = settings.fec.takeIf { fec -> fec in allowed } ?: "56"))
                }
                SdrChoice("FEC",settings.fec,settings.allowedFecs,emissionEnabled,{ "${it.first()}/${it.drop(1)}" }) { apply(SdrSettingField.Fec,settings.copy(fec = it)) }
                SdrChoice("SR",settings.symbolRate,SdrSettings.symbolRates,emissionEnabled,{ "${it/1000} kS/s" }) { apply(SdrSettingField.SymbolRate,settings.copy(symbolRate = it)) }
                SdrChoice("Trame",settings.frame,SdrSettings.frameTypes,emissionEnabled,{ it.replaceFirstChar(Char::uppercaseChar) }) {
                    val allowed = SdrSettings.allowedFecs(settings.modulation,it)
                    apply(SdrSettingField.Frame,settings.copy(frame = it,fec = settings.fec.takeIf { fec -> fec in allowed } ?: "89"))
                }
                SdrToggle("Pilotes",settings.pilotsEnabled,emissionEnabled) { apply(SdrSettingField.Pilots,settings.copy(pilotsEnabled = it)) }
                statuses.entries.firstOrNull { it.key in listOf(SdrSettingField.Mode,SdrSettingField.Modulation,SdrSettingField.Fec,SdrSettingField.SymbolRate,SdrSettingField.Frame,SdrSettingField.Pilots) && it.value.startsWith("Erreur") }?.let { SdrCaption(it.value) }
            }
            SdrSection("Commande PTT") {
                SdrToggle("Arduino présent",settings.arduinoPresent,idle && rfIdle) { apply(SdrSettingField.Arduino,settings.copy(arduinoPresent = it)) }
                SdrCaption(if(settings.arduinoPresent) "PTT piloté par l’Arduino, avec confirmation de son état." else "Sans Arduino, le bouton PTT commande directement le mute du Pluto.")
            }
            SdrSection("Budget TS") {
                SdrValueRow(telemetry.transportBitrateBps?.let { "%.1f kbit/s".format(Locale.FRANCE,it/1000.0) } ?: "En attente de la valeur MQTT")
            }
            SdrSection("Source TS reçue") {
                SdrChoice("Tuner",receiveTsSource,ReceiveTsSource.entries,idle && rfIdle,{ it.label }) {
                    if(it != receiveTsSource) onReceiveTsSourceChange(it)
                }
                SdrCaption(when(receiveTsSource) {
                    ReceiveTsSource.LONGMYND -> "MiniTiouner avec Longmynd sur le Pluto. Démarrage par Init SDR et TS."
                    ReceiveTsSource.ZYNQRX -> "Décodage ZynqRx dans le téléphone à partir des IQ CS8 sur ${settings.brokerAddress}:30431."
                    ReceiveTsSource.ZYNQRX_EXTERNAL -> "ZynqRx sur le Pluto, sans MiniTiouner. Commandes et télémétrie MQTT zynqrx. Démarrage par Init SDR et TS."
                })
                SdrCaption(receiveStatus)
            }
            SdrSection("Offset LNB du tuner") {
                SdrDraftRow("Offset","%.3f".format(Locale.FRANCE,settings.lnbOffsetKHz/1000.0),idle,KeyboardType.Decimal,unit = "MHz",trailing = true) { draft(SdrSettingField.LnbOffset,it) }
                SdrCaption(statuses[SdrSettingField.LnbOffset] ?: "Offset LNB : ${"%.3f".format(Locale.FRANCE,settings.lnbOffsetKHz/1000.0)} MHz")
                SdrCaption("Corrige l’accord de Longmynd, notamment pour les faibles SR. La fréquence RF affichée reste inchangée.")
            }
            if(receiveTsSource == ReceiveTsSource.LONGMYND) SdrSection("Port LNB du MiniTiouner") {
                SdrChoice("Port LNB",settings.lnbPort,LongmyndLnbPort.entries,idle,{ it.name }) {
                    apply(SdrSettingField.LnbPort,settings.copy(lnbPort = it))
                }
                SdrCaption(statuses[SdrSettingField.LnbPort] ?: "Port ${settings.lnbPort.name} sélectionné • B par défaut")
            }
            SdrSection("Sortie TS du tuner") {
                SdrDraftRow("",settings.longmyndTsAddress,idle,KeyboardType.Decimal,applyOnlyWhenChanged = true) { draft(SdrSettingField.LongmyndAddress,it) }
                SdrCaption("Le tuner externe envoie le TS à cette adresse, port 1234. Zynq interne utilise uniquement la boucle locale du téléphone.")
                SdrCaption(statuses[SdrSettingField.LongmyndAddress] ?: receiveStatus)
            }
            if(settings.arduinoPresent) {
                SdrSection("Watchdog PTT") {
                    SdrDraftRow("Durée",settings.watchdogMinutes.toString(),idle && rfIdle,KeyboardType.Number,unit = "min") { draft(SdrSettingField.Watchdog,it) }
                    SdrCaption(statuses[SdrSettingField.Watchdog] ?: "Watchdog : ${settings.watchdogMinutes} min")
                    SdrCaption("L’Arduino coupe le PTT à l’expiration de cette durée. Valeur initiale : 15 min.")
                }
                SdrSection("Température PA") {
                    SdrDraftRow("Coupure PTT",settings.paTemperatureSetpoint.toString(),idle && rfIdle,KeyboardType.Number,unit = "°C") { draft(SdrSettingField.Temperature,it) }
                    SdrCaption(statuses[SdrSettingField.Temperature] ?: "Consigne PA : ${settings.paTemperatureSetpoint} °C")
                }
            }
            SdrSection("Initialisation") {
                Button(onClick = onInitialize,enabled = telemetry.connected && idle && rfIdle && fr.yvespetit.androiddatv.streaming.UdpEndpoint.parse(tsDestination) != null,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp).height(36.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = DatvBlue,contentColor = Color.White)) { Text("Init SDR et TS",fontSize = 14.sp,fontWeight = FontWeight.SemiBold) }
                SdrCaption(initializationStatus)
                SdrCaption("Source TS : $tsDestination")
                Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).alpha(if(telemetry.connected && idle && rfIdle) 1f else .4f)
                    .clickable(enabled = telemetry.connected && idle && rfIdle) { rebootConfirmation = true },verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    DatvIcon("power",DatvBlue,Modifier.size(23.dp))
                    Text("Redémarrer le SDR",color = DatvRed,fontSize = 15.sp)
                }
                if(rebootStatus.isNotBlank()) SdrCaption(rebootStatus)
            }
        }
    }
    if(rebootConfirmation) AlertDialog(onDismissRequest = { rebootConfirmation = false },title = { Text("Redémarrer le Pluto SDR ?") },
        confirmButton = { TextButton(onClick = {
            rebootConfirmation = false
            rebootStatus = "Redémarrage demandé • attente du Pluto…"
            onReboot { result -> result.onFailure { rebootStatus = "Erreur de redémarrage : ${it.message}" } }
        }) { Text("Redémarrer",color = DatvRed) } },dismissButton = { TextButton(onClick = { rebootConfirmation = false }) { Text("Annuler") } })
}

private val SdrDivider = Color(0xFF626267)
@Composable private fun SdrSection(title: String,content: @Composable ColumnScope.() -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
        Text(title,color = Color.White,fontSize = 14.sp,fontWeight = FontWeight.SemiBold,modifier = Modifier.padding(start = 10.dp))
        Column(Modifier.fillMaxWidth().background(Color(0xFF2C2C2E),RoundedCornerShape(16.dp)).padding(horizontal = 12.dp),content = content)
    }
}
@Composable private fun SdrCaption(text: String) {
    HorizontalDivider(color = SdrDivider,thickness = .5.dp)
    Text(text,color = Color(0xFFD0D0D4),fontSize = 11.sp,lineHeight = 15.sp,modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp))
}
@Composable private fun SdrValueRow(text: String) { Text(text,color = Color.White,fontSize = 15.sp,modifier = Modifier.padding(vertical = 14.dp)) }
@Composable private fun SdrDraftRow(label: String,value: String,enabled: Boolean,keyboard: KeyboardType,
    unit: String = "",trailing: Boolean = false,uppercase: Boolean = false,applyOnlyWhenChanged: Boolean = false,onApply: (String) -> Unit) {
    var draft by rememberSaveable(value) { mutableStateOf(value) }
    Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).alpha(if(enabled) 1f else .45f),verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        if(label.isNotBlank()) Text(label,color = Color.White,fontSize = 15.sp)
        if(trailing) Spacer(Modifier.weight(1f))
        BasicTextField(draft,{ draft = if(uppercase) it.uppercase(Locale.ROOT).take(32) else it.take(64) },
            modifier = if(trailing) Modifier.width(105.dp).padding(vertical = 12.dp) else if(unit.isNotBlank()) Modifier.width(65.dp).padding(vertical = 12.dp) else Modifier.weight(1f).padding(vertical = 12.dp),
            enabled = enabled,singleLine = true,cursorBrush = SolidColor(DatvBlue),
            textStyle = TextStyle(color = Color.White,fontSize = 15.sp,textAlign = if(trailing || unit.isNotBlank()) TextAlign.End else TextAlign.Start),
            keyboardOptions = KeyboardOptions(capitalization = if(uppercase) KeyboardCapitalization.Characters else KeyboardCapitalization.None,autoCorrectEnabled = false,keyboardType = keyboard,imeAction = ImeAction.Done),
            keyboardActions = androidx.compose.foundation.text.KeyboardActions(onDone = { if(enabled) onApply(draft) }))
        if(unit.isNotBlank()) { Text(unit,color = Color.White,fontSize = 15.sp); if(!trailing) Spacer(Modifier.weight(1f)) }
        TextButton(onClick = { onApply(draft) },enabled = enabled && (!applyOnlyWhenChanged || draft != value),contentPadding = PaddingValues(horizontal = 0.dp)) {
            Text("Appliquer",color = if(enabled && (!applyOnlyWhenChanged || draft != value)) DatvBlue else Color.Gray,fontSize = 13.sp)
        }
    }
}
@Composable private fun <T> SdrChoice(label: String,value: T,options: List<T>,enabled: Boolean,display: (T) -> String,onChange: (T) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().height(44.dp).alpha(if(enabled) 1f else .45f).clickable(enabled = enabled) { expanded = true },verticalAlignment = Alignment.CenterVertically) {
        Text(label,color = Color.White,fontSize = 15.sp,modifier = Modifier.weight(1f))
        Box {
            Row(verticalAlignment = Alignment.CenterVertically,horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(display(value),color = Color.White,fontSize = 15.sp)
                DatvIcon("chevrons",Color.White,Modifier.size(10.dp,15.dp))
            }
            DropdownMenu(expanded = expanded,onDismissRequest = { expanded = false }) {
                options.forEach { option -> DropdownMenuItem(text = { Text(display(option),color = if(option == value) DatvBlue else Color.White) },onClick = { expanded = false; onChange(option) }) }
            }
        }
    }
    HorizontalDivider(color = SdrDivider,thickness = .5.dp)
}
@Composable private fun SdrToggle(label: String,value: Boolean,enabled: Boolean,onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().height(44.dp).alpha(if(enabled) 1f else .45f),verticalAlignment = Alignment.CenterVertically) {
        Text(label,color = Color.White,fontSize = 15.sp,modifier = Modifier.weight(1f))
        Box(Modifier.size(42.dp,26.dp).background(if(value) DatvGreen else Color(0xFF626267),RoundedCornerShape(13.dp))
            .clickable(enabled = enabled) { onChange(!value) }.padding(2.dp),contentAlignment = if(value) Alignment.CenterEnd else Alignment.CenterStart) {
            Box(Modifier.size(22.dp).background(Color.White,RoundedCornerShape(11.dp)))
        }
    }
}
