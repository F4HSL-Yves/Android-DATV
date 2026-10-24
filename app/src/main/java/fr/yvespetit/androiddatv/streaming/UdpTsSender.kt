package fr.yvespetit.androiddatv.streaming

import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress

data class UdpEndpoint(val host: String, val port: Int) {
    init {
        require(host.isNotBlank()) { "L’hôte UDP est vide." }
        require(port in 1..65_535) { "Le port UDP est hors limites." }
    }

    override fun toString(): String = if (':' in host) "[$host]:$port" else "$host:$port"

    companion object {
        fun parse(value: String): UdpEndpoint? {
            val text = value.trim()
            if (text.isEmpty()) return null
            val host: String
            val portText: String
            if (text.startsWith("[")) {
                val closingBracket = text.indexOf(']')
                if (closingBracket <= 1 || closingBracket + 1 >= text.length || text[closingBracket + 1] != ':') {
                    return null
                }
                host = text.substring(1, closingBracket).trim()
                portText = text.substring(closingBracket + 2).trim()
            } else {
                val separator = text.lastIndexOf(':')
                if (separator <= 0 || separator == text.lastIndex) return null
                host = text.substring(0, separator).trim()
                portText = text.substring(separator + 1).trim()
                if (':' in host) return null
            }
            val port = portText.toIntOrNull() ?: return null
            return runCatching { UdpEndpoint(host, port) }.getOrNull()
        }
    }
}

data class UdpSenderStatus(
    val message: String,
    val isError: Boolean = false,
)

interface TsDatagramSink : Closeable {
    fun start()
    fun send(datagram: ByteArray)
}

class UdpTsSender(
    private val endpoint: UdpEndpoint,
    private val statusHandler: (UdpSenderStatus) -> Unit = {},
) : TsDatagramSink {
    private val lock = Any()
    private var socket: DatagramSocket? = null
    private var destinationAddress: InetAddress? = null

    override fun start() = synchronized(lock) {
        if (socket != null) return@synchronized
        try {
            statusHandler(UdpSenderStatus("UDP : préparation"))
            val address = InetAddress.getByName(endpoint.host)
            val newSocket = DatagramSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(0))
            }
            destinationAddress = address
            socket = newSocket
            statusHandler(UdpSenderStatus("UDP : prêt — $endpoint"))
        } catch (error: Exception) {
            socket?.close()
            socket = null
            destinationAddress = null
            statusHandler(UdpSenderStatus("UDP erreur : ${error.message ?: error.javaClass.simpleName}", true))
            throw error
        }
    }

    override fun send(datagram: ByteArray) = synchronized(lock) {
        require(datagram.size == MpegTsMuxer.DATAGRAM_SIZE) {
            "Un datagramme DATV doit contenir exactement ${MpegTsMuxer.DATAGRAM_SIZE} octets."
        }
        val activeSocket = checkNotNull(socket) { "L’émetteur UDP n’est pas démarré." }
        val address = checkNotNull(destinationAddress)
        try {
            activeSocket.send(DatagramPacket(datagram, datagram.size, address, endpoint.port))
        } catch (error: Exception) {
            statusHandler(UdpSenderStatus("UDP envoi : ${error.message ?: error.javaClass.simpleName}", true))
            throw error
        }
    }

    override fun close() = synchronized(lock) {
        socket?.close()
        socket = null
        destinationAddress = null
        statusHandler(UdpSenderStatus("UDP : arrêté"))
    }
}
