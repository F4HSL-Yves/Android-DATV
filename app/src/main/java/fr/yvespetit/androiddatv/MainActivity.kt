package fr.yvespetit.androiddatv

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts

class MainActivity : ComponentActivity() {
    // Android 17 blocks every local network socket (MQTT to the SDR, iiod, UDP TS) for apps targeting
    // API 37 until ACCESS_LOCAL_NETWORK is granted. The MQTT loop retries every 3 s, so it connects
    // on its own once the user allows it.
    private val localNetworkPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (!granted) {
                Toast.makeText(
                    this,
                    "Autorisation « Appareils à proximité / Réseau local » refusée : la connexion au SDR (MQTT) est impossible.",
                    Toast.LENGTH_LONG,
                ).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= LOCAL_NETWORK_SDK &&
            checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) != PackageManager.PERMISSION_GRANTED
        ) {
            localNetworkPermission.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
        }
        setContent {
            AndroidDatvApp(
                runCodecProbeInitially = intent.getBooleanExtra(RUN_CODEC_PROBE_EXTRA, false)
            )
        }
    }

    companion object {
        const val RUN_CODEC_PROBE_EXTRA = "run_codec_probe"
        private const val LOCAL_NETWORK_SDK = 37
    }
}
