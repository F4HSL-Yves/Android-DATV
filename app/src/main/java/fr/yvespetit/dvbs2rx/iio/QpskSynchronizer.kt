package fr.yvespetit.dvbs2rx.iio

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/** Synchronisation QPSK et recherche du PLHEADER DVB-S2. */
internal object QpskSynchronizer {
    private const val QUICK_INPUT_SAMPLES = 65_536
    internal const val LOCK_INPUT_SAMPLES = 185_000
    internal const val LOCK_OVERLAP_SAMPLES = 61_667
    private const val MAX_OUTPUT_POINTS = 384
    private const val QUICK_TRACKED_SYMBOLS = 40_000
    // 185k échantillons à ~1,67 éch./symbole couvrent ~111k symboles.
    // Conserver toute la fenêtre : une trame commençant avant le saut doit
    // pouvoir se terminer dans cette même fenêtre.
    private const val LOCK_TRACKED_SYMBOLS = 120_000
    private const val TIMING_PHASES = 16
    private const val RRC_SPAN_SYMBOLS = 12
    private const val ROLLOFF = 0.20

    fun analyzeCs16(
        iq: ByteArray,
        littleEndian: Boolean,
        sampleRateHz: Long,
        symbolRate: Double,
        verifyAdjacentFrame: Boolean = false,
        frequencyHintHz: Double? = null,
        decodeWindowHopSamples: Int? = null,
    ): ConstellationFrame? {
        if (symbolRate <= 0.0 || sampleRateHz <= symbolRate || iq.size < 4096) return null
        val count = minOf(iq.size / 4, if (verifyAdjacentFrame) LOCK_INPUT_SAMPLES else QUICK_INPUT_SAMPLES)
        val input = ByteBuffer.wrap(iq, 0, count * 4)
            .order(if (littleEndian) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN)
            .asShortBuffer()
        val re = DoubleArray(count)
        val im = DoubleArray(count)
        for (index in 0 until count) {
            re[index] = input.get().toDouble() / 2048.0
            im[index] = input.get().toDouble() / 2048.0
        }
        return analyze(re, im, sampleRateHz.toDouble(), symbolRate, verifyAdjacentFrame,
            frequencyHintHz, decodeWindowHopSamples)
    }

    fun analyzeCs8(
        iq: ByteArray,
        sampleRateHz: Long,
        symbolRate: Double,
        verifyAdjacentFrame: Boolean = false,
        frequencyHintHz: Double? = null,
        decodeWindowHopSamples: Int? = null,
    ): ConstellationFrame? {
        if (symbolRate <= 0.0 || sampleRateHz <= symbolRate || iq.size < 2048) return null
        val count = minOf(iq.size / 2, if (verifyAdjacentFrame) LOCK_INPUT_SAMPLES else QUICK_INPUT_SAMPLES)
        val re = DoubleArray(count) { iq[it * 2].toDouble() / 128.0 }
        val im = DoubleArray(count) { iq[it * 2 + 1].toDouble() / 128.0 }
        return analyze(re, im, sampleRateHz.toDouble(), symbolRate, verifyAdjacentFrame,
            frequencyHintHz, decodeWindowHopSamples)
    }

    internal fun analyze(
        inputRe: DoubleArray,
        inputIm: DoubleArray,
        sampleRateHz: Double,
        symbolRate: Double,
        verifyAdjacentFrame: Boolean = false,
        frequencyHintHz: Double? = null,
        decodeWindowHopSamples: Int? = null,
    ): ConstellationFrame? {
        if (inputRe.size != inputIm.size || inputRe.size < 1024) return null
        val analysisStartedNs = System.nanoTime()
        val usableHint = frequencyHintHz?.takeIf {
            it.isFinite() && abs(it) < sampleRateHz / 4.0
        }
        val frequencyOffset = usableHint ?:
            estimateQpskFrequencyOffset(inputRe, inputIm, sampleRateHz)
        val correctedRe = DoubleArray(inputRe.size)
        val correctedIm = DoubleArray(inputIm.size)
        val radiansPerSample = 2.0 * PI * frequencyOffset / sampleRateHz
        val correctionStepRe = cos(-radiansPerSample)
        val correctionStepIm = sin(-radiansPerSample)
        var correctionRe = 1.0
        var correctionIm = 0.0
        for (index in inputRe.indices) {
            correctedRe[index] = inputRe[index] * correctionRe - inputIm[index] * correctionIm
            correctedIm[index] = inputRe[index] * correctionIm + inputIm[index] * correctionRe
            val nextRe = correctionRe * correctionStepRe - correctionIm * correctionStepIm
            correctionIm = correctionRe * correctionStepIm + correctionIm * correctionStepRe
            correctionRe = nextRe
        }
        val coarseFinishedNs = System.nanoTime()

        val samplesPerSymbol = sampleRateHz / symbolRate
        val taps = rootRaisedCosine(samplesPerSymbol, ROLLOFF, RRC_SPAN_SYMBOLS)
        val nativeFiltered = NativeFir.filter(correctedRe, correctedIm, taps)
        val filteredRe = nativeFiltered?.first ?: NativeFir.filterKotlin(correctedRe, taps)
        val filteredIm = nativeFiltered?.second ?: NativeFir.filterKotlin(correctedIm, taps)
        val groupDelay = (taps.size - 1) / 2.0
        val filterFinishedNs = System.nanoTime()

        var best: Candidate? = null
        for (phaseIndex in 0 until TIMING_PHASES) {
            val phase = phaseIndex.toDouble() / TIMING_PHASES * samplesPerSymbol
            val candidate = makeCandidate(
                filteredRe,
                filteredIm,
                groupDelay + phase,
                samplesPerSymbol,
                symbolRate,
                MAX_OUTPUT_POINTS,
            ) ?: continue
            if (best == null || candidate.merDb > best.merDb) best = candidate
        }
        val timingCandidate = best ?: return null
        val clockFinishedNs = System.nanoTime()
        // Une trame QPSK normale contient plus de 32 000 symboles. La passe
        // courte ci-dessus choisit la phase d'horloge; une seule passe longue
        // fournit ensuite assez de symboles pour rencontrer un PLHEADER.
        val selected = makeCandidate(
            filteredRe,
            filteredIm,
            timingCandidate.start,
            samplesPerSymbol,
            symbolRate,
            if (verifyAdjacentFrame) LOCK_TRACKED_SYMBOLS else QUICK_TRACKED_SYMBOLS,
            maxOwnedStartSymbol = decodeWindowHopSamples?.let { (it / samplesPerSymbol).toInt() },
        ) ?: timingCandidate
        return ConstellationFrame(
            points = selected.points,
            frequencyOffsetHz = frequencyOffset +
                selected.residualRadiansPerSymbol * symbolRate / (2.0 * PI),
            merDb = selected.merDb,
            symbolRate = symbolRate,
            plHeader = selected.plHeader,
            fecFrame = selected.fecFrame,
            fecFrames = selected.fecFrames,
            usedFrequencyHint = usableHint != null,
            stageTiming = QpskStageTiming(
                coarseCorrectionMs = (coarseFinishedNs - analysisStartedNs) / 1_000_000.0,
                matchedFilterMs = (filterFinishedNs - coarseFinishedNs) / 1_000_000.0,
                nativeFilter = nativeFiltered != null,
                clockSearchMs = (clockFinishedNs - filterFinishedNs) / 1_000_000.0,
                frameAnalysisMs = (System.nanoTime() - clockFinishedNs) / 1_000_000.0,
                frameTiming = selected.frameTiming,
            ),
        )
    }

    private fun estimateQpskFrequencyOffset(re: DoubleArray, im: DoubleArray, sampleRateHz: Double): Double {
        var previousRe = 0.0
        var previousIm = 0.0
        var crossRe = 0.0
        var crossIm = 0.0
        var initialized = false
        for (index in re.indices step 2) {
            val magnitudeSquared = re[index] * re[index] + im[index] * im[index]
            if (magnitudeSquared < 1e-8) continue
            val squaredRe = re[index] * re[index] - im[index] * im[index]
            val squaredIm = 2.0 * re[index] * im[index]
            val fourthRe = squaredRe * squaredRe - squaredIm * squaredIm
            val fourthIm = 2.0 * squaredRe * squaredIm
            if (initialized) {
                crossRe += fourthRe * previousRe + fourthIm * previousIm
                crossIm += fourthIm * previousRe - fourthRe * previousIm
            }
            previousRe = fourthRe
            previousIm = fourthIm
            initialized = true
        }
        // Les points sont espacés de deux échantillons dans la boucle ci-dessus.
        return atan2(crossIm, crossRe) * sampleRateHz / (16.0 * PI)
    }

    private data class Candidate(
        val points: FloatArray,
        val merDb: Double,
        val residualRadiansPerSymbol: Double,
        val start: Double,
        val plHeader: PlHeaderInfo?,
        val fecFrame: FecFrameInfo?,
        val fecFrames: List<FecFrameInfo>,
        val frameTiming: QpskFrameTiming?,
    )

    private fun makeCandidate(
        re: DoubleArray,
        im: DoubleArray,
        start: Double,
        step: Double,
        symbolRate: Double,
        maxSymbols: Int,
        maxOwnedStartSymbol: Int? = null,
    ): Candidate? {
        val candidateStartedNs = System.nanoTime()
        val capacity = minOf(maxSymbols, ((re.size - start) / step).toInt().coerceAtLeast(0))
        if (capacity < 256) return null
        val sampledRe = DoubleArray(capacity)
        val sampledIm = DoubleArray(capacity)
        var count = 0
        var position = start
        // La boucle de récupération d'horloge rééchantillonne ensuite toute
        // la fenêtre. Cette première interpolation ne sert qu'à sa sonde
        // de 2048 symboles, pas à produire deux fois les 110k symboles.
        val initialSamples = if (maxSymbols > MAX_OUTPUT_POINTS) minOf(capacity, 2_048) else capacity
        while (count < initialSamples && position + 1.0 < re.size) {
            val index = position.toInt()
            val fraction = position - index
            sampledRe[count] = re[index] * (1.0 - fraction) + re[index + 1] * fraction
            sampledIm[count] = im[index] * (1.0 - fraction) + im[index + 1] * fraction
            count++
            position += step
        }
        if (count < 256) return null
        var nativeTiming = false
        if (maxSymbols > MAX_OUTPUT_POINTS) {
            val timing = NativeQpskTiming.recover(
                re,
                im,
                start,
                step,
                sampledRe,
                sampledIm,
                count,
            )
            count = timing.count
            nativeTiming = timing.native
        }
        val symbolRecoveryFinishedNs = System.nanoTime()

        // Après le CFO grossier sur les échantillons, la puissance quatrième
        // des symboles fournit une mesure beaucoup plus propre de la rotation
        // résiduelle. Sans cette étape, les quatre amas deviennent quatre arcs.
        var previousFourthRe = 0.0
        var previousFourthIm = 0.0
        var residualCrossRe = 0.0
        var residualCrossIm = 0.0
        for (index in 0 until count) {
            val squaredRe = sampledRe[index] * sampledRe[index] - sampledIm[index] * sampledIm[index]
            val squaredIm = 2.0 * sampledRe[index] * sampledIm[index]
            val fourthRe = squaredRe * squaredRe - squaredIm * squaredIm
            val fourthIm = 2.0 * squaredRe * squaredIm
            if (index > 0) {
                residualCrossRe += fourthRe * previousFourthRe + fourthIm * previousFourthIm
                residualCrossIm += fourthIm * previousFourthRe - fourthRe * previousFourthIm
            }
            previousFourthRe = fourthRe
            previousFourthIm = fourthIm
        }
        val rawResidualRadiansPerSymbol = atan2(residualCrossIm, residualCrossRe) / 4.0
        val rawResidualHz = rawResidualRadiansPerSymbol * symbolRate / (2.0 * PI)
        val residualRadiansPerSymbol = if (abs(rawResidualHz) <= MAX_RESIDUAL_CFO_HZ) {
            rawResidualRadiansPerSymbol
        } else {
            0.0
        }
        val residualStepRe = cos(-residualRadiansPerSymbol)
        val residualStepIm = sin(-residualRadiansPerSymbol)
        var residualRe = 1.0
        var residualIm = 0.0
        for (index in 0 until count) {
            val valueRe = sampledRe[index]
            val valueIm = sampledIm[index]
            sampledRe[index] = valueRe * residualRe - valueIm * residualIm
            sampledIm[index] = valueRe * residualIm + valueIm * residualRe
            val nextRe = residualRe * residualStepRe - residualIm * residualStepIm
            residualIm = residualRe * residualStepIm + residualIm * residualStepRe
            residualRe = nextRe
        }

        val carrier = NativeQpskCarrier.process(sampledRe, sampledIm, count, MAX_OUTPUT_POINTS)
            ?: return null
        val rotatedRe = carrier.re
        val rotatedIm = carrier.im
        val carrierFinishedNs = System.nanoTime()
        val header = if (count >= 1024) {
            Dvbs2PlHeaderDetector.detect(rotatedRe, rotatedIm)
        } else {
            null
        }
        val headerFinishedNs = System.nanoTime()
        val fecFrames = if (maxSymbols == LOCK_TRACKED_SYMBOLS && header != null) {
            val extracted = Dvbs2PlHeaderDetector.consecutiveHeaders(rotatedRe, rotatedIm, header)
                .filter { maxOwnedStartSymbol == null || it.symbolIndex < maxOwnedStartSymbol }
                .mapNotNull { Dvbs2FecFrameExtractor.extractAt(rotatedRe, rotatedIm, it) }
            if (extracted.isEmpty() && maxOwnedStartSymbol == null) {
                listOfNotNull(Dvbs2FecFrameExtractor.extract(rotatedRe, rotatedIm, header))
            } else extracted
        } else emptyList()
        val fecFrame = fecFrames.firstOrNull { it.bbFrame?.crcValid == true }
            ?: fecFrames.firstOrNull()
        val fecFinishedNs = System.nanoTime()
        return Candidate(
            carrier.points,
            carrier.merDb,
            residualRadiansPerSymbol + carrier.trackedRadiansPerSymbol,
            start,
            header,
            fecFrame,
            fecFrames,
            if (maxSymbols > MAX_OUTPUT_POINTS) QpskFrameTiming(
                symbolRecoveryMs = (symbolRecoveryFinishedNs - candidateStartedNs) / 1_000_000.0,
                nativeTiming = nativeTiming,
                carrierAndMerMs = (carrierFinishedNs - symbolRecoveryFinishedNs) / 1_000_000.0,
                nativeCarrier = carrier.native,
                plHeaderMs = (headerFinishedNs - carrierFinishedNs) / 1_000_000.0,
                fecMs = (fecFinishedNs - headerFinishedNs) / 1_000_000.0,
            ) else null,
        )
    }

    private fun rootRaisedCosine(samplesPerSymbol: Double, alpha: Double, spanSymbols: Int): DoubleArray {
        val half = max(4, (spanSymbols * samplesPerSymbol / 2.0).toInt())
        val taps = DoubleArray(half * 2 + 1)
        var energy = 0.0
        for (index in taps.indices) {
            val t = (index - half) / samplesPerSymbol
            val value = when {
                abs(t) < 1e-9 -> 1.0 + alpha * (4.0 / PI - 1.0)
                abs(abs(t) - 1.0 / (4.0 * alpha)) < 1e-6 -> {
                    val a = PI / (4.0 * alpha)
                    alpha / sqrt(2.0) *
                        ((1.0 + 2.0 / PI) * sin(a) + (1.0 - 2.0 / PI) * cos(a))
                }
                else -> {
                    val numerator = sin(PI * t * (1.0 - alpha)) +
                        4.0 * alpha * t * cos(PI * t * (1.0 + alpha))
                    val denominator = PI * t * (1.0 - (4.0 * alpha * t) * (4.0 * alpha * t))
                    numerator / denominator
                }
            }
            taps[index] = value
            energy += value * value
        }
        val scale = sqrt(energy)
        for (index in taps.indices) taps[index] /= scale
        return taps
    }

    private const val MAX_RESIDUAL_CFO_HZ = 50_000.0
}
