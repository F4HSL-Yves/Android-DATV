package fr.yvespetit.dvbs2rx.iio

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.TreeMap

/** Décodeurs QPSK parallèles, avec restitution des fenêtres dans l'ordre IQ. */
internal class QpskAnalysisWorker(
    workerCount: Int = 1,
    private val analyzer: (ByteArray, Double) -> ConstellationFrame?,
) : AutoCloseable {
    init { require(workerCount > 0) }

    private data class Input(
        val iq: ByteArray,
        val symbolRate: Double,
        val startSample: Long,
        val sequence: Long,
    )

    data class Result(
        val frame: ConstellationFrame?,
        val elapsedMs: Double,
        val startSample: Long,
        val sequence: Long,
        val error: Exception? = null,
    )

    private val running = AtomicBoolean(true)
    private val pending = ArrayBlockingQueue<Input>(workerCount)
    private val completed = ConcurrentLinkedQueue<Result>()
    private val ordered = TreeMap<Long, Result>()
    private var submittedSequence = 0L
    private var deliveredSequence = 0L
    private val threads = List(workerCount) { workerIndex -> Thread({
        while (running.get()) {
            val input = try {
                pending.poll(100, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                break
            } ?: continue
            val startedNs = System.nanoTime()
            val result = try {
                Result(analyzer(input.iq, input.symbolRate),
                    (System.nanoTime() - startedNs) / 1_000_000.0,
                    input.startSample, input.sequence)
            } catch (error: Exception) {
                Result(null, (System.nanoTime() - startedNs) / 1_000_000.0,
                    input.startSample, input.sequence, error)
            }
            completed.offer(result)
            if (result.error != null) {
                running.set(false)
                break
            }
        }
    }, "dvbs2-qpsk-$workerIndex").apply {
        isDaemon = true
        start()
    } }

    /** false : la file est pleine ; le bloc courant n'a pas été analysé. */
    fun submit(iq: ByteArray, byteCount: Int, symbolRate: Double, startSample: Long = 0L): Boolean {
        require(byteCount in 0..iq.size)
        // Un seul producteur : si la place manque maintenant, créer une copie
        // du gros bloc IQ ne servirait à rien.
        if (!running.get() || pending.remainingCapacity() == 0) return false
        val accepted = pending.offer(Input(
            iq.copyOf(byteCount), symbolRate, startSample, submittedSequence,
        ))
        if (accepted) submittedSequence++
        return accepted
    }

    fun poll(): Result? {
        while (true) {
            val result = completed.poll() ?: break
            ordered[result.sequence] = result
        }
        val next = ordered.remove(deliveredSequence) ?: return null
        deliveredSequence++
        return next
    }

    override fun close() {
        running.set(false)
        pending.clear()
        threads.forEach(Thread::interrupt)
        threads.forEach { it.join(1_000) }
    }
}
