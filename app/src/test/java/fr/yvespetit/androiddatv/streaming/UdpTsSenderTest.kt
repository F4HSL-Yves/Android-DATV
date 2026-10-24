package fr.yvespetit.androiddatv.streaming

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UdpTsSenderTest {
    @Test
    fun `parses IPv4 host names and bracketed IPv6 endpoints`() {
        assertEquals(UdpEndpoint("230.10.0.1", 1234), UdpEndpoint.parse(" 230.10.0.1 : 1234 "))
        assertEquals(UdpEndpoint("pluto.local", 8282), UdpEndpoint.parse("pluto.local:8282"))
        assertEquals(UdpEndpoint("2001:db8::1", 1234), UdpEndpoint.parse("[2001:db8::1]:1234"))
        assertNull(UdpEndpoint.parse("230.10.0.1"))
        assertNull(UdpEndpoint.parse("230.10.0.1:0"))
        assertNull(UdpEndpoint.parse("230.10.0.1:99999"))
        assertNull(UdpEndpoint.parse("2001:db8::1:1234"))
    }

    @Test
    fun `sends one complete TS datagram over loopback`() {
        DatagramSocket(0, InetAddress.getLoopbackAddress()).use { receiver ->
            receiver.soTimeout = 2_000
            val statuses = mutableListOf<UdpSenderStatus>()
            val sender = UdpTsSender(
                endpoint = UdpEndpoint(
                    InetAddress.getLoopbackAddress().hostAddress ?: "127.0.0.1",
                    receiver.localPort,
                ),
                statusHandler = statuses::add,
            )
            val expected = MpegTsMuxer(400_000, 1.5).nextDatagram()

            sender.use {
                it.start()
                it.send(expected)
                val buffer = ByteArray(2_048)
                val received = DatagramPacket(buffer, buffer.size)
                receiver.receive(received)
                assertEquals(MpegTsMuxer.DATAGRAM_SIZE, received.length)
                assertArrayEquals(expected, buffer.copyOf(received.length))
            }

            assertTrue(statuses.any { it.message.startsWith("UDP : prêt") && !it.isError })
            assertTrue(statuses.any { it.message == "UDP : arrêté" && !it.isError })
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun `rejects datagrams that do not contain seven packets`() {
        val sender = UdpTsSender(UdpEndpoint("127.0.0.1", 1234))
        sender.use {
            it.start()
            it.send(ByteArray(188))
        }
    }
}
