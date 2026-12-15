package org.pixelstream

import org.junit.Assert.*
import org.junit.Test

class LatestFrameTest {
    @Test fun retainsOnlyNewestPublishedFrameAndMonotonicSequence() {
        val slot = LatestFrame()
        assertNull(slot.snapshot().jpeg)
        slot.publish(byteArrayOf(1, 2))
        val second = slot.publish(byteArrayOf(3))
        assertEquals(2L, second.sequence)
        assertArrayEquals(byteArrayOf(3), slot.snapshot().jpeg)
        slot.clear()
        assertNull(slot.snapshot().jpeg)
        assertEquals(2L, slot.snapshot().sequence)
    }

    @Test fun publishedInputCannotMutateStoredFrame() {
        val slot = LatestFrame()
        val source = byteArrayOf(7)
        slot.publish(source)
        source[0] = 9
        assertArrayEquals(byteArrayOf(7), slot.snapshot().jpeg)
    }
}
