package com.example.crypto

import java.security.SecureRandom

/**
 * Pure-Kotlin RFC 7748 X25519 scalar multiplication using 16-limb radix-2^16
 * arithmetic (TweetNaCl style) with branchless constant-time conditional swap.
 */
object X25519 {
    val BASE_POINT: ByteArray = ByteArray(32).apply { this[0] = 9 }
    private val random = SecureRandom()

    data class KeyPair(
        val privateKey: ByteArray,
        val publicKey: ByteArray,
    )

    fun generateKeyPair(): KeyPair {
        val priv = ByteArray(32)
        random.nextBytes(priv)
        clampScalar(priv)
        val pub = scalarMultBase(priv)
        return KeyPair(priv, pub)
    }

    fun clampScalar(scalar: ByteArray) {
        require(scalar.size == 32) { "X25519 scalar must be 32 bytes" }
        scalar[0] = (scalar[0].toInt() and 248).toByte()
        scalar[31] = (scalar[31].toInt() and 127).toByte()
        scalar[31] = (scalar[31].toInt() or 64).toByte()
    }

    fun scalarMultBase(privateKey: ByteArray): ByteArray = scalarMult(privateKey, BASE_POINT)

    fun scalarMult(privateKey: ByteArray, peerPublicKey: ByteArray): ByteArray {
        require(privateKey.size == 32) { "X25519 private key must be 32 bytes" }
        require(peerPublicKey.size == 32) { "X25519 public key must be 32 bytes" }

        val z = privateKey.copyOf()
        clampScalar(z)

        val x = LongArray(16)
        unpack25519(x, peerPublicKey)
        // RFC 7748 Section 5: mask most significant bit of u-coordinate
        x[15] = x[15] and 0x7FFFL

        return scalarMultExact(z, x)
    }

    private val A24 = longArrayOf(
        0xDB41L, 1L, 0L, 0L, 0L, 0L, 0L, 0L,
        0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L,
    )

    private fun scalarMultExact(z: ByteArray, x1: LongArray): ByteArray {
        val x2 = LongArray(16).apply { this[0] = 1L }
        val z2 = LongArray(16)
        val x3 = x1.copyOf()
        val z3 = LongArray(16).apply { this[0] = 1L }

        val a = LongArray(16)
        val aa = LongArray(16)
        val b = LongArray(16)
        val bb = LongArray(16)
        val e = LongArray(16)
        val c = LongArray(16)
        val d = LongArray(16)
        val da = LongArray(16)
        val cb = LongArray(16)
        val t0 = LongArray(16)
        val t1 = LongArray(16)

        var swap = 0
        for (i in 254 downTo 0) {
            val kt = (z[i ushr 3].toInt() ushr (i and 7)) and 1
            swap = swap xor kt
            cswap(x2, x3, swap)
            cswap(z2, z3, swap)
            swap = kt

            // RFC 7748 Montgomery ladder:
            // A = x_2 + z_2
            add(a, x2, z2)
            // AA = A^2
            mul(aa, a, a)
            // B = x_2 - z_2
            sub(b, x2, z2)
            // BB = B^2
            mul(bb, b, b)
            // E = AA - BB
            sub(e, aa, bb)
            // C = x_3 + z_3
            add(c, x3, z3)
            // D = x_3 - z_3
            sub(d, x3, z3)
            // DA = D * A
            mul(da, d, a)
            // CB = C * B
            mul(cb, c, b)
            // x_3 = (DA + CB)^2
            add(t0, da, cb)
            mul(x3, t0, t0)
            // z_3 = x_1 * (DA - CB)^2
            sub(t0, da, cb)
            mul(t1, t0, t0)
            mul(z3, x1, t1)
            // x_2 = AA * BB
            mul(x2, aa, bb)
            // z_2 = E * (AA + a24 * E)
            mul(t0, e, A24)
            add(t1, aa, t0)
            mul(z2, e, t1)
        }

        cswap(x2, x3, swap)
        cswap(z2, z3, swap)

        val zInv = LongArray(16)
        inv25519(zInv, z2)
        val res = LongArray(16)
        mul(res, x2, zInv)
        val out = ByteArray(32)
        pack25519(out, res)
        return out
    }

    private fun copy(dst: LongArray, src: LongArray) {
        System.arraycopy(src, 0, dst, 0, 16)
    }

    private fun add(out: LongArray, a: LongArray, b: LongArray) {
        for (i in 0 until 16) out[i] = a[i] + b[i]
    }

    private fun sub(out: LongArray, a: LongArray, b: LongArray) {
        for (i in 0 until 16) out[i] = a[i] - b[i]
    }

    private fun cswap(p: LongArray, q: LongArray, b: Int) {
        val mask = -b.toLong()
        for (i in 0 until 16) {
            val t = mask and (p[i] xor q[i])
            p[i] = p[i] xor t
            q[i] = q[i] xor t
        }
    }

    private fun car25519(o: LongArray) {
        for (i in 0 until 16) {
            o[i] += 1L shl 16
            val c = o[i] shr 16
            if (i < 15) {
                o[i + 1] += c - 1
            } else {
                o[0] += 38 * (c - 1)
            }
            o[i] -= c shl 16
        }
    }

    private fun mul(out: LongArray, a: LongArray, b: LongArray) {
        val t = LongArray(31)
        for (i in 0 until 16) {
            for (j in 0 until 16) {
                t[i + j] += a[i] * b[j]
            }
        }
        for (i in 0 until 15) {
            t[i] += 38L * t[i + 16]
        }
        for (i in 0 until 16) {
            out[i] = t[i]
        }
        car25519(out)
        car25519(out)
    }

    private fun inv25519(out: LongArray, input: LongArray) {
        val c = LongArray(16)
        copy(c, input)
        for (a in 253 downTo 0) {
            mul(c, c, c)
            if (a != 2 && a != 4) {
                mul(c, c, input)
            }
        }
        copy(out, c)
    }

    private fun unpack25519(o: LongArray, n: ByteArray) {
        for (i in 0 until 16) {
            o[i] = ((n[2 * i].toInt() and 0xFF) + ((n[2 * i + 1].toInt() and 0xFF) shl 8)).toLong()
        }
        o[15] = o[15] and 0x7FFFL
    }

    private fun pack25519(o: ByteArray, n: LongArray) {
        val m = LongArray(16)
        val t = LongArray(16)
        copy(t, n)
        car25519(t)
        car25519(t)
        car25519(t)
        repeat(2) {
            m[0] = t[0] - 0xFFEDL
            for (i in 1 until 15) {
                m[i] = t[i] - 0xFFFFL - ((m[i - 1] shr 16) and 1L)
                m[i - 1] = m[i - 1] and 0xFFFFL
            }
            m[15] = t[15] - 0x7FFFL - ((m[14] shr 16) and 1L)
            val b = ((m[15] shr 16) and 1L).toInt()
            m[14] = m[14] and 0xFFFFL
            cswap(t, m, 1 - b)
        }
        for (i in 0 until 16) {
            o[2 * i] = (t[i] and 0xFFL).toByte()
            o[2 * i + 1] = ((t[i] ushr 8) and 0xFFL).toByte()
        }
    }
}
