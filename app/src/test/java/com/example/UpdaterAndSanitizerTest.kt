package com.example

import com.example.security.LogSanitizer
import com.example.updater.UpdateEvaluator
import com.example.updater.UpdateManifest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class UpdaterAndSanitizerTest {

    @Test
    fun updater_versionCodeAndSemverGatingNeverDowngrades() {
        val newerCode = UpdateManifest(2, "1.0.1", "https://example.com/a.apk", "0".repeat(64))
        assertTrue(UpdateEvaluator.isNewer(1, "1.0.0", newerCode))
        assertFalse(UpdateEvaluator.isNewer(1, "1.0.0", newerCode, skippedVersionCode = 2))
        assertTrue(UpdateEvaluator.isNewer(1, "1.0.0", newerCode, skippedVersionCode = 2, ignoreSkipped = true))

        val olderCode = UpdateManifest(1, "1.9.9", "https://example.com/old.apk", "0".repeat(64))
        assertFalse(UpdateEvaluator.isNewer(2, "1.0.0", olderCode))

        val sameCodeNewerSemver = UpdateManifest(2, "1.2.0", "https://example.com/b.apk", "0".repeat(64))
        assertTrue(UpdateEvaluator.isNewer(2, "1.1.9", sameCodeNewerSemver))
        assertFalse(UpdateEvaluator.isNewer(2, "1.2.0", sameCodeNewerSemver))
    }

    @Test
    fun updater_verifiesExactSha256() {
        val sample = "micam-tv-release-payload".toByteArray(Charsets.UTF_8)
        val actual = UpdateEvaluator.computeSha256Hex(ByteArrayInputStream(sample))
        assertTrue(UpdateEvaluator.verifySha256(actual, actual.uppercase()))
        val corrupted = actual.replaceFirst(actual[0], if (actual[0] == 'a') 'b' else 'a')
        assertFalse(UpdateEvaluator.verifySha256(actual, corrupted))
        assertFalse(UpdateEvaluator.verifySha256(actual, "short"))
    }

    @Test
    fun logSanitizer_scrubsDynamicSyntheticTokensIpsAndCs2Frames() {
        // Build synthetic secrets dynamically at runtime so zero literal secrets sit in repo.
        val synToken = List(24) { ('a' + (it % 26)) }.joinToString("")
        val synKey = List(40) { "0123456789abcdef"[it % 16] }.joinToString("")
        val synIp = listOf(192, 168, 42, 77).joinToString(".")
        val synFrame = listOf("f1", "41", "aa", "bb", "cc", "dd", "ee", "ff").joinToString(" ")

        val raw = """serviceToken=$synToken {"crc_key":"$synKey"} peer=$synIp frame=$synFrame"""
        val clean = LogSanitizer.sanitize(raw)

        assertFalse("serviceToken leaked", clean.contains(synToken))
        assertFalse("crc_key leaked", clean.contains(synKey))
        assertFalse("LAN IP leaked", clean.contains(synIp))
        assertFalse("CS2 frame leaked", clean.contains("f1 41"))
        assertTrue(clean.contains("[REDACTED]"))
        assertTrue(clean.contains("[REDACTED_IP]"))
        assertTrue(clean.contains("[REDACTED_CS2_FRAME]"))
    }
}
