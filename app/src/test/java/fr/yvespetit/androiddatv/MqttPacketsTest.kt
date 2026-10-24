package fr.yvespetit.androiddatv

import java.io.ByteArrayInputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MqttPacketsTest {
    @Test
    fun `encodes and decodes all MQTT remaining length boundaries`() {
        listOf(0, 1, 127, 128, 16_383, 16_384, 268_435_455).forEach { length ->
            val encoded = MqttPackets.encodeRemainingLength(length)
            assertEquals(length, MqttPackets.readRemainingLength(ByteArrayInputStream(encoded)))
        }
    }

    @Test
    fun `builds a clean MQTT 3 1 1 connect packet`() {
        val packet = MqttPackets.connectPacket("android-datv-test")

        assertEquals(0x10, packet.first().toInt() and 0xFF)
        assertTrue(
            packet.toList().windowed(4).any {
                it == listOf(0x4D.toByte(), 0x51.toByte(), 0x54.toByte(), 0x54.toByte())
            },
        )
        assertEquals(0x04, packet[8].toInt() and 0xFF)
        assertEquals(0x02, packet[9].toInt() and 0xFF)
    }

    @Test
    fun `builds a qos zero subscription and decodes a publish`() {
        val topic = "dt/pluto/F4HSL/tx/dvbs2/ts/bitrate"
        val subscribe = MqttPackets.subscribePacket(listOf(topic), identifier = 7)
        assertEquals(0x82, subscribe.first().toInt() and 0xFF)

        val topicBytes = topic.encodeToByteArray()
        val body = byteArrayOf((topicBytes.size ushr 8).toByte(), topicBytes.size.toByte()) +
            topicBytes + "413666".encodeToByteArray()
        val publish = MqttPackets.decodePublish(flags = 0, body = body)

        assertEquals(topic, publish?.topic)
        assertArrayEquals("413666".encodeToByteArray(), publish?.payload)
    }

    @Test
    fun `skips the packet identifier for qos one publishes`() {
        val topic = "dt/longmynd/mer"
        val topicBytes = topic.encodeToByteArray()
        val body = byteArrayOf(0, topicBytes.size.toByte()) + topicBytes + byteArrayOf(0, 9) + "8.5".encodeToByteArray()

        val publish = MqttPackets.decodePublish(flags = 0b0010, body = body)

        assertEquals("8.5", publish?.payload?.decodeToString())
    }

    @Test
    fun `builds a qos zero command publish`() {
        val topic = "cmd/pluto/F4HSL/tx/dvbs2/sr"
        val packet = MqttPackets.publishPacket(topic, "250000")

        assertEquals(0x30, packet.first().toInt() and 0xFF)
        val bodyOffset = 1 + MqttPackets.encodeRemainingLength(packet.size - 2).size
        val decoded = MqttPackets.decodePublish(flags = 0, body = packet.copyOfRange(bodyOffset, packet.size))
        assertEquals(topic, decoded?.topic)
        assertEquals("250000", decoded?.payload?.decodeToString())
    }
}
