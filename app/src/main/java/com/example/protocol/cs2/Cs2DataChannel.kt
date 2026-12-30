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

/**
 * Byte-stream CS2 DRW channel that reassembles `[BE32 frameSize][frameBytes]` frames (max 4 MiB)
 * across split TCP reads or reordered UDP chunks.
 *
 * Uses `dropOldestOnFull = true` on `CH_MEDIA_RX` (ch=2) so slow decoding never stalls socket reads.
 */
class Cs2StreamChannel(
    private val maxQueuedFrames: Int = 64,
    private val dropOldestOnFull: Boolean = true,
) {
    private val lock = Object()
    private val reorder = Cs2DataChannel<ByteArray>(maxBufferedPackets = 96, dropOldestOnFull = dropOldestOnFull)
    private val frameQueue = ArrayDeque<ByteArray>()

    private var rolling = ByteArray(0)
    private var closed = false
    private var droppedFrameCount = 0L

    val droppedFrames: Long
        get() = synchronized(lock) { droppedFrameCount }

    fun push(chunk: ByteArray) {
        if (chunk.isEmpty()) return
        synchronized(lock) {
            if (closed) return
            appendAndExtractLocked(chunk)
            lock.notifyAll()
        }
    }

    fun pushSeq(seq: Int, chunk: ByteArray) {
        if (chunk.isEmpty()) return
        val ordered = reorder.push(seq, chunk)
        if (ordered.isEmpty()) return
        synchronized(lock) {
            if (closed) return
            for (part in ordered) {
                appendAndExtractLocked(part)
            }
            lock.notifyAll()
        }
    }

    fun pollFrame(timeoutMs: Long): ByteArray? {
        val deadline = System.currentTimeMillis() + timeoutMs.coerceAtLeast(0L)
        synchronized(lock) {
            while (frameQueue.isEmpty() && !closed) {
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0L) return null
                runCatching { lock.wait(remaining) }
            }
            return frameQueue.removeFirstOrNull()
        }
    }

    fun close() {
        synchronized(lock) {
            closed = true
            frameQueue.clear()
            rolling = ByteArray(0)
            reorder.reset()
            lock.notifyAll()
        }
    }

    fun reset() {
        synchronized(lock) {
            closed = false
            frameQueue.clear()
            rolling = ByteArray(0)
            reorder.reset()
            droppedFrameCount = 0L
            lock.notifyAll()
        }
    }

    private fun appendAndExtractLocked(chunk: ByteArray) {
        val combined = ByteArray(rolling.size + chunk.size)
        if (rolling.isNotEmpty()) {
            System.arraycopy(rolling, 0, combined, 0, rolling.size)
        }
        System.arraycopy(chunk, 0, combined, rolling.size, chunk.size)

        var offset = 0
        while (combined.size - offset >= 4) {
            val frameLen = Cs2Framing.readBe32(combined, offset)
            if (frameLen <= 0 || frameLen > MAX_FRAME_BYTES) {
                // Corrupt stream framing: drop buffered bytes to avoid unbounded growth
                offset = combined.size
                break
            }
            if (combined.size - offset < 4 + frameLen) {
                break
            }
            val frame = combined.copyOfRange(offset + 4, offset + 4 + frameLen)
            offset += 4 + frameLen
            enqueueFrameLocked(frame)
        }
        rolling = if (offset < combined.size) {
            combined.copyOfRange(offset, combined.size)
        } else {
            ByteArray(0)
        }
    }

    private fun enqueueFrameLocked(frame: ByteArray) {
        if (frameQueue.size >= maxQueuedFrames) {
            if (!dropOldestOnFull) return
            frameQueue.removeFirstOrNull()
            droppedFrameCount++
        }
        frameQueue.addLast(frame)
    }

    companion object {
        const val MAX_FRAME_BYTES = 4 * 1024 * 1024
    }
}
