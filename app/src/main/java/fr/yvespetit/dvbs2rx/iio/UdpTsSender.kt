package fr.yvespetit.dvbs2rx.iio

import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/** Envoie le flux MPEG-TS brut à VLC : 7 paquets de 188 octets par datagramme UDP. */
internal class UdpTsSender(host: String, port: Int) : Closeable {
    private val socket = DatagramSocket().apply {
        connect(InetAddress.getByName(host), port)
        sendBufferSize = 2 * 1024 * 1024
    }
    private val queue = ArrayBlockingQueue<ByteArray>(64)
    private val datagramBytes = ByteArray(7 * 188)
    private val datagram = DatagramPacket(datagramBytes, datagramBytes.size)
    @Volatile private var running = true
    @Volatile var droppedPackets: Long = 0
        private set
    @Volatile var lastError: String? = null
        private set
    @Volatile
    var sentPackets: Long = 0
        private set
    private val worker = Thread({ runSender() }, "dvb-ts-udp").apply {
        isDaemon = true
        start()
    }

    init { require(port in 1..65535) }

    fun send(packets: ByteArray) {
        require(packets.size % 188 == 0) { "TS incomplet" }
        // The IQ thread must never wait for Wi-Fi or the remote VLC socket.
        if (!running || !queue.offer(packets)) droppedPackets += packets.size / 188
    }

    private fun runSender() {
        try {
            while (running || queue.isNotEmpty()) {
                val packets = queue.poll(100, TimeUnit.MILLISECONDS) ?: continue
                sendDatagrams(packets)
            }
        } catch (error: Exception) {
            lastError = error.message ?: error.javaClass.simpleName
            running = false
        }
    }

    private fun sendDatagrams(packets: ByteArray) {
        var offset = 0
        while (offset < packets.size) {
            val length = minOf(datagramBytes.size, packets.size - offset)
            packets.copyInto(datagramBytes, 0, offset, offset + length)
            datagram.length = length
            socket.send(datagram)
            sentPackets += length / 188
            offset += length
        }
    }

    override fun close() {
        running = false
        worker.join(2_000)
        socket.close()
    }
}
