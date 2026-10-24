package fr.yvespetit.androiddatv

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** UI commands for the single camera/TS session, kept alive across tabs. */
internal class CameraStreamControls {
    var running by mutableStateOf(false)
    var canStartNetwork by mutableStateOf(false)
    var microphoneMuted by mutableStateOf(false)
    var microphoneAvailable by mutableStateOf(false)
    var previewMuted by mutableStateOf(true)
    var status by mutableStateOf("")
    var timingStatus by mutableStateOf("")
    var toggleNetwork: () -> Unit = {}
    var beforeTransmission: ((Boolean) -> Unit) -> Unit = { done -> done(true) }
    var beforeReceiverChange: ((Boolean) -> Unit) -> Unit = { done -> done(true) }
    var toggleMicrophone: () -> Unit = {}
    var togglePreviewMute: () -> Unit = {}
}
