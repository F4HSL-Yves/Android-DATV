package fr.yvespetit.androiddatv

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/** User-authored iOS previewHelpSheet; only the device name is adapted to Android. */
@Composable internal fun PreviewHelpDialog(onClose: () -> Unit) {
    AlertDialog(onDismissRequest = onClose, title = { Text("Aide") },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text("Cette application permet de piloter un PlutoSDR exécutant le firmware F5OEO, dans ses versions antérieures à Tezuka pour le moment. Elle permet d’émettre et de recevoir en DATV sans utiliser de PC, soit sur le réseau Wi-Fi local, soit à distance via une connexion cellulaire, en utilisant un VPN pour accéder au réseau local.")
            Text("L'application nécessite pour la réception un minitiouner relié en USB au Pluto, elle utilise longmynd. Le Pluto devra être relié en réseau local avec un hub USB comportant une prise RJ45.")
            Text("L’application communique avec le PlutoSDR au moyen de commandes MQTT.")
            Text("Pour piloter le PTT de l’amplificateur de puissance, un contrôleur Arduino capable de comprendre les commandes MQTT envoyées par le Pluto peut être utilisé. Je dispose du programme Arduino adéquat si nécessaire. Celui-ci intègre également un watchdog et une surveillance de la température. Sans Arduino, le bouton PTT commande uniquement le mute du Pluto.")
            Text("L’application génère directement sur le téléphone Android le flux de transport MPEG (TS), en fonctionnant un peu comme une version compacte d’OBS. Elle réalise l’encodage vidéo en HEVC et permet de régler de nombreux paramètres vidéo et audio, notamment la résolution, le débit vidéo, le débit audio, etc. Le flux TS ainsi généré est ensuite envoyé directement au PlutoSDR.")
            Text("Plusieurs sources vidéo peuvent être sélectionnées, notamment la caméra du téléphone Android, des fichiers vidéo, des images fixes et d’autres sources.")
            Text("L’application est organisée autour de quatre écrans principaux :")
            HelpSection("Aperçu", "Affiche exactement ce qui sera transmis.")
            HelpSection("BATC + RF", "Affiche le spectre BATC et permet d’accéder au chat BATC. Il est également possible de sélectionner directement un signal à recevoir en appuyant dessus dans le spectre. En réception, l’application fonctionne comme un MiniTioune compact, avec un analyseur de flux de transport intégré.")
            HelpSection("SDR", "Permet de configurer les paramètres SDR d’émission et de réception.")
            HelpSection("TS", "Permet de configurer les paramètres d’encodage vidéo et audio, notamment la résolution, le débit vidéo, le débit audio ainsi que les autres paramètres du flux de transport.")
            Text("Le résultat est une station DATV portable complète permettant à la fois l’émission et la réception, entièrement pilotée depuis un téléphone Android, sans nécessiter de PC. Si l'on souhaite faire du remote complet (en dehors de son réseau local) il est nécessaire de disposer d'une connexion cellulaire sur le téléphone et d'un moyen d'accès au réseau local (VPN comme Tailscale par exemple).")
        } }, confirmButton = { TextButton(onClick = onClose) { Text("Fermer") } })
}

@Composable private fun HelpSection(title: String, description: String) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title,fontWeight = FontWeight.Bold)
        Text(description)
    }
}
