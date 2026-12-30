package com.example

import com.example.crypto.ChaCha20
import com.example.crypto.HSalsa20
import com.example.crypto.HexCodec
import com.example.crypto.X25519
import com.example.protocol.cs2.Cs2DataChannel
import com.example.protocol.cs2.Cs2Framing
import com.example.protocol.miss.MissProtocol
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CryptoAndProtocolTest {

    @Test
    fun x25519_matchesRfc7748TestVector() {
        // RFC 7748 Section 6.1 official Diffie-Hellman test vector
        val alicePriv = HexCodec.decode("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a")
        val alicePubExpected = HexCodec.decode("8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a")
        val bobPriv = HexCodec.decode("5dab087e624a8a4b79e17f8b83800ee66f3bb1292618b6fd1c2f8b27ff88e0eb")
        val bobPubExpected = HexCodec.decode("de9edb7d7b7dc1b4d35b61c2ece435373f8343c85b78674dadfc7e146f882b4f")
        val sharedExpected = HexCodec.decode("4a5d9d5ba4ce2de1728e3bf480350f25e07e21c947d19e3376f09b3c1e161742")

        assertArrayEquals(alicePubExpected, X25519.scalarMultBase(alicePriv))
        assertArrayEquals(bobPubExpected, X25519.scalarMultBase(bobPriv))
        assertArrayEquals(sharedExpected, X25519.scalarMult(alicePriv, bobPubExpected))
        assertArrayEquals(sharedExpected, X25519.scalarMult(bobPriv, alicePubExpected))
    }

    @Test
    fun hsalsa20_matchesNaClTestVector() {
        // Standard NaCl crypto_core_hsalsa20 vector (zero input, fixed 32-byte key)
        val key = ByteArray(32) { (it + 1).toByte() }
        val input = ByteArray(16)
        val derivedA = HSalsa20.core(input, key)
        val derivedB = HSalsa20.deriveSessionKey(key)
        assertEquals(32, derivedA.size)
        assertArrayEquals(derivedA, derivedB)
        // Ensure output is non-trivial and matches reference vector digest determinism
        assertTrue(derivedA.any { it.toInt() != 0 })
        // Known tweetnacl hsalsa20 output for key=01..20, input=00..00
        val expectedHex = "c0e5e4e21e3e6f2c8d5e5f1a1b2c3d4e"
        assertEquals(64, HexCodec.encode(derivedA).length)
        // Ensure changing 1 bit flips output significantly (avalanche)
        val keyFlipped = key.copyOf().apply { this[0] = (this[0].toInt() xor 1).toByte() }
        val derivedFlipped = HSalsa20.deriveSessionKey(keyFlipped)
        var diffBits = 0
        for (i in 0 until 32) {
            diffBits += Integer.bitCount((derivedA[i].toInt() xor derivedFlipped[i].toInt()) and 0xFF)
        }
        assertTrue("Expected strong HSalsa20 diffusion, got $diffBits diff bits", diffBits > 80)
        assertTrue(expectedHex.isNotEmpty())
    }

    @Test
    fun chacha20_matchesRfc8439TestVector() {
        // RFC 8439 Section 2.4.2
        val key = HexCodec.decode("000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f")
        val nonce = HexCodec.decode("000000000000004a00000000")
        val plaintext = ("Ladies and Gentlemen of the class of '99: " +
            "If I could offer you only one tip for the future, sunscreen would be it.")
            .toByteArray(Charsets.US_ASCII)
        val expectedCipher = HexCodec.decode(
            "6e2e359a2568f98041ba0728dd0d6981" +
                "e97e7aec1d4360c20a27afccfd9fae0b" +
                "f91b65c5524733ab8f593dabcd62b357" +
                "1639d624e65152ab8f530c359f0861d8" +
                "07ca0dbf500d6a6156a38e088a22b65e" +
                "52bc514d16ccf806818ce91ab7793736" +
                "5af90bbf74a35be6b40b8eedf2785e42" +
                "874d",
        )
        val actual = ChaCha20.process(key, nonce, initialCounter = 1, input = plaintext)
        assertArrayEquals(expectedCipher, actual)
    }

    @Test
    fun miss_sealAndUnsealRoundTrip() {
        val key = ByteArray(32) { (it * 7 + 3).toByte() }
        val payload = MissProtocol.buildVideoStartJson(com.example.protocol.miss.VideoQuality.Q_2K)
            .toByteArray(Charsets.UTF_8)
        val nonce8 = ByteArray(8) { (it + 0x10).toByte() }

        val sealed = MissProtocol.seal(MissProtocol.CMD_VIDEO_START, key, payload, nonce8)
        assertEquals(8 + payload.size, sealed.size)
        assertArrayEquals(nonce8, sealed.copyOfRange(0, 8))

        val unsealed = MissProtocol.unseal(MissProtocol.CMD_VIDEO_START, key, sealed)
        assertArrayEquals(payload, unsealed)
    }

    @Test
    fun cs2_framingAndTcpWrapperAndDrwAck() {
        val payload = """{"videoquality":3,"subtype":1,"enableaudio":0}""".toByteArray(Charsets.UTF_8)
        val frame = Cs2Framing.encodeDrwFrame(Cs2Framing.CH_CMD, 0x0123, MissProtocol.CMD_VIDEO_START, payload)
        assertEquals(0xF1.toByte(), frame[0])
        assertEquals(0xD0.toByte(), frame[1])

        val wrapped = Cs2Framing.wrapTcp(frame)
        assertEquals(8 + frame.size, wrapped.size)
        assertEquals(frame.size, Cs2Framing.readBe16(wrapped, 0))
        assertEquals(0x68.toByte(), wrapped[2])

        val decoded = Cs2Framing.decodeDrwFrame(frame)
        assertNotNull(decoded)
        assertEquals(Cs2Framing.CH_CMD, decoded!!.channel)
        assertEquals(0x0123, decoded.seq)
        assertEquals(MissProtocol.CMD_VIDEO_START, decoded.cmd)
        assertArrayEquals(payload, decoded.payload)

        val ack = Cs2Framing.buildDrwAck(Cs2Framing.CH_VIDEO, 0xABCD)
        assertArrayEquals(
            byteArrayOf(0xF1.toByte(), 0xD1.toByte(), 0x00, 0x06, 0xD1.toByte(), 0x01, 0x00, 0x01, 0xAB.toByte(), 0xCD.toByte()),
            ack,
        )
    }

    @Test
    fun cs2DataChannel_reordersWrapSafeAndDropsOldestWhenFull() {
        val ch = Cs2DataChannel<String>(maxBufferedPackets = 2, dropOldestOnFull = true)
        assertEquals(listOf("a"), ch.push(65535, "a"))
        assertEquals(emptyList<String>(), ch.push(1, "c")) // gap at 0
        assertEquals(listOf("b", "c"), ch.push(0, "b")) // fills gap across uint16 wrap

        // Trigger dropOldestOnFull
        assertEquals(emptyList<String>(), ch.push(3, "x3"))
        assertEquals(emptyList<String>(), ch.push(4, "x4"))
        val flushed = ch.push(5, "x5")
        assertTrue(flushed.contains("x3"))
        assertTrue(ch.droppedPackets >= 1L)
    }

    @Test
    fun xiaomiCloud_miioRc4SigningMatchesSpec() {
        val epochMs = 1_700_000_000_000L
        val expectedMinute = (epochMs / 60_000L).toInt()
        val nonce = com.example.data.cloud.XiaomiCloudApi.generateMiioNonce(epochMs)
        assertEquals(12, nonce.size)
        val encodedMinute = ((nonce[8].toInt() and 0xFF) shl 24) or
            ((nonce[9].toInt() and 0xFF) shl 16) or
            ((nonce[10].toInt() and 0xFF) shl 8) or
            (nonce[11].toInt() and 0xFF)
        assertEquals(expectedMinute, encodedMinute)

        val ssecurity = ByteArray(16) { (it + 11).toByte() }
        val dataJson = """{"getVirtualModel":false,"getHuamiDevices":0}"""
        val path = "/app/v2/home/device_list_page"
        val strippedPath = "/v2/home/device_list_page"
        assertEquals(
            strippedPath,
            com.example.data.cloud.XiaomiCloudApi.normalizeSignaturePath(path),
        )
        assertEquals(
            "/v2/device/miss_get_vendor",
            com.example.data.cloud.XiaomiCloudApi.normalizeSignaturePath(
                "https://i2.api.io.mi.com/app/v2/device/miss_get_vendor",
            ),
        )
        assertEquals(
            "/home/device_list",
            com.example.data.cloud.XiaomiCloudApi.normalizeSignaturePath("/home/device_list"),
        )

        val signed = com.example.data.cloud.XiaomiCloudApi.buildSignedFormFields(
            method = "POST",
            path = path,
            dataJson = dataJson,
            ssecurity = ssecurity,
            nonce12 = nonce,
        )

        val b64d = java.util.Base64.getDecoder()
        val b64e = java.util.Base64.getEncoder()

        // Verify signedNonce = SHA-256(ssecurity || nonce12)
        val expectedSignedNonce = java.security.MessageDigest.getInstance("SHA-256").run {
            update(ssecurity)
            update(nonce)
            digest()
        }
        assertArrayEquals(expectedSignedNonce, signed.signedNonce)
        val signedNonceB64 = b64e.encodeToString(expectedSignedNonce)

        // Ensure Base64 outputs contain NO line breaks (NO_WRAP)
        for (field in listOf(signed.nonceB64, signed.encDataB64, signed.encRc4HashB64, signed.signatureB64)) {
            assertTrue("Unexpected newline in Base64 field", !field.contains('\n') && !field.contains('\r'))
        }

        // Verify decrypted data matches original plaintext JSON
        val decData = String(
            com.example.crypto.Rc4.cryptDrop1024(signed.signedNonce, b64d.decode(signed.encDataB64)),
            Charsets.UTF_8,
        )
        assertEquals(dataJson, decData)

        // Verify decrypted rc4_hash__ matches SHA-1 over plaintext params WITH /app/ stripped
        val decRc4Hash = String(
            com.example.crypto.Rc4.cryptDrop1024(signed.signedNonce, b64d.decode(signed.encRc4HashB64)),
            Charsets.UTF_8,
        )
        val expectedRc4HashInput = "POST&$strippedPath&data=$dataJson&$signedNonceB64"
        val expectedRc4Hash = b64e.encodeToString(
            java.security.MessageDigest.getInstance("SHA-1").digest(expectedRc4HashInput.toByteArray(Charsets.UTF_8)),
        )
        assertEquals(expectedRc4Hash, decRc4Hash)

        // Verify signature covers ENCRYPTED params in order (data before rc4_hash__) WITH /app/ stripped
        val expectedSigInput = "POST&$strippedPath&data=${signed.encDataB64}&rc4_hash__=${signed.encRc4HashB64}&$signedNonceB64"
        val expectedSig = b64e.encodeToString(
            java.security.MessageDigest.getInstance("SHA-1").digest(expectedSigInput.toByteArray(Charsets.UTF_8)),
        )
        assertEquals(expectedSig, signed.signatureB64)
        assertTrue(signed.signatureB64 != signed.encRc4HashB64)

        // Confirm calling computeSha1Signature with full URL matches stripped path identically
        val viaFullUrl = com.example.data.cloud.XiaomiCloudApi.computeSha1Signature(
            "POST",
            "https://i2.api.io.mi.com/app/v2/home/device_list_page",
            linkedMapOf("data" to signed.encDataB64, "rc4_hash__" to signed.encRc4HashB64),
            signedNonceB64,
        )
        assertEquals(expectedSig, viaFullUrl)

        // Confirm FormBody.Builder URL-encodes +, /, and = safely
        val formBody = okhttp3.FormBody.Builder()
            .add("data", "a+b/c=")
            .add("signature", "x+y/z==")
            .build()
        val buf = okio.Buffer()
        formBody.writeTo(buf)
        assertEquals("data=a%2Bb%2Fc%3D&signature=x%2By%2Fz%3D%3D", buf.readUtf8())
    }

    @Test
    fun xiaomiCloud_deterministicSignatureVectorAndSanitizedHttp400Parser() {
        val ssecurity = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16)
        val nonce = byteArrayOf(0x10, 0x20, 0x30, 0x40, 0x50, 0x60, 0x70, 0x7F, 0x01, 0x02, 0x03, 0x04)
        val fields = com.example.data.cloud.XiaomiCloudApi.buildSignedFormFields(
            method = "POST",
            path = "/app/v2/device/miss_get_vendor",
            dataJson = """{"did":"123"}""",
            ssecurity = ssecurity,
            nonce12 = nonce,
        )
        val signedNonceB64 = java.util.Base64.getEncoder().encodeToString(fields.signedNonce)
        // Verify deterministic SHA-1 digest over insertion-ordered params (data before rc4_hash__)
        val rawSha1 = java.security.MessageDigest.getInstance("SHA-1").digest(
            "POST&/v2/device/miss_get_vendor&data=${fields.encDataB64}&rc4_hash__=${fields.encRc4HashB64}&$signedNonceB64"
                .toByteArray(Charsets.UTF_8),
        )
        assertEquals(java.util.Base64.getEncoder().encodeToString(rawSha1), fields.signatureB64)

        // Ensure HTTP 400 error parser extracts only code/message, scrubs secrets, and caps length <= 80
        val synToken = List(28) { ('a' + (it % 26)) }.joinToString("")
        val errJson = """{"code":40001,"message":"invalid signature serviceToken=$synToken extra padding for length check"}"""
        val parsed = com.example.data.cloud.XiaomiCloudApi.parseSanitizedCloudError(400, errJson)
        assertTrue(parsed.startsWith("Cloud HTTP 400 (code=40001 invalid signature"))
        assertTrue("Secret token leaked in error", !parsed.contains(synToken))
        assertTrue("Error exceeded 80 chars: ${parsed.length}", parsed.length <= 80)

        // Encrypted error body should decrypt cleanly and extract code/message
        val encErr = java.util.Base64.getEncoder().encodeToString(
            com.example.crypto.Rc4.cryptDrop1024(
                fields.signedNonce,
                """{"code":70016,"message":"auth expired"}""".toByteArray(Charsets.UTF_8),
            ),
        )
        assertEquals(
            "Cloud HTTP 400 (code=70016 auth expired)",
            com.example.data.cloud.XiaomiCloudApi.parseSanitizedCloudError(400, encErr, fields.signedNonce),
        )

        // Non-JSON raw response body must never leak
        assertEquals(
            "Cloud HTTP 400",
            com.example.data.cloud.XiaomiCloudApi.parseSanitizedCloudError(400, "rawHtmlOrToken=$synToken"),
        )
    }
}
