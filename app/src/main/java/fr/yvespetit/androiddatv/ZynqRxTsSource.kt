package fr.yvespetit.androiddatv

import android.os.Handler
import android.os.Looper
import android.util.Log
import fr.yvespetit.dvbs2rx.iio.IiodBusyException
import fr.yvespetit.dvbs2rx.iio.IiodProtocol
import fr.yvespetit.dvbs2rx.iio.IqSampleFormat
import fr.yvespetit.dvbs2rx.iio.PlutoDdc
import fr.yvespetit.dvbs2rx.iio.RxEngine
import fr.yvespetit.dvbs2rx.iio.RxSettings
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/** Bridges the existing native receiver to the app's UDP MPEG-TS decoder. */
internal class ZynqRxTsSource(
    private val onStatus: (String) -> Unit,
    private val onMer: (Float?, String?) -> Unit,
    /** True once the FPGA DDC runs at the clock shared with TX: no RX suspension for TX. */
    private val onFullDuplex: (Boolean) -> Unit = {},
    /** Blocking: stops the Pluto zynqrx and Longmynd, true once zynqrx reports "stop". */
    private val releasePlutoReceivers: () -> Boolean = { true },
) {
    private val main = Handler(Looper.getMainLooper())
    private var active: AtomicBoolean? = null
    private var worker: Thread? = null

    /** While TX runs, a failed DDC setup must not fall back to rewriting the shared sample rate. */
    @Volatile var transmitting = false

    @Synchronized
    /** [txClockHz]: AD9361 clock the running TX imposes (32 × SR TX), null when not transmitting. */
    /** [lnbOffsetKHz]: the "Offset LNB" setting, the same LO as Longmynd and the external Zynq. */
    fun start(host: String, frequencyKHz: Int, symbolRateKSymbols: Int, lnbOffsetKHz: Int, txClockHz: Long? = null) {
        active?.set(false)
        val preceding = worker
        val token = AtomicBoolean(true)
        active = token
        main.post { if (token.get()) onMer(null, null) }
        val intermediateFrequencyHz = zynqIntermediateFrequencyHz(frequencyKHz, lnbOffsetKHz)
        if (intermediateFrequencyHz <= 0L) {
            report(token, "Fréquence IF ZynqRx invalide")
            return
        }
        report(token, "ZynqRx : connexion à $host, IF ${intermediateFrequencyHz / 1_000_000.0} MHz…")
        worker = Thread({
            try {
                // IIOD permits only one RX buffer at a time. Wait for the old
                // session to release it before opening the next tune.
                // Even when cancelled, a worker ends only after its predecessor: with rapid
                // retunes (1 kHz stepper) the chain A→B→C otherwise let C open while A held it.
                joinIgnoringInterrupts(preceding, PRECEDING_JOIN_MS)
                if (!token.get()) return@Thread
                // Debounce: consecutive stepper presses restart RX only once.
                Thread.sleep(RETUNE_DEBOUNCE_MS)
                if (!token.get()) return@Thread
                // The Pluto zynqrx holds the RX buffer while it runs: OPEN would fail with EBUSY.
                var plutoZynqrxStopped = releasePlutoReceivers()
                if (!token.get()) return@Thread
                var lastReportNs = 0L
                // IIOD lost (Pluto reboot, Wi-Fi drop) without MQTT noticing: retry while this tune is active.
                var lostAttempts = 0
                while (true) {
                    var streamed = false
                    try {
                        for (attempt in 0..BUSY_RETRIES) {
                            try {
                                IiodProtocol().streamSpectrum(
                                    host = host,
                                    // Only the rf bandwidth and CS8 format: the clock comes from the DDC, never 2,2 MS/s without it.
                                    settings = RxSettings(intermediateFrequencyHz, FALLBACK_SAMPLE_RATE_HZ, FALLBACK_SAMPLE_RATE_HZ,
                                        sampleFormat = IqSampleFormat.TEZUKA_CS8),
                                    engine = RxEngine.ZYNQRX,
                                    nativeSymbolRateHz = symbolRateKSymbols * 1_000.0,
                                    // Automatic: a 0.20 filter on a 0.35 signal adds ISI that QPSK tolerates, 8PSK does not.
                                    nativeRollOff = DEFAULT_ROLL_OFF,
                                    udpHost = "127.0.0.1",
                                    udpPort = 1234,
                                    fpgaDdc = true,
                                    fpgaDdcFallback = !transmitting,
                                    fpgaDdcExpectedInputHz = txClockHz,
                                    onFpgaDdc = { setup, message ->
                                        Log.i(TAG, message)
                                        report(token, "ZynqRx : $message")
                                        // Full duplex whenever the DDC fits the TX clock (D >= 2); otherwise TX suspends RX.
                                        val fullDuplex = setup != null
                                        if (setup != null && txClockHz != null) {
                                            val ok = PlutoDdc.clockMatches(setup.inputRateHz, txClockHz)
                                            Log.println(if (ok) Log.INFO else Log.WARN, TAG,
                                                "Horloge Pluto ${setup.inputRateHz} S/s pendant la TX · attendu 32×SR TX = $txClockHz S/s" +
                                                    if (ok) " · OK" else " · DIFFÉRENT")
                                        }
                                        main.post { if (token.get()) onFullDuplex(fullDuplex) }
                                    },
                                    shouldContinue = token::get,
                                    onFrame = { frame ->
                                        streamed = true
                                        val now = System.nanoTime()
                                        if (now - lastReportNs >= 1_000_000_000L) {
                                            lastReportNs = now
                                            val threshold = if (frame.nativeMerDb != null)
                                                zynqMerThreshold(frame.nativeSummary) else null
                                            val mer = frame.nativeMerDb?.let {
                                                " · MER %.1f/%s dB".format(Locale.FRANCE, it, threshold ?: "—")
                                            } ?: ""
                                            val label = zynqStreamLabel(frame.fpgaDecimation, frame.sampleRateHz)
                                            val status = if (frame.verifiedTsPackets > 0)
                                                "$label : ${frame.verifiedTsPackets} paquets TS · ${frame.udpSentPackets} envoyés en interne$mer"
                                            else "$label : recherche ${symbolRateKSymbols} kS/s · ${"%.2f".format(frame.megaSamplesPerSecond)} MS/s"
                                            report(token, status)
                                        Log.i(TAG, String.format(Locale.US,
                                            "%s · MER %s · trames vues=%d mauvaises=%d perdues=%d · TS=%d CC=%d TEI=%d · " +
                                                "paquets perdus natif=%d udp=%d · lecture %.1f ms décodage %.1f ms · %.3f MS/s · " +
                                                "modcod=%d roll-off=%.2f (%s) porteuse %+.1f kHz · relances recherche=%d · " +
                                                "BCH KO=%d CRC=%d LDPC it=%.1f BER=%.2e verrous=%s",
                                            label, frame.nativeMerDb?.let { "%.1f".format(Locale.US, it) } ?: "—",
                                            frame.nativeFramesSeen, frame.nativeFramesBad, frame.nativeFramesDropped,
                                            frame.verifiedTsPackets, frame.tsContinuityErrors, frame.tsTransportErrors,
                                            frame.nativeDroppedPackets, frame.udpDroppedPackets,
                                            frame.nativeReadMsPerBlock, frame.nativeFeedMsPerBlock,
                                            frame.megaSamplesPerSecond, frame.nativeModcod, frame.nativeRollOff,
                                            when (frame.nativeRollOffSource) { 2 -> "signalé"; 1 -> "mesuré"; else -> "supposé" },
                                            frame.nativeCarrierOffsetHz / 1_000.0, frame.nativeSearchRestarts,
                                            frame.nativeBchBad, frame.nativeCrcErrors, frame.nativeLdpcIterationsAvg,
                                            frame.nativePreFecBer, zynqLockLabel(frame.nativeLockFlags)))
                                            main.post { if (token.get()) onMer(frame.nativeMerDb, threshold) }
                                        }
                                    },
                                )
                                break
                            } catch (busy: IiodBusyException) {
                                Log.w(TAG, "OPEN refusé, EBUSY (essai ${attempt + 1}) · zynqrx du Pluto arrêté=$plutoZynqrxStopped", busy)
                                val status = busyStatus(plutoZynqrxStopped)
                                if (attempt == BUSY_RETRIES || !token.get()) throw IiodBusyException(status)
                                report(token, "ZynqRx : $status · nouvel arrêt…")
                                plutoZynqrxStopped = releasePlutoReceivers()
                                Thread.sleep(BUSY_RETRY_DELAY_MS)
                                if (!token.get()) return@Thread
                            }
                        }
                        break
                    } catch (lost: java.io.IOException) {
                        // A stream that delivered IQ before failing gets a fresh set of attempts.
                        if (streamed) lostAttempts = 0
                        if (!shouldRetryLostStream(lost, lostAttempts, token.get())) throw lost
                        lostAttempts++
                        Log.w(TAG, "Flux IIOD perdu, nouvel essai $lostAttempts/$LOST_STREAM_RETRIES", lost)
                        report(token, "ZynqRx : ${lost.message ?: "flux IIOD perdu"} · nouvel essai $lostAttempts/$LOST_STREAM_RETRIES…")
                        Thread.sleep(LOST_STREAM_RETRY_DELAY_MS)
                        if (!token.get()) return@Thread
                    }
                }
                report(token, "ZynqRx : flux IQ terminé")
            } catch (error: Exception) {
                Log.w(TAG, "ZynqRx interrompu", error)
                report(token, "ZynqRx : ${error.message ?: error.javaClass.simpleName}")
            }
        }, "ZynqRx-TS").apply { isDaemon = true; start() }
    }

    @Synchronized
    fun stop() {
        active?.set(false)
        active = null
        worker?.interrupt()
        main.post { onMer(null, null) }
    }

    /** Do not start TX until IIOD has released the RX buffer and clock. */
    fun stopAndThen(onStopped: (Boolean) -> Unit) {
        val previous = synchronized(this) {
            active?.set(false)
            active = null
            worker?.also { it.interrupt() }
        }
        main.post { onMer(null, null) }
        if (previous == null || !previous.isAlive) {
            main.post { onStopped(true) }
            return
        }
        Thread({
            try {
                previous.join(7_000)
                val stopped = !previous.isAlive
                main.post {
                    if (!stopped) onStatus("Arrêt RX incomplet · émission non lancée")
                    onStopped(stopped)
                }
            } catch (_: InterruptedException) {
                main.post { onStopped(false) }
            }
        }, "ZynqRx-stop-before-TX").apply { isDaemon = true; start() }
    }

    /** stop() interrupts a worker waiting here: keep waiting so the IIOD buffer is released in order. */
    private fun joinIgnoringInterrupts(thread: Thread?, timeoutMs: Long) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (thread?.isAlive == true) {
            val remainingMs = (deadline - System.nanoTime()) / 1_000_000L
            if (remainingMs <= 0) return
            try { thread.join(remainingMs) } catch (_: InterruptedException) { }
        }
    }

    private fun report(token: AtomicBoolean, status: String) {
        main.post { if (token.get()) onStatus(status) }
    }

    private companion object {
        const val TAG = "ZynqRx"
        const val FALLBACK_SAMPLE_RATE_HZ = 2_200_000L
        const val PRECEDING_JOIN_MS = 10_000L
        const val RETUNE_DEBOUNCE_MS = 400L
        // Roll-off signalled by the Pluto F5OEO TX and the beacon; adapted if the stream signals another.
        const val DEFAULT_ROLL_OFF = 0.20
        const val BUSY_RETRIES = 1
        const val BUSY_RETRY_DELAY_MS = 1_000L
        const val LOST_STREAM_RETRY_DELAY_MS = 2_500L
    }
}

internal const val LOST_STREAM_RETRIES = 4

/** A lost IIOD stream is retried while the tune is active; EBUSY keeps its own retry with the Pluto zynqrx stop. */
internal fun shouldRetryLostStream(error: Exception, attemptsSoFar: Int, active: Boolean): Boolean =
    active && error is java.io.IOException && error !is IiodBusyException && attemptsSoFar < LOST_STREAM_RETRIES

/** RX IF from the user's LNB offset (was a fixed 9 750 000 kHz, 50 kHz away from the 9 749 950 kHz setting). */
internal fun zynqIntermediateFrequencyHz(frequencyKHz: Int, lnbOffsetKHz: Int): Long =
    (frequencyKHz - lnbOffsetKHz) * 1_000L

/** EBUSY on OPEN: the Pluto zynqrx if it did not report "stop", otherwise another IIOD client (stale session). */
internal fun busyStatus(plutoZynqrxStopped: Boolean): String =
    if (plutoZynqrxStopped) "Buffer RX iiod déjà ouvert par une autre session (zynqrx du Pluto arrêté)"
    else "RX occupée par zynqrx du Pluto"

/** Status prefix with the FPGA decimation D and output rate Fout when the DDC is active. */
internal fun zynqStreamLabel(fpgaDecimation: Int?, sampleRateHz: Long): String =
    if (fpgaDecimation == null) "ZynqRx CS8"
    else "ZynqRx DDC D=%d · %.1f kS/s".format(Locale.FRANCE, fpgaDecimation, sampleRateHz / 1_000.0)

/**
 * Zynq interne tolerates longer TS gaps before restarting the decoders; other tuners keep 0.75 s.
 * At a low symbol rate the demodulator hands out the TS one BBFRAME at a time: a normal QPSK frame
 * (about 33 300 symbols with pilots) lasts 0.5 s at 66 kS, so bursts come 0.5 s apart or more. The gap
 * is then at least four frame durations, otherwise every burst looks like a new stream and the PAT/PMT
 * and video state are thrown away before a key frame arrives.
 */
internal fun tsRestartGapNanos(source: ReceiveTsSource, symbolRateKSymbols: Int = 0): Long {
    val base = if (source == ReceiveTsSource.ZYNQRX) fr.yvespetit.androiddatv.streaming.LongmyndTsReceiver.ZYNQ_INTERNAL_RESTART_GAP_NANOS
        else fr.yvespetit.androiddatv.streaming.LongmyndTsReceiver.STREAM_RESTART_GAP_NANOS
    if (symbolRateKSymbols <= 0) return base
    val fourFrames = 4L * NORMAL_QPSK_FRAME_SYMBOLS * 1_000_000L / symbolRateKSymbols
    return maxOf(base, fourFrames)
}

/** Symbols of a normal QPSK PLFRAME with pilots (header 90 + 360 slots of 90 + 22 pilot blocks of 36). */
private const val NORMAL_QPSK_FRAME_SYMBOLS = 33_282L

/** Lock flags from the bridge: P phase (carrier), T PL frames, F FEC, + pilots; '-' when missing. */
internal fun zynqLockLabel(flags: Int): String =
    (if (flags and 1 != 0) "P" else "-") + (if (flags and 2 != 0) "T" else "-") +
        (if (flags and 4 != 0) "F" else "-") + if (flags and 8 != 0) "+pilotes" else ""
