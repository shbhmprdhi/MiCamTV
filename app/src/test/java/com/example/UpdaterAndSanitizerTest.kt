package com.example

import com.example.data.cloud.XiaomiCloudApi
import com.example.data.cloud.XiaomiQrAuthClient
import com.example.protocol.cs2.Cs2LanTransport
import com.example.security.LogSanitizer
import com.example.updater.AppUpdater
import com.example.updater.UpdateEvaluator
import com.example.updater.UpdateManifest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.net.Inet4Address
import java.net.InetAddress

class UpdaterAndSanitizerTest {

    @Test
    fun updater_versionCodeAndSemverGatingNeverDowngrades() {
        val newerCode = UpdateManifest(2, "1.0.1", "https://github.com/shbhmprdhi/MiCamTV/releases/download/v1.0.1/MiCamTV-v1.0.1.apk", "0".repeat(64))
        assertTrue(UpdateEvaluator.isNewer(1, "1.0.0", newerCode))
        assertFalse(UpdateEvaluator.isNewer(1, "1.0.0", newerCode, skippedVersionCode = 2))
        assertTrue(UpdateEvaluator.isNewer(1, "1.0.0", newerCode, skippedVersionCode = 2, ignoreSkipped = true))

        val olderCode = UpdateManifest(1, "1.9.9", "https://github.com/shbhmprdhi/MiCamTV/releases/download/v1.9.9/old.apk", "0".repeat(64))
        assertFalse(UpdateEvaluator.isNewer(2, "1.0.0", olderCode))

        val sameCodeNewerSemver = UpdateManifest(2, "1.2.0", "https://github.com/shbhmprdhi/MiCamTV/releases/download/v1.2.0/b.apk", "0".repeat(64))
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
        assertFalse(UpdateEvaluator.isValidSha256Hex("z".repeat(64)))
    }

    @Test
    fun updater_restrictsApkDownloadsToHttpsGithubReleaseHosts() {
        assertNotNull(AppUpdater.validateApkDownloadUrl("https://github.com/shbhmprdhi/MiCamTV/releases/download/v1.0.1/MiCamTV-v1.0.1.apk"))
        assertNotNull(AppUpdater.validateApkDownloadUrl("https://objects.githubusercontent.com/github-production-release-asset-123"))
        assertNotNull(AppUpdater.validateApkDownloadUrl("https://release-assets.githubusercontent.com/github-production-release-asset-123"))

        assertNull(AppUpdater.validateApkDownloadUrl("http://github.com/shbhmprdhi/MiCamTV/releases/download/v1.0.1/a.apk"))
        assertNull(AppUpdater.validateApkDownloadUrl("https://github.com/otheruser/otherrepo/releases/download/v1/a.apk"))
        assertNull(AppUpdater.validateApkDownloadUrl("https://evil.example/a.apk"))
        assertNull(AppUpdater.validateApkDownloadUrl("https://169.254.169.254/latest/meta-data/"))
    }

    @Test
    fun auth_restrictsUrlsToHttpsXiaomiDomainsAndSanitizesCookies() {
        assertNotNull(XiaomiQrAuthClient.validateXiaomiHttpsUrl("https://account.xiaomi.com/longPolling/loginUrl"))
        assertNotNull(XiaomiQrAuthClient.validateXiaomiHttpsUrl("https://i2.api.io.mi.com/app/v2/home/device_list_page"))
        assertNotNull(XiaomiQrAuthClient.validateXiaomiHttpsUrl("https://cdn.cnbj1.mi-img.com/qr.png"))

        assertNull(XiaomiQrAuthClient.validateXiaomiHttpsUrl("http://account.xiaomi.com/pass/serviceLogin"))
        assertNull(XiaomiQrAuthClient.validateXiaomiHttpsUrl("https://evil-xiaomi.com/phish"))
        assertNull(XiaomiQrAuthClient.validateXiaomiHttpsUrl("https://127.0.0.1/steal"))

        assertEquals("123456", XiaomiCloudApi.sanitizeCookieValue("123456"))
        assertEquals("", XiaomiCloudApi.sanitizeCookieValue("123; injected=true"))
        assertEquals("", XiaomiCloudApi.sanitizeCookieValue("123\r\nSet-Cookie: bad=1"))
    }

    @Test
    fun lanTransport_allowsOnlyPrivateOrLinkLocalIpv4() {
        val lan = InetAddress.getByName("192.168.1.42") as Inet4Address
        val hotspot = InetAddress.getByName("10.0.0.12") as Inet4Address
        val linkLocal = InetAddress.getByName("169.254.10.5") as Inet4Address
        val publicIp = InetAddress.getByName("8.8.8.8") as Inet4Address
        val loopback = InetAddress.getByName("127.0.0.1") as Inet4Address

        assertTrue(Cs2LanTransport.isPrivateLanIpv4(lan))
        assertTrue(Cs2LanTransport.isPrivateLanIpv4(hotspot))
        assertTrue(Cs2LanTransport.isPrivateLanIpv4(linkLocal))
        assertFalse(Cs2LanTransport.isPrivateLanIpv4(publicIp))
        assertFalse(Cs2LanTransport.isPrivateLanIpv4(loopback))
    }

    @Test
    fun logSanitizer_scrubsDynamicSyntheticTokensIpsAndCs2Frames() {
        // Build synthetic secrets dynamically at runtime so zero literal secrets sit in repo.
        val synToken = List(24) { ('a' + (it % 26)) }.joinToString("")
        val synBase64WithSlash = "AbCdEfGhIjKlMnOpQrStUvWx/Yz0123456789+abc=="
        val synKey = List(40) { "0123456789abcdef"[it % 16] }.joinToString("")
        val synIp = listOf(192, 168, 42, 77).joinToString(".")
        val synFrame = listOf("f1", "41", "aa", "bb", "cc", "dd", "ee", "ff").joinToString(" ")

        val raw = """serviceToken=$synToken raw=$synBase64WithSlash {"crc_key":"$synKey"} peer=$synIp frame=$synFrame"""
        val clean = LogSanitizer.sanitize(raw)

        assertFalse("serviceToken leaked", clean.contains(synToken))
        assertFalse("base64 secret with slash leaked", clean.contains(synBase64WithSlash))
        assertFalse("crc_key leaked", clean.contains(synKey))
        assertFalse("LAN IP leaked", clean.contains(synIp))
        assertFalse("CS2 frame leaked", clean.contains("f1 41"))
        assertTrue(clean.contains("[REDACTED]"))
        assertTrue(clean.contains("[REDACTED_SECRET]"))
        assertTrue(clean.contains("[REDACTED_IP]"))
        assertTrue(clean.contains("[REDACTED_CS2_FRAME]"))
    }
}
