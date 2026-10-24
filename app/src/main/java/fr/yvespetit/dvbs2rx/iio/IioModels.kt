package fr.yvespetit.dvbs2rx.iio

data class IiodVersion(
    val major: Int,
    val minor: Int,
    val gitTag: String,
) {
    override fun toString(): String = "$major.$minor ($gitTag)"
}

data class IioChannel(
    val id: String,
    val name: String?,
    val output: Boolean,
    val deviceIndex: Int,
    val scanIndex: Int? = null,
    val storageBits: Int? = null,
    val littleEndian: Boolean = true,
)

data class IioDevice(
    val id: String,
    val name: String?,
    val channels: List<IioChannel>,
)

data class IioContext(
    val description: String?,
    val version: IiodVersion,
    val devices: List<IioDevice>,
)

data class RxSettings(
    val frequencyHz: Long,
    val sampleRateHz: Long,
    val bandwidthHz: Long,
    // L'AGC lent évite de saturer l'ADC sur une descente LNB amplifiée. Le
    // gain manuel reste disponible en construisant explicitement RxSettings.
    val gainMode: String = "slow_attack",
    val gainDb: Double = 60.0,
    val sampleFormat: IqSampleFormat = IqSampleFormat.CS16,
)

enum class IqSampleFormat(val label: String, val bytesPerComplexSample: Int) {
    CS16("CS16 standard", 4),
    TEZUKA_CS8("CS8 Tezuka", 2),
}

enum class RxEngine(val label: String) {
    EXPERIMENTAL("Chaîne actuelle"),
    ZYNQRX("zynqrx natif"),
}

data class IqBenchmark(
    val sampleFormat: IqSampleFormat,
    val configuredSampleRateHz: Long,
    val elapsedSeconds: Double,
    val bytesReceived: Long,
    val complexSamples: Long,
    val megabytesPerSecond: Double,
    val megaSamplesPerSecond: Double,
    val rmsPercent: Double,
    val peakPercent: Double,
)

data class SpectrumFrame(
    val binsDb: FloatArray,
    val centerFrequencyHz: Long,
    val sampleRateHz: Long,
    val megaSamplesPerSecond: Double,
    val noiseFloorDb: Float,
    val peakAboveNoiseDb: Float,
    val detectedSignal: DetectedSignal?,
    val constellation: ConstellationFrame? = null,
    val lastQuickAnalysisMs: Double? = null,
    val lastFullAnalysisMs: Double? = null,
    val lastFullStageTiming: QpskStageTiming? = null,
    val verifiedBbFrames: Long = 0,
    val verifiedTsPackets: Long = 0,
    val lastVerifiedFrameAgeSeconds: Double? = null,
    val lastFullDecodedFrames: Int = 0,
    val tsActivePids: Int = 0,
    val tsContinuityErrors: Long = 0,
    val tsBoundaryContinuityErrors: Long = 0,
    val tsInternalContinuityErrors: Long = 0,
    val tsNullPackets: Long = 0,
    val tsTransportErrors: Long = 0,
    val qpskAnalyzedBlocks: Long = 0,
    val qpskSkippedBlocks: Long = 0,
    val qpskTrackedBlocks: Long = 0,
    val receptionDiagnostics: FrameReceptionStats = FrameReceptionStats(),
    val nativeSummary: String? = null,
    val nativeMerDb: Float? = null,
    val nativeDroppedPackets: Long = 0,
    val nativeFramesSeen: Long = 0,
    val nativeFramesBad: Long = 0,
    val nativeFramesDropped: Long = 0,
    val programSummary: String? = null,
    val udpTarget: String? = null,
    val udpSentPackets: Long = 0,
    val udpDroppedPackets: Long = 0,
    val udpError: String? = null,
    val nativeReadMsPerBlock: Double = 0.0,
    val nativeFeedMsPerBlock: Double = 0.0,
    val nativePostMsPerBlock: Double = 0.0,
    /** Décimation du DDC FPGA du Pluto ; null quand le Pluto fournit le débit AD9361 brut. */
    val fpgaDecimation: Int? = null,
    val nativeModcod: Int = -1,
    /** Roll-off of the zynqrx matched filter, or the one signalled in the BBHEADER (source 2). */
    val nativeRollOff: Float = 0f,
    /** 0 assumed, 1 measured from the spectrum, 2 signalled in the stream. */
    val nativeRollOffSource: Int = 0,
    /** Carrier offset from the centre of the input estimated by zynqrx. */
    val nativeCarrierOffsetHz: Double = 0.0,
    /** Carrier searches restarted by the no-frame watchdog during this session. */
    val nativeSearchRestarts: Int = 0,
    /** Failure causes: BCH failures among bad frames, user packet CRC errors, LDPC effort, pre-FEC BER. */
    val nativeBchBad: Long = 0,
    val nativeCrcErrors: Long = 0,
    val nativeLdpcIterationsAvg: Float = 0f,
    val nativePreFecBer: Float = -1f,
    val nativeLockFlags: Int = 0,
)

data class FrameReceptionStats(
    val noSofWindows: Long = 0,
    val noCompleteFecWindows: Long = 0,
    val attemptedFrames: Long = 0,
    val validFrames: Long = 0,
    val ldpcFailures: Long = 0,
    val ldpcNotAttempted: Long = 0,
    val ldpcNotConverged: Long = 0,
    val ldpcStoppedAt12: Long = 0,
    val ldpcRan30: Long = 0,
    val bchFailures: Long = 0,
    val bbHeaderFailures: Long = 0,
    val missingFrames: Long = 0,
    val missingInSkippedWindows: Long = 0,
) {
    val missingElsewhere: Long get() = missingFrames - missingInSkippedWindows
}

data class DetectedSignal(
    val centerFrequencyHz: Double,
    val bandwidthHz: Double,
    val estimatedSymbolRate: Double,
    val snrDb: Float,
)

data class ConstellationFrame(
    /** Points I/Q normalisés, entrelacés I0,Q0,I1,Q1… */
    val points: FloatArray,
    val frequencyOffsetHz: Double,
    val merDb: Double,
    val symbolRate: Double,
    val plHeader: PlHeaderInfo? = null,
    val fecFrame: FecFrameInfo? = null,
    /** PLFRAMEs distinctes décodées dans le même bloc IQ. */
    val fecFrames: List<FecFrameInfo> = emptyList(),
    val stageTiming: QpskStageTiming? = null,
    val usedFrequencyHint: Boolean = false,
)

data class QpskStageTiming(
    val coarseCorrectionMs: Double,
    val matchedFilterMs: Double,
    val nativeFilter: Boolean = false,
    val clockSearchMs: Double,
    val frameAnalysisMs: Double,
    val frameTiming: QpskFrameTiming? = null,
)

data class QpskFrameTiming(
    val symbolRecoveryMs: Double,
    val nativeTiming: Boolean = false,
    val carrierAndMerMs: Double,
    val nativeCarrier: Boolean = false,
    val plHeaderMs: Double,
    val fecMs: Double,
)

data class PlHeaderInfo(
    val symbolIndex: Int,
    val sofCorrelation: Double,
    val modcod: Int,
    val shortFrame: Boolean,
    val pilots: Boolean,
    val bitErrors: Int,
    val frameLengthSymbols: Int?,
    val adjacentSofCorrelation: Double?,
    val adjacentSofSymbolIndex: Int?,
    val adjacentSofPhaseRadians: Double?,
    val sofPhaseRadians: Double,
)

data class FecFrameInfo(
    /** LLR positifs pour un bit 0, négatifs pour un bit 1. */
    val llr: FloatArray,
    val frameStartSymbol: Int,
    val meanAbsoluteLlr: Double,
    val hardOneBits: Int,
    val ldpcFailedChecks: Int? = null,
    val ldpcTotalChecks: Int? = null,
    val ldpcMapping: String? = null,
    val ldpcDecodedFailedChecks: Int? = null,
    val ldpcIterations: Int? = null,
    val ldpcConverged: Boolean = false,
    val bchFailedRemainderBits: Int? = null,
    val bchValid: Boolean = false,
    val bbFrame: BbFrameInfo? = null,
    val mappingMs: Double? = null,
    val ldpcDecodeMs: Double? = null,
    val ldpcBackend: String? = null,
    val totalExtractMs: Double? = null,
)

data class BbFrameInfo(
    val crcValid: Boolean,
    val streamType: String,
    val singleInputStream: Boolean,
    val constantCoding: Boolean,
    val inputStreamIdentifier: Int?,
    val issy: Boolean,
    val nullPacketDeletion: Boolean,
    val rollOff: String,
    val userPacketLengthBits: Int,
    val dataFieldLengthBits: Int,
    val syncByte: Int,
    val syncDistanceBits: Int,
    val completeTsPackets: Int = 0,
    val verifiedTsPacketCrcs: Int = 0,
    /** Paquets de 188 octets avec l'octet de synchronisation 0x47 rétabli. */
    val tsPackets: List<ByteArray> = emptyList(),
)

