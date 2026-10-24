package fr.yvespetit.androiddatv

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            AndroidDatvApp(
                runCodecProbeInitially = intent.getBooleanExtra(RUN_CODEC_PROBE_EXTRA, false)
            )
        }
    }

    companion object {
        const val RUN_CODEC_PROBE_EXTRA = "run_codec_probe"
    }
}
