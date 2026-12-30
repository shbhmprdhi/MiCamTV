package com.example.updater

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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

data class ParsedGitHubRelease(
    val versionName: String,
    val versionCode: Int,
    val releaseNotes: String,
    val apkName: String,
    val apkUrl: String,
    val sha256FromDigest: String?,
    val sha256SumsUrl: String?,
)

object UpdateEvaluator {
    private val lenientJson = Json { ignoreUnknownKeys = true }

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

    /**
     * Deterministic monotonic versionCode from semver (major*10000 + minor*100 + patch).
     * Example: "1.0.0" -> 10000, "1.0.1" -> 10001, "1.2.3" -> 10203.
     */
    fun deriveVersionCode(versionName: String): Int {
        val parts = parseSemverParts(versionName)
        if (parts.isEmpty()) return 0
        val major = parts.getOrElse(0) { 0 }.coerceAtLeast(0)
        val minor = parts.getOrElse(1) { 0 }.coerceIn(0, 99)
        val patch = parts.getOrElse(2) { 0 }.coerceIn(0, 99)
        return major * 10_000 + minor * 100 + patch
    }

    /**
     * Parses GitHub Releases API `/releases/latest` JSON as a fallback when update-stable.json
     * is absent or stale.
     */
    fun parseGitHubRelease(releaseJson: String): ParsedGitHubRelease? = runCatching {
        val obj = lenientJson.parseToJsonElement(releaseJson).jsonObject
        val rawTag = obj["tag_name"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
        val versionName = rawTag.removePrefix("v").removePrefix("V").trim()
        if (versionName.isBlank()) return@runCatching null
        val versionCode = deriveVersionCode(versionName)
        if (versionCode <= 0) return@runCatching null
        val notes = obj["body"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
        val assets = obj["assets"]?.jsonArray ?: return@runCatching null

        var apkName = ""
        var apkUrl = ""
        var digestSha: String? = null
        var sumsUrl: String? = null

        for (elem in assets) {
            val asset = elem.jsonObject
            val name = asset["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val url = asset["browser_download_url"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (name.endsWith(".apk", ignoreCase = true) && url.isNotBlank() && apkUrl.isBlank()) {
                apkName = name
                apkUrl = url
                val rawDigest = asset["digest"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val candidate = rawDigest.removePrefix("sha256:").removePrefix("SHA256:").trim()
                if (isValidSha256Hex(candidate)) {
                    digestSha = candidate.lowercase()
                }
            } else if (name.equals("SHA256SUMS.txt", ignoreCase = true) && url.isNotBlank()) {
                sumsUrl = url
            }
        }
        if (apkUrl.isBlank()) return@runCatching null

        ParsedGitHubRelease(
            versionName = versionName,
            versionCode = versionCode,
            releaseNotes = notes,
            apkName = apkName,
            apkUrl = apkUrl,
            sha256FromDigest = digestSha,
            sha256SumsUrl = sumsUrl,
        )
    }.getOrNull()

    /**
     * Extracts the 64-hex SHA-256 checksum matching [apkFileName] from a SHA256SUMS.txt file.
     */
    fun parseSha256Sums(text: String, apkFileName: String): String? {
        for (line in text.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val parts = trimmed.split(Regex("""\s+"""), limit = 2)
            if (parts.size < 2) continue
            val hash = parts[0].trim().lowercase()
            val name = parts[1].trim().removePrefix("*").substringAfterLast('/')
            if (isValidSha256Hex(hash) && name.equals(apkFileName, ignoreCase = true)) {
                return hash
            }
        }
        return null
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
