package com.example.crypto

/**
 * Pure-Kotlin RC4-drop1024 stream cipher for Xiaomi Cloud API encryption.
 */
object Rc4 {
    fun cryptDrop1024(key: ByteArray, data: ByteArray): ByteArray {
        require(key.isNotEmpty()) { "RC4 key must not be empty" }
        val s = IntArray(256) { it }
        var j = 0
        for (i in 0 until 256) {
            j = (j + s[i] + (key[i % key.size].toInt() and 0xFF)) and 0xFF
            val tmp = s[i]; s[i] = s[j]; s[j] = tmp
        }
        var i = 0
        j = 0
        // Drop first 1024 bytes per Xiaomi MiIO RC4-drop1024 spec
        repeat(1024) {
            i = (i + 1) and 0xFF
            j = (j + s[i]) and 0xFF
            val tmp = s[i]; s[i] = s[j]; s[j] = tmp
        }
        val out = ByteArray(data.size)
        for (k in data.indices) {
            i = (i + 1) and 0xFF
            j = (j + s[i]) and 0xFF
            val tmp = s[i]; s[i] = s[j]; s[j] = tmp
            val keyByte = s[(s[i] + s[j]) and 0xFF]
            out[k] = (data[k].toInt() xor keyByte).toByte()
        }
        return out
    }
}
