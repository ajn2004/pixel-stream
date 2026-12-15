package org.pixelstream

/** Bounded single-frame mailbox; published arrays are immutable to readers. */
class LatestFrame {
    data class Snapshot(val jpeg: ByteArray?, val sequence: Long)
    @Volatile private var current: Snapshot = Snapshot(null, 0)

    @Synchronized fun publish(jpeg: ByteArray): Snapshot {
        current = Snapshot(jpeg.copyOf(), current.sequence + 1)
        return current
    }
    fun snapshot(): Snapshot = current
    @Synchronized fun clear() { current = Snapshot(null, current.sequence) }
}
