package com.example.crypto

/**
 * Pure-Kotlin RFC 8439 ChaCha20 stream cipher.
 * Matches MISS 3.2.7.0 wire format: 12-byte IV [0, 0, 0, 0, nonce0..nonce7], initialCounter = 0.
 */
object ChaCha20 {
    private const val C0 = 0x61707865
    private const val C1 = 0x3320646e
    private const val C2 = 0x79622d32
    private const val C3 = 0x6b206574

    fun process(
        key: ByteArray,
        nonce12: ByteArray,
        initialCounter: Int = 0,
        input: ByteArray,
    ): ByteArray {
        require(key.size == 32) { "ChaCha20 key must be 32 bytes" }
        require(nonce12.size == 12) { "ChaCha20 nonce must be 12 bytes" }

        val output = ByteArray(input.size)
        val state = IntArray(16)
        val working = IntArray(16)
        val block = ByteArray(64)

        state[0] = C0
        state[1] = C1
        state[2] = C2
        state[3] = C3
        for (i in 0 until 8) {
            state[4 + i] = loadLe32(key, i * 4)
        }
        state[13] = loadLe32(nonce12, 0)
        state[14] = loadLe32(nonce12, 4)
        state[15] = loadLe32(nonce12, 8)

        var counter = initialCounter
        var offset = 0
        while (offset < input.size) {
            state[12] = counter
            System.arraycopy(state, 0, working, 0, 16)
            repeat(10) {
                quarterRound(working, 0, 4, 8, 12)
                quarterRound(working, 1, 5, 9, 13)
                quarterRound(working, 2, 6, 10, 14)
                quarterRound(working, 3, 7, 11, 15)
                quarterRound(working, 0, 5, 10, 15)
                quarterRound(working, 1, 6, 11, 12)
                quarterRound(working, 2, 7, 8, 13)
                quarterRound(working, 3, 4, 9, 14)
            }
            for (i in 0 until 16) {
                storeLe32(block, i * 4, working[i] + state[i])
            }
            val chunk = minOf(64, input.size - offset)
            for (i in 0 until chunk) {
                output[offset + i] = (input[offset + i].toInt() xor block[i].toInt()).toByte()
            }
            offset += chunk
            counter++
        }
        return output
    }

    fun buildMissIv(nonce8: ByteArray): ByteArray {
        require(nonce8.size == 8) { "MISS nonce prefix must be 8 bytes" }
        val iv = ByteArray(12)
        System.arraycopy(nonce8, 0, iv, 4, 8)
        return iv
    }

    private fun quarterRound(x: IntArray, a: Int, b: Int, c: Int, d: Int) {
        x[a] += x[b]; x[d] = rotl(x[d] xor x[a], 16)
        x[c] += x[d]; x[b] = rotl(x[b] xor x[c], 12)
        x[a] += x[b]; x[d] = rotl(x[d] xor x[a], 8)
        x[c] += x[d]; x[b] = rotl(x[b] xor x[c], 7)
    }

    private fun rotl(v: Int, bits: Int): Int = (v shl bits) or (v ushr (32 - bits))

    private fun loadLe32(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or
            ((b[off + 3].toInt() and 0xFF) shl 24)

    private fun storeLe32(b: ByteArray, off: Int, v: Int) {
        b[off] = (v and 0xFF).toByte()
        b[off + 1] = ((v ushr 8) and 0xFF).toByte()
        b[off + 2] = ((v ushr 16) and 0xFF).toByte()
        b[off + 3] = ((v ushr 24) and 0xFF).toByte()
    }
}
