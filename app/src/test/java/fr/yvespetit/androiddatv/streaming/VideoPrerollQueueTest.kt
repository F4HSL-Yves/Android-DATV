package fr.yvespetit.androiddatv.streaming

import org.junit.Assert.*
import org.junit.Test

class VideoPrerollQueueTest {
    private fun frame(index: Int,bytes: Int = 1000) = ReceivedVideoAccessUnit(
        annexB = ByteArray(bytes), ptsMicroseconds = index * 1_000_000L / 60,codec = "HEVC")
    @Test fun `60 fps reserve retains key picture while waiting for audio clock`() {
        val queue = VideoPrerollQueue()
        repeat(360) { index ->
            val frame = frame(index)
            assertTrue(queue.canAppend(frame))
            queue.addLast(frame)
        }
        assertEquals(360,queue.size)
        assertEquals(0L,queue.first().ptsMicroseconds)
        assertEquals(360000L,queue.byteCount)
    }
    @Test fun `reserve remains bounded by duration and compressed memory`() {
        val queue = VideoPrerollQueue()
        queue.addLast(frame(0))
        assertFalse(queue.canAppend(frame(601)))
        assertFalse(queue.canAppend(frame(1,32*1024*1024)))
        assertEquals(1000L,queue.byteCount)
        queue.removeFirst()
        assertEquals(0L,queue.byteCount)
        queue.addLast(frame(1))
        queue.clear()
        assertEquals(0,queue.size)
        assertEquals(0L,queue.byteCount)
    }
    @Test fun `timestamp free streams are also bounded`() {
        val queue = VideoPrerollQueue()
        val unit = ReceivedVideoAccessUnit(ByteArray(1),null,"HEVC")
        repeat(1200) { assertTrue(queue.canAppend(unit)); queue.addLast(unit) }
        assertFalse(queue.canAppend(unit))
    }
}
