package fr.yvespetit.androiddatv.streaming

import java.io.Closeable
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/** Drives the muxer at the exact configured transport rate and forwards each datagram. */
class MpegTsPacedSender(
    private val transportBitrate: Int,
    private val muxer: MpegTsMuxer,
    private val sink: TsDatagramSink,
    private val errorHandler: (Throwable) -> Unit = {},
) : Closeable {
    private val lock = Any()
    private var executor: ScheduledExecutorService? = null
    private var nextDeadlineNanoseconds = 0L

    val intervalNanoseconds: Long = (
        MpegTsMuxer.DATAGRAM_SIZE.toLong() * 8 * 1_000_000_000L + transportBitrate / 2
    ) / transportBitrate

    init {
        require(transportBitrate > 0)
    }

    fun start() = synchronized(lock) {
        if (executor != null) return@synchronized
        muxer.reset()
        sink.start()
        val scheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "datv-ts-pacer").apply { priority = Thread.MAX_PRIORITY }
        }
        executor = scheduler
        nextDeadlineNanoseconds = System.nanoTime()
        scheduleNext(scheduler)
    }

    override fun close() = synchronized(lock) {
        executor?.shutdownNow()
        executor = null
        sink.close()
    }

    private fun scheduleNext(scheduler: ScheduledExecutorService) {
        val delay = synchronized(lock) {
            if (executor !== scheduler) return
            (nextDeadlineNanoseconds - System.nanoTime()).coerceAtLeast(0)
        }
        scheduler.schedule({ emitDueSlots(scheduler) }, delay, TimeUnit.NANOSECONDS)
    }

    private fun emitDueSlots(scheduler: ScheduledExecutorService) {
        try {
            val dueSlots = synchronized(lock) {
                if (executor !== scheduler) return
                val lateness = (System.nanoTime() - nextDeadlineNanoseconds).coerceAtLeast(0)
                (lateness / intervalNanoseconds + 1).toInt()
            }
            if (dueSlots > MAXIMUM_CATCH_UP_SLOTS) {
                throw TransportPacingInterruptedException(
                    "Cadencement TS interrompu pendant ${dueSlots * intervalNanoseconds / 1_000_000} ms."
                )
            }
            repeat(dueSlots) { sink.send(muxer.nextDatagram()) }
            synchronized(lock) {
                if (executor !== scheduler) return
                nextDeadlineNanoseconds += dueSlots * intervalNanoseconds
            }
            scheduleNext(scheduler)
        } catch (error: Throwable) {
            errorHandler(error)
            close()
        }
    }

    class TransportPacingInterruptedException(message: String) : IllegalStateException(message)

    private companion object {
        const val MAXIMUM_CATCH_UP_SLOTS = 4
    }
}
