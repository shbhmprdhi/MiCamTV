package com.example.crypto

/**
 * Pure-Kotlin HSalsa20 (NaCl crypto_core_hsalsa20 / crypto_box_beforenm).
 * Derives the 32-byte MISS session key from an X25519 shared secret with a 16-byte zero nonce.
 */
object HSalsa20 {
    private val SIGMA = byteArrayOf(
        'e'.code.toByte(), 'x'.code.toByte(), 'p'.code.toByte(), 'a'.code.toByte(),
        'n'.code.toByte(), 'd'.code.toByte(), ' '.code.toByte(), '3'.code.toByte(),
        '2'.code.toByte(), '-'.code.toByte(), 'b'.code.toByte(), 'y'.code.toByte(),
        't'.code.toByte(), 'e'.code.toByte(), ' '.code.toByte(), 'k'.code.toByte(),
    )
    private val ZERO_NONCE = ByteArray(16)

    fun deriveSessionKey(sharedSecret32: ByteArray): ByteArray =
        core(ZERO_NONCE, sharedSecret32, SIGMA)

    fun core(input16: ByteArray, key32: ByteArray, constant16: ByteArray = SIGMA): ByteArray {
        require(input16.size == 16) { "HSalsa20 input must be 16 bytes" }
        require(key32.size == 32) { "HSalsa20 key must be 32 bytes" }
        require(constant16.size == 16) { "HSalsa20 constant must be 16 bytes" }

        val w = IntArray(16)
        val x = IntArray(16)
        val y = IntArray(16)
        val t = IntArray(4)

        w[0] = loadLe32(constant16, 0)
        w[5] = loadLe32(constant16, 4)
        w[10] = loadLe32(constant16, 8)
        w[15] = loadLe32(constant16, 12)

        for (i in 0 until 4) {
            w[i + 1] = loadLe32(key32, i * 4)
            w[i + 11] = loadLe32(key32, 16 + i * 4)
            w[i + 6] = loadLe32(input16, i * 4)
        }

        System.arraycopy(w, 0, x, 0, 16)
        repeat(20) {
            for (i in 0 until 4) {
                for (m in 0 until 4) {
                    t[m] = x[(5 * i + 4 * m) and 15]
                }
                t[1] = t[1] xor rotl(t[0] + t[3], 7)
                t[2] = t[2] xor rotl(t[1] + t[0], 9)
                t[3] = t[3] xor rotl(t[2] + t[1], 13)
                t[0] = t[0] xor rotl(t[3] + t[2], 18)
                for (m in 0 until 4) {
                    y[4 * i + ((i + m) and 3)] = t[m]
                }
            }
            System.arraycopy(y, 0, x, 0, 16)
        }

        val out = ByteArray(32)
        storeLe32(out, 0, x[0])
        storeLe32(out, 4, x[5])
        storeLe32(out, 8, x[10])
        storeLe32(out, 12, x[15])
        storeLe32(out, 16, x[6])
        storeLe32(out, 20, x[7])
        storeLe32(out, 24, x[8])
        storeLe32(out, 28, x[9])
        return out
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
