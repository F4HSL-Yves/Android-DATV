package fr.yvespetit.dvbs2rx.iio

import java.io.Closeable

/** Pont vers le récepteur GPL-3.0 de F5OEO/tezuka_fw, compilé pour ARM64 Android. */
internal class NativeZynqRx(
    sampleRateHz: Double,
    symbolRateHz: Double,
    rollOff: Double = 0.20,
) : Closeable {
    companion object {
        init { System.loadLibrary("zynqrx_android") }
    }

    data class Stats(
        val framesSeen: Long,
        val framesOk: Long,
        val framesBad: Long,
        val packets: Long,
        val state: Int,
        val modcod: Int,
        val tsLocked: Boolean,
        val bchBad: Long,
        val queuedPackets: Long,
        val droppedPackets: Long,
        val framesDropped: Long,
        val merDb: Float?,
        val rollOff: Float,
        val rollOffSource: Int,
        val carrierOffsetHz: Double,
        val ldpcIterationsAvg: Float,
        val preFecBer: Float,
        val crcErrors: Long,
        /** bit 0 carrier phase tracked, 1 PL frames found, 2 FEC delivering, 3 pilots. */
        val lockFlags: Int,
        val framesDummy: Long,
    )

    private var handle: Long = createNative(sampleRateHz, symbolRateHz, rollOff)

    fun feed(iq: ByteArray, byteCount: Int, bytesPerSample: Int, littleEndian: Boolean) {
        check(handle != 0L)
        feedNative(handle, iq, byteCount, bytesPerSample, littleEndian)
    }

    /** Paquets TS concaténés par multiples de 188 octets. */
    fun pollPackets(): ByteArray {
        check(handle != 0L)
        return pollPacketsNative(handle)
    }

    fun stats(): Stats {
        check(handle != 0L)
        val values = statsNative(handle)
        return Stats(
            framesSeen = values[0],
            framesOk = values[1],
            framesBad = values[2],
            packets = values[3],
            state = values[4].toInt(),
            modcod = values[5].toInt(),
            tsLocked = values[6] != 0L,
            bchBad = values[7],
            queuedPackets = values[8],
            droppedPackets = values[9],
            framesDropped = values[10],
            merDb = Float.fromBits(values[11].toInt()).takeIf {
                values[6] != 0L && it.isFinite()
            },
            rollOff = Float.fromBits(values[12].toInt()),
            rollOffSource = values[13].toInt(),
            carrierOffsetHz = Double.fromBits(values[14]),
            ldpcIterationsAvg = Float.fromBits(values[15].toInt()),
            preFecBer = Float.fromBits(values[16].toInt()),
            crcErrors = values[17],
            lockFlags = values[18].toInt(),
            framesDummy = values[19],
        )
    }

    fun summary(): String {
        check(handle != 0L)
        return summaryNative(handle)
    }

    /** Matched filter roll-off; zynqrx reacquires the signal with it. */
    fun setRollOff(rollOff: Double) {
        check(handle != 0L)
        setRollOffNative(handle, rollOff)
    }

    /** Forget the signal and search the carrier again (same effect as a retune). */
    fun reset() {
        check(handle != 0L)
        resetNative(handle)
    }

    override fun close() {
        if (handle != 0L) {
            closeNative(handle)
            handle = 0L
        }
    }

    private external fun createNative(sampleRateHz: Double, symbolRateHz: Double, rollOff: Double): Long
    private external fun feedNative(handle: Long, iq: ByteArray, byteCount: Int, bytesPerSample: Int, littleEndian: Boolean)
    private external fun pollPacketsNative(handle: Long): ByteArray
    private external fun statsNative(handle: Long): LongArray
    private external fun summaryNative(handle: Long): String
    private external fun setRollOffNative(handle: Long, rollOff: Double)
    private external fun resetNative(handle: Long)
    private external fun closeNative(handle: Long)
}
