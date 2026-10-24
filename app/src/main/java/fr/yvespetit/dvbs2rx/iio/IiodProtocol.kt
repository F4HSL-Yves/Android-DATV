package fr.yvespetit.dvbs2rx.iio

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import javax.xml.parsers.SAXParserFactory
import kotlin.math.abs
import kotlin.math.sqrt
import org.xml.sax.Attributes
import org.xml.sax.helpers.DefaultHandler

/** Client minimal du protocole texte IIOD v0.x utilisé par le PlutoSDR. */
class IiodProtocol(
    private val connectTimeoutMs: Int = 3_000,
    private val readTimeoutMs: Int = 5_000,
) {
    fun inspect(host: String, port: Int = DEFAULT_PORT): IioContext {
        validateEndpoint(host, port)
        return connect(host, port).use { it.readContext() }
    }

    /**
     * Configure l'AD9361 puis mesure le transport IQ sur une connexion IIOD
     * dédiée, comme le fait le backend réseau de libiio 0.x.
     */
    fun benchmarkRx(
        host: String,
        port: Int = DEFAULT_PORT,
        settings: RxSettings,
        durationMs: Long = 3_000,
    ): IqBenchmark {
        validateEndpoint(host, port)
        require(settings.frequencyHz > 0) { "La fréquence doit être positive." }
        require(settings.sampleRateHz >= MIN_SAMPLE_RATE_HZ) {
            "Le taux d’échantillonnage doit être d’au moins 2100 kS/s sans filtre FIR."
        }
        require(settings.bandwidthHz > 0) { "La bande passante doit être positive." }
        require(durationMs in 100..60_000) { "Durée de mesure invalide." }

        val (context, actualSampleRateHz) = connect(host, port).use { control ->
            val current = control.readContext()
            val phy = current.devices.firstOrNull { it.name == PHY_NAME }
                ?: throw IOException("Périphérique " + PHY_NAME + " introuvable.")
            val rx = phy.channels.firstOrNull { it.id == "voltage0" && !it.output }
                ?: throw IOException("Canal RX voltage0 introuvable.")
            val lo = phy.channels.firstOrNull { it.id == "altvoltage0" && it.output }
                ?: throw IOException("Oscillateur RX altvoltage0 introuvable.")

            control.writeChannelAttribute(phy, rx, "rf_bandwidth", settings.bandwidthHz.toString())
            control.writeChannelAttribute(phy, rx, "sampling_frequency", settings.sampleRateHz.toString())
            control.writeChannelAttribute(phy, rx, "gain_control_mode", settings.gainMode)
            if (settings.gainMode == "manual") {
                control.writeChannelAttribute(phy, rx, "hardwaregain", settings.gainDb.toString())
            }
            control.writeChannelAttribute(phy, lo, "frequency", settings.frequencyHz.toString())
            val appliedSampleRate = control.readChannelAttribute(
                phy,
                rx,
                "sampling_frequency",
            ).trim().toLongOrNull() ?: settings.sampleRateHz
            current to appliedSampleRate
        }

        val adc = context.devices.firstOrNull { it.name == RX_DEVICE_NAME }
            ?: throw IOException("Périphérique " + RX_DEVICE_NAME + " introuvable.")
        val availableIqChannels = listOf("voltage0", "voltage1").map { id ->
            adc.channels.firstOrNull { it.id == id && !it.output && it.scanIndex != null }
                ?: throw IOException("Canal IQ " + id + " introuvable.")
        }
        val iqChannels = if (settings.sampleFormat == IqSampleFormat.TEZUKA_CS8) {
            listOf(availableIqChannels.first())
        } else {
            availableIqChannels
        }
        val storageBytes = iqChannels.sumOf { channel ->
            val bits = channel.storageBits
                ?: throw IOException("Format d’échantillon absent pour " + channel.id + ".")
            if (bits % 8 != 0) throw IOException("Format IQ non aligné sur un octet.")
            bits / 8
        }
        if (storageBytes <= 0) throw IOException("Taille d’échantillon IQ invalide.")

        val mask = channelMask(adc.channels.size, iqChannels.map(IioChannel::deviceIndex))
        val bufferSamples = bufferSamples(actualSampleRateHz)
        val blockBytes = bufferSamples * storageBytes
        var bytesReceived = 0L
        var magnitudeSquared = 0.0
        var measuredPairs = 0L
        var peak = 0
        var startedNs = 0L
        var finishedNs = 0L
        val block = ByteArray(blockBytes)

        connect(host, port).use { stream ->
            stream.openBuffer(adc.id, bufferSamples, mask)
            try {
                // Ne compte pas le remplissage initial du tampon dans le débit soutenu.
                if (stream.readBufferInto(adc.id, block, mask.length / 8) == 0) {
                    throw IOException("Aucun échantillon IQ reçu.")
                }
                startedNs = System.nanoTime()
                val deadlineNs = startedNs + durationMs * 1_000_000
                while (System.nanoTime() < deadlineNs) {
                    val bytesRead = stream.readBufferInto(adc.id, block, mask.length / 8)
                    if (bytesRead == 0) break
                    bytesReceived += bytesRead
                    if (settings.sampleFormat == IqSampleFormat.TEZUKA_CS8) {
                        var index = 0
                        while (index + 1 < bytesRead) {
                            val i = block[index].toInt()
                            val q = block[index + 1].toInt()
                            magnitudeSquared += i.toDouble() * i + q.toDouble() * q
                            peak = maxOf(peak, abs(i), abs(q))
                            measuredPairs++
                            index += STATISTICS_STRIDE_BYTES_CS8
                        }
                    } else if (storageBytes == 4 && iqChannels.all { it.storageBits == 16 }) {
                        val order = if (iqChannels.all(IioChannel::littleEndian)) {
                            ByteOrder.LITTLE_ENDIAN
                        } else {
                            ByteOrder.BIG_ENDIAN
                        }
                        val samples = ByteBuffer.wrap(block, 0, bytesRead).order(order).asShortBuffer()
                        while (samples.remaining() >= 2) {
                            val i = samples.get().toInt()
                            val q = samples.get().toInt()
                            magnitudeSquared += i.toDouble() * i + q.toDouble() * q
                            peak = maxOf(peak, abs(i), abs(q))
                            measuredPairs++
                            val skip = minOf(STATISTICS_STRIDE_SHORTS, samples.remaining())
                            samples.position(samples.position() + skip)
                        }
                    }
                }
                finishedNs = System.nanoTime()
            } finally {
                stream.closeBuffer(adc.id)
            }
        }

        val elapsedSeconds = (finishedNs - startedNs) / 1_000_000_000.0
        val complexSamples = bytesReceived / storageBytes
        val rms = if (measuredPairs == 0L) 0.0 else sqrt(magnitudeSquared / measuredPairs)
        val fullScale = if (settings.sampleFormat == IqSampleFormat.TEZUKA_CS8) 128.0 else 2048.0
        val peakScale = if (settings.sampleFormat == IqSampleFormat.TEZUKA_CS8) 127.0 else 2047.0
        return IqBenchmark(
            sampleFormat = settings.sampleFormat,
            configuredSampleRateHz = actualSampleRateHz,
            elapsedSeconds = elapsedSeconds,
            bytesReceived = bytesReceived,
            complexSamples = complexSamples,
            megabytesPerSecond = bytesReceived / elapsedSeconds / 1_000_000.0,
            megaSamplesPerSecond = complexSamples / elapsedSeconds / 1_000_000.0,
            rmsPercent = rms / fullScale * 100.0,
            peakPercent = peak / peakScale * 100.0,
        )
    }

    fun streamSpectrum(
        host: String,
        port: Int = DEFAULT_PORT,
        settings: RxSettings,
        engine: RxEngine = RxEngine.EXPERIMENTAL,
        nativeSymbolRateHz: Double = 1_500_000.0,
        /** 0 = automatic in zynqrx (0,35 assumed when the carrier and SR are given). */
        nativeRollOff: Double = 0.20,
        udpHost: String? = null,
        udpPort: Int = 1234,
        fpgaDdc: Boolean = false,
        fpgaDdcFallback: Boolean = true,
        /** Horloge TX attendue (32 × SR TX) : on attend qu'elle soit appliquée avant de lire Fin. */
        fpgaDdcExpectedInputHz: Long? = null,
        onFpgaDdc: (FpgaDdcSetup?, String) -> Unit = { _, _ -> },
        shouldContinue: () -> Boolean,
        onFrame: (SpectrumFrame) -> Unit,
    ) {
        validateEndpoint(host, port)
        require(settings.sampleRateHz >= MIN_SAMPLE_RATE_HZ) {
            "Le taux d’échantillonnage doit être d’au moins 2100 kS/s sans filtre FIR."
        }
        require(!fpgaDdc || engine == RxEngine.ZYNQRX) { "Le DDC FPGA est réservé à zynqrx." }

        var ddc: FpgaDdcSetup? = null
        val (context, actualSampleRateHz) = connect(host, port).use { control ->
            val current = control.readContext()
            val phy = current.devices.firstOrNull { it.name == PHY_NAME }
                ?: throw IOException("Périphérique " + PHY_NAME + " introuvable.")
            val rx = phy.channels.firstOrNull { it.id == "voltage0" && !it.output }
                ?: throw IOException("Canal RX voltage0 introuvable.")
            val lo = phy.channels.firstOrNull { it.id == "altvoltage0" && it.output }
                ?: throw IOException("Oscillateur RX altvoltage0 introuvable.")
            control.writeChannelAttribute(phy, rx, "rf_bandwidth", settings.bandwidthHz.toString())
            if (fpgaDdc) {
                val adcDevice = current.devices.firstOrNull { it.name == RX_DEVICE_NAME }
                    ?: throw IOException("Périphérique " + RX_DEVICE_NAME + " introuvable.")
                fun failure(error: IOException): String {
                    // Jamais d'IQ décimés sans DDC configuré : l'aiguillage DDC→DMA est retiré.
                    val cleared = runCatching { control.setDdcRoute(adcDevice, false) }.isSuccess
                    return "DDC FPGA indisponible (" + (error.message ?: error.javaClass.simpleName) + ")" +
                        if (cleared) "" else " · aiguillage DDC non vérifié"
                }
                ddc = try {
                    control.setUpFpgaDdc(host, phy, rx, adcDevice, nativeSymbolRateHz, fpgaDdcExpectedInputHz)
                } catch (error: IOException) {
                    val reason = failure(error)
                    if (!fpgaDdcFallback) {
                        onFpgaDdc(null, "$reason · repli refusé pendant l’émission")
                        throw IOException("$reason · repli refusé pendant l’émission", error)
                    }
                    // Sur Tezuka, l'ancien repli 2,2 MS/s sans DDC ne rendait que des zéros : hors émission,
                    // l'horloge est portée à une valeur qui donne D ≥ 2, puis le DDC est reconfiguré.
                    val retryClockHz = PlutoDdc.ddcRetryClockHz(nativeSymbolRateHz)
                    onFpgaDdc(null, String.format(Locale.FRANCE, "%s · horloge portée à %.3f MS/s, nouvel essai",
                        reason, retryClockHz / 1e6))
                    try {
                        control.writeChannelAttribute(phy, rx, "sampling_frequency", retryClockHz.toString())
                        control.setUpFpgaDdc(host, phy, rx, adcDevice, nativeSymbolRateHz, retryClockHz)
                    } catch (retryError: IOException) {
                        val retryReason = failure(retryError)
                        onFpgaDdc(null, retryReason)
                        throw IOException(retryReason, retryError)
                    }
                }
            }
            if (ddc == null) {
                control.writeChannelAttribute(phy, rx, "sampling_frequency", settings.sampleRateHz.toString())
            }
            control.writeChannelAttribute(phy, rx, "gain_control_mode", settings.gainMode)
            if (settings.gainMode == "manual") {
                control.writeChannelAttribute(phy, rx, "hardwaregain", settings.gainDb.toString())
            }
            control.writeChannelAttribute(phy, lo, "frequency", settings.frequencyHz.toString())
            val appliedSampleRate = ddc?.let { Math.round(it.outputRateHz) } ?: control.readChannelAttribute(
                phy,
                rx,
                "sampling_frequency",
            ).trim().toLongOrNull() ?: settings.sampleRateHz
            current to appliedSampleRate
        }
        val fpga = ddc
        fpga?.let {
            onFpgaDdc(it, String.format(Locale.FRANCE, "DDC FPGA actif : D=%d · Fin %.3f MS/s → Fout %.1f kS/s",
                it.decimation, it.inputRateHz / 1e6, it.outputRateHz / 1e3))
        }
        val sampleFormat = fpga?.let { PlutoDdc.sampleFormat(it.outputRateHz, settings.sampleFormat) }
            ?: settings.sampleFormat

        val adc = context.devices.firstOrNull { it.name == RX_DEVICE_NAME }
            ?: throw IOException("Périphérique " + RX_DEVICE_NAME + " introuvable.")
        val availableIqChannels = listOf("voltage0", "voltage1").map { id ->
            adc.channels.firstOrNull { it.id == id && !it.output && it.scanIndex != null }
                ?: throw IOException("Canal IQ " + id + " introuvable.")
        }
        val iqChannels = if (sampleFormat == IqSampleFormat.TEZUKA_CS8) {
            listOf(availableIqChannels.first())
        } else {
            availableIqChannels
        }
        if (iqChannels.any { it.storageBits != 16 }) {
            throw IOException("Le spectre attend des échantillons I/Q sur 16 bits.")
        }
        val mask = channelMask(adc.channels.size, iqChannels.map(IioChannel::deviceIndex))
        val bytesPerSample = sampleFormat.bytesPerComplexSample
        val bufferSamples = fpga?.let { PlutoDdc.bufferSamples(it.outputRateHz) }
            ?: bufferSamples(actualSampleRateHz)
        val blockBytes = bufferSamples * bytesPerSample
        if (engine == RxEngine.ZYNQRX) {
            try {
                streamSpectrumNative(
                    host, port, settings.copy(sampleFormat = sampleFormat), actualSampleRateHz,
                    fpga?.outputRateHz ?: actualSampleRateHz.toDouble(), fpga?.decimation,
                    adc, mask, bytesPerSample, blockBytes, iqChannels.all(IioChannel::littleEndian),
                    nativeSymbolRateHz, nativeRollOff, udpHost, udpPort, shouldContinue, onFrame,
                )
            } finally {
                // Arrêt du mode ou nouvel accord : le Pluto retrouve son flux RX non décimé.
                if (fpga != null) runCatching { connect(host, port).use { it.releaseDdcRoute(adc, fpga.routeSession) } }
            }
            return
        }
        var totalBytes = 0L
        var startedNs = 0L
        val tracker = SpectrumTracker()
        val block = ByteArray(blockBytes)
        var constellationFrame: ConstellationFrame? = null
        var missingSignalFrames = 0
        var lastFullAnalysisMs: Double? = null
        var lastFullStageTiming: QpskStageTiming? = null
        var verifiedBbFrames = 0L
        var verifiedTsPackets = 0L
        var lastVerifiedFrameNs: Long? = null
        var lastFullDecodedFrames = 0
        val tsMonitor = TransportStreamMonitor()
        var qpskAnalyzedBlocks = 0L
        var qpskSkippedBlocks = 0L
        var qpskTrackedBlocks = 0L
        val windowHopSamples = QpskSynchronizer.LOCK_INPUT_SAMPLES -
            QpskSynchronizer.LOCK_OVERLAP_SAMPLES
        val receptionDiagnostics = FrameReceptionDiagnostics(actualSampleRateHz / 250L)
        val frequencyHintHz = ThreadLocal<Double?>()
        val windowAssembler = IqWindowAssembler(
            bytesPerSample,
            QpskSynchronizer.LOCK_INPUT_SAMPLES,
            QpskSynchronizer.LOCK_OVERLAP_SAMPLES,
        )
        val frameDeduplicator = FramePositionDeduplicator(
            toleranceSamples = actualSampleRateHz / 250L,
        )
        val analysisWorker = QpskAnalysisWorker(analyzer = { iq, symbolRate ->
            fun analyze(hintHz: Double?): ConstellationFrame? {
                return if (settings.sampleFormat == IqSampleFormat.TEZUKA_CS8) {
                    QpskSynchronizer.analyzeCs8(
                        iq, actualSampleRateHz, symbolRate, true, hintHz,
                        QpskSynchronizer.LOCK_INPUT_SAMPLES - QpskSynchronizer.LOCK_OVERLAP_SAMPLES,
                    )
                } else {
                    QpskSynchronizer.analyzeCs16(
                        iq,
                        littleEndian = iqChannels.all(IioChannel::littleEndian),
                        sampleRateHz = actualSampleRateHz,
                        symbolRate = symbolRate,
                        verifyAdjacentFrame = true,
                        frequencyHintHz = hintHz,
                        decodeWindowHopSamples = QpskSynchronizer.LOCK_INPUT_SAMPLES -
                            QpskSynchronizer.LOCK_OVERLAP_SAMPLES,
                    )
                }
            }
            val hint = frequencyHintHz.get()
            var frame = analyze(hint)
            // Une variation RF importante invalide l'indice : réacquisition
            // complète sur le même bloc, puis seulement mise à jour du suivi.
            if (hint != null && ((frame?.plHeader?.sofCorrelation ?: 0.0) < 0.85 ||
                    (frame?.merDb ?: 0.0) < 5.0)
            ) frame = analyze(null)
            frequencyHintHz.set(frame?.takeIf {
                (it.plHeader?.sofCorrelation ?: 0.0) >= 0.85 && it.merDb >= 5.0
            }?.frequencyOffsetHz)
            frame
        }, workerCount = 6)

        try {
        connect(host, port).use { stream ->
            stream.openBuffer(adc.id, bufferSamples, mask)
            try {
                startedNs = System.nanoTime()
                while (shouldContinue()) {
                    val bytesRead = stream.readBufferInto(adc.id, block, mask.length / 8)
                    if (bytesRead < SpectrumAnalyzer.FFT_SIZE * bytesPerSample) break
                    totalBytes += bytesRead
                    val elapsed = (System.nanoTime() - startedNs) / 1_000_000_000.0
                    val bins = if (settings.sampleFormat == IqSampleFormat.TEZUKA_CS8) {
                        SpectrumAnalyzer.analyzeCs8(block)
                    } else {
                        SpectrumAnalyzer.analyze(
                            block,
                            littleEndian = iqChannels.all(IioChannel::littleEndian),
                        )
                    }
                    val tracked = tracker.update(
                        rawBinsDb = bins,
                        centerFrequencyHz = settings.frequencyHz,
                        sampleRateHz = actualSampleRateHz,
                    )
                    val trackedSignal = tracked.signal
                    if (trackedSignal == null) {
                        missingSignalFrames++
                        if (missingSignalFrames >= FRAME_LOCK_LOSS_FRAMES) {
                            constellationFrame = null
                        }
                    } else {
                        missingSignalFrames = 0
                    }
                    // Toutes les données IQ entrent dans l'assembleur ; une
                    // PLFRAME à cheval sur deux lectures IIOD reste entière
                    // dans au moins une fenêtre recouvrante.
                    windowAssembler.accept(block, bytesRead - bytesRead % bytesPerSample) {
                        window, startSample ->
                        if (trackedSignal != null && !analysisWorker.submit(
                                window, window.size, trackedSignal.estimatedSymbolRate, startSample,
                            )
                        ) {
                            qpskSkippedBlocks++
                            receptionDiagnostics.skippedWindow(startSample, windowHopSamples.toLong())
                        }
                    }
                    while (true) {
                        val result = analysisWorker.poll() ?: break
                        result.error?.let { throw IOException("Analyse QPSK interrompue.", it) }
                        qpskAnalyzedBlocks++
                        if (result.frame?.usedFrequencyHint == true) qpskTrackedBlocks++
                        lastFullAnalysisMs = result.elapsedMs
                        val analyzed = result.frame
                        lastFullStageTiming = analyzed?.stageTiming
                        lastFullDecodedFrames = 0
                        receptionDiagnostics.analyzedWindow(
                            hasSof = analyzed?.plHeader != null,
                            hasCompleteFec = analyzed?.fecFrames?.isNotEmpty() == true,
                        )
                        val frameSpacingSamples = analyzed?.plHeader?.frameLengthSymbols?.let {
                            it * actualSampleRateHz / analyzed.symbolRate
                        } ?: 0.0
                        // Compter seulement les trames fraîches du bloc traité.
                        analyzed?.fecFrames?.forEach { fec ->
                            val position = result.startSample +
                                (fec.frameStartSymbol * actualSampleRateHz /
                                    analyzed.symbolRate).toLong()
                            receptionDiagnostics.frame(position, frameSpacingSamples, fec)
                            fec.bbFrame?.takeIf { it.crcValid }?.let { bbFrame ->
                                if (frameDeduplicator.accept(position)) {
                                    lastFullDecodedFrames++
                                    verifiedBbFrames++
                                    verifiedTsPackets += bbFrame.tsPackets.size
                                    tsMonitor.acceptFrame(bbFrame.tsPackets)
                                    lastVerifiedFrameNs = System.nanoTime()
                                }
                            }
                        }
                        if (trackedSignal != null) {
                            constellationFrame = preserveFrameLock(analyzed, constellationFrame)
                        }
                    }
                    onFrame(
                        SpectrumFrame(
                            binsDb = tracked.binsDb,
                            centerFrequencyHz = settings.frequencyHz,
                            sampleRateHz = actualSampleRateHz,
                            megaSamplesPerSecond = totalBytes / bytesPerSample.toDouble() / elapsed / 1_000_000.0,
                            noiseFloorDb = tracked.noiseFloorDb,
                            peakAboveNoiseDb = tracked.peakAboveNoiseDb,
                            detectedSignal = tracked.signal,
                            constellation = constellationFrame,
                            lastFullAnalysisMs = lastFullAnalysisMs,
                            lastFullStageTiming = lastFullStageTiming,
                            verifiedBbFrames = verifiedBbFrames,
                            verifiedTsPackets = verifiedTsPackets,
                            lastVerifiedFrameAgeSeconds = lastVerifiedFrameNs?.let {
                                (System.nanoTime() - it) / 1_000_000_000.0
                            },
                            lastFullDecodedFrames = lastFullDecodedFrames,
                            tsActivePids = tsMonitor.activePids,
                            tsContinuityErrors = tsMonitor.continuityErrors,
                            tsBoundaryContinuityErrors = tsMonitor.boundaryContinuityErrors,
                            tsInternalContinuityErrors = tsMonitor.internalContinuityErrors,
                            tsNullPackets = tsMonitor.nullPackets,
                            tsTransportErrors = tsMonitor.transportErrors,
                            qpskAnalyzedBlocks = qpskAnalyzedBlocks,
                            qpskSkippedBlocks = qpskSkippedBlocks,
                            qpskTrackedBlocks = qpskTrackedBlocks,
                            receptionDiagnostics = receptionDiagnostics.snapshot(),
                        ),
                    )
                }
            } finally {
                stream.closeBuffer(adc.id)
            }
        }
        } finally {
            analysisWorker.close()
        }
    }

    private fun streamSpectrumNative(
        host: String,
        port: Int,
        settings: RxSettings,
        actualSampleRateHz: Long,
        nativeSampleRateHz: Double,
        fpgaDecimation: Int?,
        adc: IioDevice,
        mask: String,
        bytesPerSample: Int,
        blockBytes: Int,
        littleEndian: Boolean,
        symbolRateHz: Double,
        rollOff: Double,
        udpHost: String?,
        udpPort: Int,
        shouldContinue: () -> Boolean,
        onFrame: (SpectrumFrame) -> Unit,
    ) {
        val tracker = SpectrumTracker()
        val tsMonitor = TransportStreamMonitor()
        val programScanner = TransportProgramScanner()
        // Read-ahead: IIOD reads run in their own thread while the previous block is decoded.
        val freeBlocks = ArrayBlockingQueue<ByteArray>(READ_AHEAD_BLOCKS)
        repeat(READ_AHEAD_BLOCKS) { freeBlocks.put(ByteArray(blockBytes)) }
        val filledBlocks = ArrayBlockingQueue<Pair<ByteArray, Int>>(READ_AHEAD_BLOCKS + 1)
        var totalBytes = 0L
        var receivedPackets = 0L
        var lastGoodFrameNs: Long? = null
        var previousGoodFrames = 0L
        var verifiedFramesTotal = 0L
        var previousSeenFrames = 0L
        var seenFramesTotal = 0L
        var previousBadFrames = 0L
        var badFramesTotal = 0L
        var previousDroppedFrames = 0L
        var droppedFramesTotal = 0L
        var timedBlocks = 0L
        var readNs = 0L
        var feedNs = 0L
        var postNs = 0L
        val adcId = adc.id
        var filterRollOff = rollOff
        var watchdogFramesSeen = -1L
        var lastFrameProgressNs = System.nanoTime()
        var searchRestarts = 0
        val udp = udpHost?.let { UdpTsSender(it, udpPort) }
        try {
        NativeZynqRx(nativeSampleRateHz, symbolRateHz, rollOff).use { native ->
            connect(host, port).use { stream ->
                if (fpgaDecimation != null && !stream.ddcRouteEnabled(adc)) {
                    // Relu juste avant le buffer : un autre client a pu le remettre à zéro.
                    stream.enableDdcRoute(adc)
                }
                stream.setKernelBuffersCount(adcId, KERNEL_BUFFERS)
                stream.openBuffer(adcId, blockBytes / bytesPerSample, mask)
                val readerRunning = java.util.concurrent.atomic.AtomicBoolean(true)
                val readerError = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
                val reader = Thread({
                    try {
                        while (readerRunning.get()) {
                            val target = freeBlocks.poll(200, TimeUnit.MILLISECONDS) ?: continue
                            val count = stream.readBufferInto(adcId, target, mask.length / 8)
                            filledBlocks.put(target to count)
                            if (count < SpectrumAnalyzer.FFT_SIZE * bytesPerSample) break
                        }
                    } catch (error: Throwable) {
                        readerError.set(error)
                    } finally {
                        filledBlocks.offer(ByteArray(0) to -1)
                    }
                }, "ZynqRx-IIOD-read").apply { isDaemon = true; start() }
                try {
                    val startedNs = System.nanoTime()
                    while (shouldContinue()) {
                        val blockStartedNs = System.nanoTime()
                        val (block, bytesRead) = filledBlocks.poll(READ_WAIT_MS, TimeUnit.MILLISECONDS)
                            ?: throw IOException("Aucun bloc IQ reçu depuis " + READ_WAIT_MS + " ms.")
                        val readFinishedNs = System.nanoTime()
                        if (bytesRead < 0) throw IOException("Lecture IQ interrompue.", readerError.get())
                        if (bytesRead < SpectrumAnalyzer.FFT_SIZE * bytesPerSample) break
                        totalBytes += bytesRead
                        native.feed(block, bytesRead - bytesRead % bytesPerSample,
                            bytesPerSample, littleEndian)
                        val feedFinishedNs = System.nanoTime()
                        while (true) {
                            val packets = native.pollPackets()
                            if (packets.isEmpty()) break
                            udp?.send(packets)
                            for (offset in packets.indices step 188) {
                                if (offset + 188 > packets.size) break
                                val packet = packets.copyOfRange(offset, offset + 188)
                                tsMonitor.accept(packet)
                                programScanner.accept(packet)
                                receivedPackets++
                            }
                            // A packet batch is only emitted after a valid FEC/baseband frame.
                            lastGoodFrameNs = System.nanoTime()
                        }
                        val stats = native.stats()
                        // zynqrx only reports the BBHEADER roll-off; its matched filter keeps the one it
                        // started with. Adopt the signalled one once (8PSK suffers from a mismatch).
                        nativeRollOffToAdopt(stats.rollOffSource, stats.rollOff, filterRollOff)?.let {
                            native.setRollOff(it)
                            filterRollOff = it
                        }
                        // Watchdog: a session started while nothing was transmitted (e.g. just after
                        // PTT off) could stay hunting on a wrong carrier; the user had to retune.
                        val nowNs = System.nanoTime()
                        if (stats.framesSeen != watchdogFramesSeen) {
                            watchdogFramesSeen = stats.framesSeen
                            lastFrameProgressNs = nowNs
                        } else if (nowNs - lastFrameProgressNs >= NO_FRAME_SEARCH_RESTART_NS) {
                            native.reset()
                            searchRestarts++
                            lastFrameProgressNs = nowNs
                        }
                        // zynqrx resets its per-lock FEC counters on reacquisition.
                        // Keep a session counter for the Android "since start" display.
                        if (stats.framesOk < previousGoodFrames) previousGoodFrames = 0L
                        verifiedFramesTotal += stats.framesOk - previousGoodFrames
                        previousGoodFrames = stats.framesOk
                        if (stats.framesSeen < previousSeenFrames) previousSeenFrames = 0L
                        seenFramesTotal += stats.framesSeen - previousSeenFrames
                        previousSeenFrames = stats.framesSeen
                        if (stats.framesBad < previousBadFrames) previousBadFrames = 0L
                        badFramesTotal += stats.framesBad - previousBadFrames
                        previousBadFrames = stats.framesBad
                        if (stats.framesDropped < previousDroppedFrames) previousDroppedFrames = 0L
                        droppedFramesTotal += stats.framesDropped - previousDroppedFrames
                        previousDroppedFrames = stats.framesDropped
                        val bins = if (settings.sampleFormat == IqSampleFormat.TEZUKA_CS8) {
                            SpectrumAnalyzer.analyzeCs8(block)
                        } else {
                            SpectrumAnalyzer.analyze(block, littleEndian)
                        }
                        val tracked = tracker.update(bins, settings.frequencyHz, actualSampleRateHz)
                        val postFinishedNs = System.nanoTime()
                        timedBlocks++
                        readNs += readFinishedNs - blockStartedNs
                        feedNs += feedFinishedNs - readFinishedNs
                        postNs += postFinishedNs - feedFinishedNs
                        val elapsed = (System.nanoTime() - startedNs) / 1_000_000_000.0
                        onFrame(SpectrumFrame(
                            binsDb = tracked.binsDb,
                            centerFrequencyHz = settings.frequencyHz,
                            sampleRateHz = actualSampleRateHz,
                            megaSamplesPerSecond = totalBytes / bytesPerSample.toDouble() / elapsed / 1_000_000.0,
                            noiseFloorDb = tracked.noiseFloorDb,
                            peakAboveNoiseDb = tracked.peakAboveNoiseDb,
                            detectedSignal = tracked.signal,
                            verifiedBbFrames = verifiedFramesTotal,
                            verifiedTsPackets = receivedPackets,
                            lastVerifiedFrameAgeSeconds = lastGoodFrameNs?.let {
                                (System.nanoTime() - it) / 1_000_000_000.0
                            },
                            tsActivePids = tsMonitor.activePids,
                            tsContinuityErrors = tsMonitor.continuityErrors,
                            tsNullPackets = tsMonitor.nullPackets,
                            tsTransportErrors = tsMonitor.transportErrors,
                            nativeSummary = native.summary(),
                            nativeMerDb = stats.merDb,
                            nativeModcod = stats.modcod,
                            nativeRollOff = stats.rollOff,
                            nativeRollOffSource = stats.rollOffSource,
                            nativeCarrierOffsetHz = stats.carrierOffsetHz,
                            nativeDroppedPackets = stats.droppedPackets,
                            nativeFramesSeen = seenFramesTotal,
                            nativeFramesBad = badFramesTotal,
                            nativeFramesDropped = droppedFramesTotal,
                            programSummary = programScanner.summary,
                            udpTarget = udpHost?.let { "$it:$udpPort" },
                            udpSentPackets = udp?.sentPackets ?: 0,
                            udpDroppedPackets = udp?.droppedPackets ?: 0,
                            udpError = udp?.lastError,
                            nativeReadMsPerBlock = readNs / timedBlocks / 1_000_000.0,
                            nativeFeedMsPerBlock = feedNs / timedBlocks / 1_000_000.0,
                            nativePostMsPerBlock = postNs / timedBlocks / 1_000_000.0,
                            fpgaDecimation = fpgaDecimation,
                            nativeSearchRestarts = searchRestarts,
                            nativeBchBad = stats.bchBad,
                            nativeCrcErrors = stats.crcErrors,
                            nativeLdpcIterationsAvg = stats.ldpcIterationsAvg,
                            nativePreFecBer = stats.preFecBer,
                            nativeLockFlags = stats.lockFlags,
                        ))
                        freeBlocks.put(block)
                    }
                } finally {
                    // The reader uses the same IIOD connection: let it finish its READBUF before CLOSE.
                    readerRunning.set(false)
                    val readerDeadline = System.nanoTime() + READER_JOIN_MS * 1_000_000L
                    while (reader.isAlive && System.nanoTime() < readerDeadline) {
                        // An interrupted stop() must not skip this wait: CLOSE needs the READBUF finished.
                        try { reader.join(100) } catch (_: InterruptedException) { }
                    }
                    stream.closeBuffer(adcId)
                }
            }
        }
        } finally {
            udp?.close()
        }
    }

    private fun connect(host: String, port: Int): Connection {
        val socket = Socket()
        try {
            socket.receiveBufferSize = SOCKET_BUFFER_BYTES
            socket.sendBufferSize = SOCKET_BUFFER_BYTES
            socket.connect(InetSocketAddress(host.trim(), port), connectTimeoutMs)
            socket.soTimeout = readTimeoutMs
            socket.tcpNoDelay = true
            return Connection(socket)
        } catch (error: Exception) {
            socket.close()
            throw error
        }
    }

    private fun validateEndpoint(host: String, port: Int) {
        require(host.isNotBlank()) { "L’adresse du Pluto est vide." }
        require(port in 1..65535) { "Le port doit être compris entre 1 et 65535." }
    }

    private inner class Connection(private val socket: Socket) : Closeable {
        private val input = BufferedInputStream(socket.getInputStream())
        private val output = BufferedOutputStream(socket.getOutputStream())

        fun readContext(): IioContext {
            send("VERSION\r\n")
            val version = parseVersion(readAsciiLine(input))
            send("PRINT\r\n")
            val xmlLength = readInteger()
            if (xmlLength < 0) throw protocolError("PRINT", xmlLength)
            if (xmlLength > MAX_CONTEXT_BYTES) {
                throw IOException("Contexte IIO trop volumineux.")
            }
            val xml = readExactly(input, xmlLength)
            consumeTrailingLineFeed(input)
            return parseContext(xml, version)
        }

        fun writeChannelAttribute(device: IioDevice, channel: IioChannel, attr: String, value: String) {
            val direction = if (channel.output) "OUTPUT" else "INPUT"
            val bytes = value.toByteArray(Charsets.US_ASCII)
            send(
                "WRITE " + device.id + " " + direction + " " + channel.id + " " +
                    attr + " " + bytes.size + "\r\n",
            )
            output.write(bytes)
            output.flush()
            val response = readInteger()
            if (response < 0) throw protocolError("WRITE " + channel.id + "/" + attr, response)
            if (response != bytes.size) throw IOException("Écriture d’attribut incomplète.")
        }

        fun readChannelAttribute(device: IioDevice, channel: IioChannel, attr: String): String {
            val direction = if (channel.output) "OUTPUT" else "INPUT"
            send("READ ${device.id} $direction ${channel.id} $attr\r\n")
            val length = readInteger()
            if (length < 0) throw protocolError("READ ${channel.id}/$attr", length)
            if (length > MAX_ATTRIBUTE_BYTES) throw IOException("Attribut IIO trop volumineux.")
            val value = readExactly(input, length).toString(Charsets.US_ASCII)
            consumeTrailingLineFeed(input)
            return value
        }

        /** Attribut DEBUG (debugfs) : même commande texte que le backend réseau de libiio 0.x. */
        fun writeDebugAttribute(device: IioDevice, attr: String, value: String) {
            val bytes = value.toByteArray(Charsets.US_ASCII)
            send(debugWriteCommand(device.id, attr, bytes.size))
            output.write(bytes)
            output.flush()
            val response = readInteger()
            if (response < 0) throw protocolError("WRITE DEBUG " + attr, response)
            if (response != bytes.size) throw IOException("Écriture d’attribut DEBUG incomplète.")
        }

        fun readDebugAttribute(device: IioDevice, attr: String): String {
            send(debugReadCommand(device.id, attr))
            val length = readInteger()
            if (length < 0) throw protocolError("READ DEBUG " + attr, length)
            if (length > MAX_ATTRIBUTE_BYTES) throw IOException("Attribut IIO trop volumineux.")
            val value = readExactly(input, length).toString(Charsets.US_ASCII)
            consumeTrailingLineFeed(input)
            return value
        }

        /** iio_device_reg_read() : adresse écrite seule, puis lecture de la valeur. */
        fun readRegister(device: IioDevice, address: Long): Long {
            writeDebugAttribute(device, PlutoDdc.DIRECT_REG_ACCESS, PlutoDdc.registerAddressCommand(address))
            return PlutoDdc.parseRegisterValue(readDebugAttribute(device, PlutoDdc.DIRECT_REG_ACCESS))
        }

        fun writeRegister(device: IioDevice, address: Long, value: Long) =
            writeDebugAttribute(device, PlutoDdc.DIRECT_REG_ACCESS, PlutoDdc.registerWriteCommand(address, value))

        fun ddcRouteEnabled(adc: IioDevice): Boolean = synchronized(PlutoDdc.routeLock) {
            readRegister(adc, PlutoDdc.ROUTE_REGISTER) and PlutoDdc.ROUTE_ENABLE_BIT != 0L
        }

        /** Lecture-modification-écriture du seul bit 0 de 0x800000BC. */
        fun setDdcRoute(adc: IioDevice, enabled: Boolean) = synchronized(PlutoDdc.routeLock) {
            val current = readRegister(adc, PlutoDdc.ROUTE_REGISTER)
            val wanted = PlutoDdc.routeValue(current, enabled)
            if (wanted != current) writeRegister(adc, PlutoDdc.ROUTE_REGISTER, wanted)
        }

        /** Sets bit 0 and checks it, a few times: returns this session's route owner number. */
        fun enableDdcRoute(adc: IioDevice): Long = synchronized(PlutoDdc.routeLock) {
            val session = PlutoDdc.routeOwner.incrementAndGet()
            repeat(ROUTE_ATTEMPTS) {
                setDdcRoute(adc, true)
                if (ddcRouteEnabled(adc)) return session
                Thread.sleep(ROUTE_RETRY_MS)
            }
            throw IOException("Aiguillage DDC→DMA non activé.")
        }

        /** Clears bit 0 only if no newer session has taken the route since. */
        fun releaseDdcRoute(adc: IioDevice, session: Long) = synchronized(PlutoDdc.routeLock) {
            if (PlutoDdc.mayClearRoute(session, PlutoDdc.routeOwner.get())) setDdcRoute(adc, false)
        }

        /** Fin lu sans écrire sampling_frequency : la TX garde l'horloge commune. */
        fun setUpFpgaDdc(
            host: String,
            phy: IioDevice,
            rx: IioChannel,
            adc: IioDevice,
            symbolRateHz: Double,
            expectedInputHz: Long?,
        ): FpgaDdcSetup {
            fun readInputRate(): Long {
                val raw = readChannelAttribute(phy, rx, "sampling_frequency")
                return PlutoDdc.parseSampleRate(raw)
                    ?: throw IOException("sampling_frequency RX illisible : " + PlutoDdc.cleanAttribute(raw))
            }
            var inputRateHz = readInputRate()
            if (expectedInputHz != null) {
                // La commande MQTT tx/dvbs2/sr est appliquée par le Pluto peu après son envoi.
                val deadline = System.nanoTime() + TX_CLOCK_WAIT_NS
                while (!PlutoDdc.clockMatches(inputRateHz, expectedInputHz) && System.nanoTime() < deadline) {
                    Thread.sleep(100)
                    inputRateHz = readInputRate()
                }
            }
            val decimation = PlutoDdc.decimation(inputRateHz, symbolRateHz)
                ?: throw IOException(String.format(Locale.FRANCE,
                    "Fin %.3f MS/s trop bas pour %.0f kS/s (D < 2)", inputRateHz / 1e6, symbolRateHz / 1e3))
            val setup = PlutoDdc.design(host, decimation, inputRateHz)
            return setup.copy(routeSession = enableDdcRoute(adc))
        }

        /** libiio iio_device_set_kernel_buffers_count(); ignored by an IIOD that does not know it. */
        fun setKernelBuffersCount(deviceId: String, count: Int) {
            send("SET " + deviceId + " BUFFERS_COUNT " + count + "\r\n")
            readInteger()
        }

        fun openBuffer(deviceId: String, samples: Int, mask: String) {
            send("OPEN " + deviceId + " " + samples + " " + mask + "\r\n")
            val response = readInteger()
            if (response == EBUSY) throw IiodBusyException("OPEN " + deviceId + " : RX déjà occupée (erreur " + response + ").")
            if (response < 0) throw protocolError("OPEN " + deviceId, response)
        }

        fun readBufferInto(deviceId: String, result: ByteArray, maskWords: Int): Int {
            send("READBUF " + deviceId + " " + result.size + "\r\n")
            var offset = 0
            var firstChunk = true
            while (offset < result.size) {
                val chunkLength = readInteger()
                if (chunkLength < 0) throw protocolError("READBUF " + deviceId, chunkLength)
                if (chunkLength == 0) break
                if (firstChunk) {
                    val returnedMask = readExactly(input, maskWords * 8 + 1)
                    if (returnedMask.lastOrNull() != '\n'.code.toByte()) {
                        throw IOException("Masque READBUF invalide.")
                    }
                    firstChunk = false
                }
                if (chunkLength > result.size - offset) {
                    throw IOException("Bloc IQ plus grand que la taille demandée.")
                }
                readExactlyInto(input, result, offset, chunkLength)
                offset += chunkLength
            }
            return offset
        }

        fun closeBuffer(deviceId: String) {
            send("CLOSE " + deviceId + "\r\n")
            val response = readInteger()
            if (response < 0) throw protocolError("CLOSE " + deviceId, response)
        }

        private fun send(command: String) {
            output.write(command.toByteArray(Charsets.US_ASCII))
            output.flush()
        }

        private fun readInteger(): Int {
            repeat(16) {
                val line = readAsciiLine(input).trim()
                if (line.isNotEmpty()) {
                    return line.toIntOrNull()
                        ?: throw IOException("Réponse IIOD numérique invalide : " + line)
                }
            }
            throw IOException("Réponse IIOD vide.")
        }

        override fun close() = socket.close()
    }

    private fun parseVersion(line: String): IiodVersion {
        val match = VERSION_PATTERN.matchEntire(line.trim())
            ?: throw IOException("Réponse VERSION invalide : " + line)
        return IiodVersion(
            major = match.groupValues[1].toIntOrNull()
                ?: throw IOException("Version majeure IIOD invalide."),
            minor = match.groupValues[2].toIntOrNull()
                ?: throw IOException("Version mineure IIOD invalide."),
            gitTag = match.groupValues[3].ifBlank { "inconnu" },
        )
    }

    private fun parseContext(xml: ByteArray, version: IiodVersion): IioContext {
        var description: String? = null
        val devices = mutableListOf<IioDevice>()
        var deviceId: String? = null
        var deviceName: String? = null
        var channels = mutableListOf<IioChannel>()
        var channelId: String? = null
        var channelName: String? = null
        var channelOutput = false
        var scanIndex: Int? = null
        var storageBits: Int? = null
        var littleEndian = true

        val factory = SAXParserFactory.newInstance().apply {
            isNamespaceAware = false
            isValidating = false
        }
        val parser = factory.newSAXParser()
        runCatching {
            parser.xmlReader.setFeature("http://xml.org/sax/features/external-general-entities", false)
            parser.xmlReader.setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            parser.xmlReader.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
        }

        parser.parse(xml.inputStream(), object : DefaultHandler() {
            override fun startElement(uri: String?, localName: String?, qName: String, attrs: Attributes) {
                when (qName) {
                    "context" -> description = attrs.getValue("description")
                    "device" -> {
                        deviceId = attrs.getValue("id") ?: "inconnu"
                        deviceName = attrs.getValue("name")
                        channels = mutableListOf()
                    }
                    "channel" -> if (deviceId != null) {
                        channelId = attrs.getValue("id") ?: "inconnu"
                        channelName = attrs.getValue("name")
                        channelOutput = attrs.getValue("type").equals("output", ignoreCase = true)
                        scanIndex = null
                        storageBits = null
                        littleEndian = true
                    }
                    "scan-element" -> if (channelId != null) {
                        scanIndex = attrs.getValue("index")?.toIntOrNull()
                        val format = attrs.getValue("format").orEmpty()
                        storageBits = FORMAT_PATTERN.find(format)?.groupValues?.get(2)?.toIntOrNull()
                        littleEndian = !format.startsWith("be:", ignoreCase = true)
                    }
                }
            }

            override fun endElement(uri: String?, localName: String?, qName: String) {
                when (qName) {
                    "channel" -> if (deviceId != null && channelId != null) {
                        channels += IioChannel(
                            id = channelId!!,
                            name = channelName,
                            output = channelOutput,
                            deviceIndex = channels.size,
                            scanIndex = scanIndex,
                            storageBits = storageBits,
                            littleEndian = littleEndian,
                        )
                        channelId = null
                    }
                    "device" -> if (deviceId != null) {
                        devices += IioDevice(deviceId!!, deviceName, channels.toList())
                        deviceId = null
                        deviceName = null
                        channels = mutableListOf()
                    }
                }
            }
        })
        return IioContext(description, version, devices)
    }

    private fun protocolError(operation: String, code: Int): IOException =
        IOException(operation + " refusé par IIOD (erreur " + code + ").")

    companion object {
        const val DEFAULT_PORT = 30_431
        /** -EBUSY : un autre processus (zynqrx du Pluto) tient déjà le buffer RX. */
        internal const val EBUSY = -16
        private const val TX_CLOCK_WAIT_NS = 2_000_000_000L
        private const val READ_AHEAD_BLOCKS = 3
        private const val ROUTE_ATTEMPTS = 3
        private const val ROUTE_RETRY_MS = 100L
        private const val KERNEL_BUFFERS = 8
        private const val READ_WAIT_MS = 6_000L
        private const val READER_JOIN_MS = 6_000L
        /** No PL frame for this long: zynqrx goes back to the carrier search. */
        // 15 s: after PTT ON the own return takes several seconds to appear; a restart then
        // would interrupt the acquisition of the carrier just found.
        internal const val NO_FRAME_SEARCH_RESTART_NS = 15_000_000_000L

        /** Signalled roll-off (source 2) differing from the filter's: the value to set, else null. */
        internal fun nativeRollOffToAdopt(source: Int, reported: Float, filter: Double): Double? =
            reported.toDouble().takeIf { source == 2 && it > 0.0 && kotlin.math.abs(it - filter) > 0.01 }
        private const val MAX_CONTEXT_BYTES = 4 * 1024 * 1024
        private const val MAX_ATTRIBUTE_BYTES = 4 * 1024
        private const val BUFFER_SAMPLES = 262_144
        private const val MAX_BUFFER_SAMPLES = 1_048_576
        private const val SOCKET_BUFFER_BYTES = 2 * 1024 * 1024
        private const val STATISTICS_STRIDE_SHORTS = 30
        private const val STATISTICS_STRIDE_BYTES_CS8 = 32
        private const val MIN_SAMPLE_RATE_HZ = 2_100_000L
        // La passe QPSK longue couvre une PLFRAME normale (~32 ksymboles).
        // Un rafraîchissement toutes les 16 FFT reste fluide et laisse la
        // priorité à la lecture continue du flux IQ sur Android.
        private const val FRAME_LOCK_LOSS_FRAMES = 32
        private const val PHY_NAME = "ad9361-phy"
        private const val RX_DEVICE_NAME = "cf-ad9361-lpc"
        private val VERSION_PATTERN = Regex("^(\\d+)[.\\s]+(\\d+)(?:[.\\s]+(.*))?$")
        private val FORMAT_PATTERN = Regex("[sSuU](\\d+)/(\\d+)")

        internal fun channelMask(channelCount: Int, enabledIndexes: List<Int>): String {
            require(channelCount > 0)
            val words = IntArray((channelCount + 31) / 32)
            enabledIndexes.forEach { index ->
                require(index in 0 until channelCount)
                words[index / 32] = words[index / 32] or (1 shl (index % 32))
            }
            return words.reversed().joinToString("") {
                String.format(Locale.US, "%08x", it)
            }
        }

        internal fun debugWriteCommand(deviceId: String, attr: String, length: Int): String =
            "WRITE $deviceId DEBUG $attr $length\r\n"

        internal fun debugReadCommand(deviceId: String, attr: String): String =
            "READ $deviceId DEBUG $attr\r\n"

        internal fun bufferSamples(sampleRateHz: Long): Int = PlutoDdc.alignBufferSamples(
            (sampleRateHz / 8L).coerceIn(BUFFER_SAMPLES.toLong(), MAX_BUFFER_SAMPLES.toLong()).toInt())

        private fun preserveFrameLock(
            current: ConstellationFrame?,
            previous: ConstellationFrame?,
        ): ConstellationFrame? {
            if (current == null) return previous
            val currentHeader = current.plHeader ?: return current
            val previousHeader = previous?.plHeader
            if (currentHeader.adjacentSofCorrelation != null ||
                previousHeader?.adjacentSofCorrelation == null ||
                currentHeader.modcod != previousHeader.modcod ||
                currentHeader.shortFrame != previousHeader.shortFrame ||
                currentHeader.pilots != previousHeader.pilots
            ) return current
            // Les indices et phases SOF sont relatifs au bloc QPSK courant. Ne jamais
            // les recopier depuis le bloc précédent : leur combinaison fabriquerait
            // une fausse longueur de trame et un faux delta de phase.
            return current.copy(
                fecFrame = current.fecFrame ?: previous.fecFrame,
                fecFrames = current.fecFrames.ifEmpty { previous.fecFrames },
            )
        }

        internal fun readAsciiLine(input: BufferedInputStream): String {
            val bytes = ArrayList<Byte>(64)
            while (bytes.size < 4_096) {
                val value = input.read()
                if (value < 0) throw EOFException("Connexion fermée pendant la réponse IIOD.")
                if (value == '\n'.code) break
                if (value != '\r'.code) bytes += value.toByte()
            }
            if (bytes.size >= 4_096) throw IOException("Ligne IIOD trop longue.")
            return bytes.toByteArray().toString(Charsets.US_ASCII)
        }

        internal fun readExactly(input: BufferedInputStream, count: Int): ByteArray {
            val result = ByteArray(count)
            readExactlyInto(input, result, 0, count)
            return result
        }

        private fun readExactlyInto(input: BufferedInputStream, result: ByteArray, start: Int, count: Int) {
            var offset = start
            val end = start + count
            while (offset < end) {
                val read = input.read(result, offset, end - offset)
                if (read < 0) throw EOFException("Réponse IIO tronquée.")
                offset += read
            }
        }

        private fun consumeTrailingLineFeed(input: BufferedInputStream) {
            val value = input.read()
            if (value != '\n'.code) throw IOException("Fin de réponse PRINT invalide.")
        }
    }
}

/** OPEN refusé par IIOD parce que le buffer RX est déjà ouvert ailleurs. */
class IiodBusyException(message: String) : IOException(message)
