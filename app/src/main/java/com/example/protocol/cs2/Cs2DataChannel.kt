package com.example.protocol.cs2

/**
 * Sequence-reordering buffer for a CS2 DRW channel (uint16 wrap-safe).
 * Uses dropOldestOnFull = true on media channels so weak 32-bit TVs never build latency.
 */
class Cs2DataChannel<T>(
    private val maxBufferedPackets: Int = 64,
    private val dropOldestOnFull: Boolean = true,
) {
    private val pending = LinkedHashMap<Int, T>()
    private var nextExpectedSeq: Int? = null
    private var droppedCount: Long = 0L

    val droppedPackets: Long
        get() = droppedCount

    @Synchronized
    fun push(seq: Int, payload: T): List<T> {
        val normSeq = seq and 0xFFFF
        val ready = ArrayList<T>()

        val expected = nextExpectedSeq
        if (expected == null) {
            nextExpectedSeq = (normSeq + 1) and 0xFFFF
            ready.add(payload)
            return ready
        }

        val delta = seqDelta(normSeq, expected)
        if (delta < 0) {
            // Duplicate or already-delivered packet
            return emptyList()
        }
        if (delta == 0) {
            ready.add(payload)
            var cur = (expected + 1) and 0xFFFF
            while (pending.containsKey(cur)) {
                val nextItem = pending.remove(cur)
                if (nextItem != null) ready.add(nextItem)
                cur = (cur + 1) and 0xFFFF
            }
            nextExpectedSeq = cur
            return ready
        }

        // Out-of-order future packet
        if (pending.size >= maxBufferedPackets) {
            if (!dropOldestOnFull) {
                return emptyList()
            }
            // Jump forward to the oldest queued packet to shed latency on slow decoders
            val lowestQueued = pending.keys.minByOrNull { seqDelta(it, expected) }
            if (lowestQueued != null) {
                droppedCount++
                var cur: Int = lowestQueued
                while (pending.containsKey(cur)) {
                    val item = pending.remove(cur)
                    if (item != null) ready.add(item)
                    cur = (cur + 1) and 0xFFFF
                }
                nextExpectedSeq = cur
            }
        }

        pending[normSeq] = payload
        return ready
    }

    @Synchronized
    fun reset() {
        pending.clear()
        nextExpectedSeq = null
        droppedCount = 0L
    }

    companion object {
        /** Signed shortest distance (a - b) modulo 65536 in range [-32768, 32767]. */
        fun seqDelta(a: Int, b: Int): Int {
            var d = (a and 0xFFFF) - (b and 0xFFFF)
            if (d > 32767) d -= 65536
            if (d < -32768) d += 65536
            return d
        }
    }
}
