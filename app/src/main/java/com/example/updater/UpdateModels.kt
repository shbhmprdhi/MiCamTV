package com.example.updater

import kotlinx.serialization.Serializable
import java.io.InputStream
import java.security.MessageDigest

@Serializable
data class UpdateManifest(
    val versionCode: Int,
    val versionName: String,
    val apkUrl: String,
    val sha256: String,
    val releaseNotes: String = "",
)

object UpdateEvaluator {
    /**
     * Strictly decides whether remote manifest is a newer release than the installed app.
     * Prefers versionCode; falls back to Semver comparison only when versionCode values tie.
     * Never allows downgrades.
     */
    fun isNewer(
        installedVersionCode: Int,
        installedVersionName: String,
        remote: UpdateManifest,
        skippedVersionCode: Int = 0,
        ignoreSkipped: Boolean = false,
    ): Boolean {
        if (!ignoreSkipped && skippedVersionCode > 0 && remote.versionCode <= skippedVersionCode) {
            return false
        }
        if (remote.versionCode > installedVersionCode) return true
        if (remote.versionCode < installedVersionCode) return false
        return compareSemver(remote.versionName, installedVersionName) > 0
    }

    fun compareSemver(a: String, b: String): Int {
        val pa = parseSemverParts(a)
        val pb = parseSemverParts(b)
        val maxLen = maxOf(pa.size, pb.size)
        for (i in 0 until maxLen) {
            val va = pa.getOrElse(i) { 0 }
            val vb = pb.getOrElse(i) { 0 }
            if (va != vb) return va.compareTo(vb)
        }
        return 0
    }

    private fun parseSemverParts(version: String): List<Int> =
        version.trim()
            .removePrefix("v")
            .removePrefix("V")
            .substringBefore("-")
            .substringBefore("+")
            .split(".")
            .map { it.toIntOrNull() ?: 0 }

    fun computeSha256Hex(input: InputStream): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(16 * 1024)
        while (true) {
            val read = input.read(buf)
            if (read <= 0) break
            md.update(buf, 0, read)
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    fun isValidSha256Hex(hex: String): Boolean {
        val clean = hex.trim().lowercase()
        return clean.length == 64 && clean.all { it in '0'..'9' || it in 'a'..'f' }
    }

    fun verifySha256(actualHex: String, expectedHex: String): Boolean {
        val a = actualHex.trim().lowercase()
        val b = expectedHex.trim().lowercase()
        if (!isValidSha256Hex(a) || !isValidSha256Hex(b)) return false
        return MessageDigest.isEqual(a.toByteArray(Charsets.US_ASCII), b.toByteArray(Charsets.US_ASCII))
    }
}
