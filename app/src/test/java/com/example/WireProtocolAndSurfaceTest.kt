package com.example

import com.example.crypto.HSalsa20
import com.example.crypto.X25519
import com.example.protocol.cs2.Cs2Framing
import com.example.protocol.cs2.Cs2StreamChannel
import com.example.protocol.miss.MissProtocol
import com.example.protocol.miss.VideoQuality
import com.example.ui.SurfaceTracker
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class WireProtocolAndSurfaceTest {

    @Test
    fun missCrypto_boxPrecomputeAndSealRawUnsealRawRoundTrip() {
        val alice = X25519.generateKeyPair()
        val bob = X25519.generateKeyPair()

        val keyAlice = HSalsa20.deriveSessionKey(X25519.scalarMult(alice.privateKey, bob.publicKey))
        val keyBob = HSalsa20.deriveSessionKey(X25519.scalarMult(bob.privateKey, alice.publicKey))
        assertEquals(32, keyAlice.size)
        assertArrayEquals(keyAlice, keyBob)

        val plain = """{"videoquality":1,"subtype":1,"enableaudio":1}""".toByteArray(Charsets.UTF_8)
        val nonce8 = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        val sealed = MissProtocol.sealRaw(keyAlice, plain, nonce8)
        assertEquals(8 + plain.size, sealed.size)
        assertArrayEquals(nonce8, sealed.copyOfRange(0, 8))

        val unsealed = MissProtocol.unsealRaw(keyBob, sealed)
        assertArrayEquals(plain, unsealed)
    }

    @Test
    fun cs2Framing_marshalCmdLengthsAndBinaryUidAndDrwAck() {
        val payload = """{"public_key":"aa","sign":"bb"}""".toByteArray(Charsets.UTF_8)
        val frame = Cs2Framing.marshalCmd(Cs2Framing.CH_CMD, 0x0042, MissProtocol.CMD_AUTH_REQ, payload)

        // [0xF1][0xD0][BE16 (12 + len)][0xD1][ch][BE16 seq][BE32 (4 + len)][BE32 cmd][payload]
        assertEquals(12 + payload.size, Cs2Framing.readBe16(frame, 2))
        assertEquals(4 + payload.size, Cs2Framing.readBe32(frame, 8))
        assertEquals(MissProtocol.CMD_AUTH_REQ, Cs2Framing.readBe32(frame, 12))

        val uid20 = ByteBuffer.allocate(20).order(ByteOrder.BIG_ENDIAN).apply {
            put("SYNTHAAA".toByteArray(Charsets.US_ASCII))
            putInt(123456)
            put("CHECKXYZ".toByteArray(Charsets.US_ASCII))
        }.array()
        assertEquals("SYNTHAAA-123456-CHECKXYZ", Cs2Framing.decodeBinaryUid(uid20))

        val punch = ByteArray(24).apply {
            this[0] = Cs2Framing.MAGIC_F1
            this[1] = Cs2Framing.MSG_PUNCH_PKT
            this[2] = 0x00
            this[3] = 0x14
            System.arraycopy(uid20, 0, this, 4, 20)
        }
        val parsed = Cs2Framing.parsePunchOrReady(punch, "synthaaa123456checkxyz")
        assertNotNull(parsed)
        assertArrayEquals(punch, parsed!!.rawReply24)
        assertNull(Cs2Framing.parsePunchOrReady(punch, "WRONG-UID-999"))

        val ack = Cs2Framing.buildDrwAck(Cs2Framing.CH_CMD, 0x1234)
        assertTrue(Cs2Framing.isDrwAckMatching(ack, Cs2Framing.CH_CMD, 0x1234))
        assertFalse(Cs2Framing.isDrwAckMatching(ack, Cs2Framing.CH_MEDIA_RX, 0x1234))
        assertFalse(Cs2Framing.isDrwAckMatching(ack, Cs2Framing.CH_CMD, 0x1235))
    }

    @Test
    fun cs2StreamChannel_reassemblesSplitChunksAndReordersUdpSeqs() {
        fun wrapFrame(body: ByteArray): ByteArray = ByteBuffer.allocate(4 + body.size)
            .order(ByteOrder.BIG_ENDIAN)
            .putInt(body.size)
            .put(body)
            .array()

        val f1 = "first-frame-body".toByteArray(Charsets.UTF_8)
        val f2 = "second-frame-payload-12345".toByteArray(Charsets.UTF_8)
        val combined = wrapFrame(f1) + wrapFrame(f2)

        val tcpCh = Cs2StreamChannel(maxQueuedFrames = 4, dropOldestOnFull = true)
        tcpCh.push(combined.copyOfRange(0, 2)) // split inside BE32 header
        assertNull(tcpCh.pollFrame(5L))
        tcpCh.push(combined.copyOfRange(2, 10))
        assertNull(tcpCh.pollFrame(5L))
        tcpCh.push(combined.copyOfRange(10, combined.size))
        assertArrayEquals(f1, tcpCh.pollFrame(10L))
        assertArrayEquals(f2, tcpCh.pollFrame(10L))

        val udpCh = Cs2StreamChannel(maxQueuedFrames = 2, dropOldestOnFull = true)
        val pktA = wrapFrame("A".toByteArray())
        val pktB = wrapFrame("B".toByteArray())
        val pktC = wrapFrame("C".toByteArray())
        udpCh.pushSeq(65535, pktA)
        udpCh.pushSeq(1, pktC) // out of order across wrap
        udpCh.pushSeq(0, pktB) // fills gap -> A, B, C enqueued, A evicted on maxQueuedFrames=2
        assertEquals(1L, udpCh.droppedFrames)
        assertArrayEquals("B".toByteArray(), udpCh.pollFrame(10L))
        assertArrayEquals("C".toByteArray(), udpCh.pollFrame(10L))
    }

    @Test
    fun missProtocol_wrapEncryptedCommandAuthOkAndDecryptBeforeAnnexB() {
        val key = ByteArray(32) { (it * 5 + 1).toByte() }
        val json = MissProtocol.buildVideoStartJson(VideoQuality.Q_360P)
        assertEquals("""{"videoquality":1,"subtype":1,"enableaudio":1}""", json)

        val wrapped = MissProtocol.wrapEncryptedCommand(
            op = MissProtocol.CMD_VIDEO_START,
            sessionKey = key,
            jsonBodyBytes = json.toByteArray(Charsets.UTF_8),
        )
        val unwrapped = MissProtocol.unwrapEncryptedCommand(key, wrapped)
        assertEquals(MissProtocol.CMD_VIDEO_START, unwrapped.opcode)
        assertEquals(json, String(unwrapped.payload, Charsets.UTF_8))

        val disallowedThrown = try {
            MissProtocol.wrapEncryptedCommand(0x999, key, "{}".toByteArray())
            false
        } catch (_: SecurityException) {
            true
        }
        assertTrue(disallowedThrown)

        // readCommandOpcode handles LE32 and BE32
        val leFrame = byteArrayOf(0x01, 0x01, 0x00, 0x00)
        val beFrame = byteArrayOf(0x00, 0x00, 0x10, 0x01)
        assertEquals(0x101, MissProtocol.readCommandOpcode(leFrame))
        assertEquals(0x1001, MissProtocol.readCommandOpcode(beFrame))

        assertTrue(MissProtocol.isAuthOk(MissProtocol.CMD_AUTH_RESP, """{"result":"success"}"""))
        assertTrue(MissProtocol.isAuthOk(MissProtocol.CMD_AUTH_RESP, """{"result": "SUCCESS"}"""))
        assertFalse(MissProtocol.isAuthOk(MissProtocol.CMD_AUTH_RESP, """{"result":"fail"}"""))
        assertFalse(MissProtocol.isAuthOk(MissProtocol.CMD_VIDEO_START, """{"result":"success"}"""))

        // Build media frame with 32-byte LE header + encrypted HEVC Annex-B VPS NAL (type 32 -> 0x40)
        val hevcPlain = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x40, 0x01, 0x0C, 0x01)
        val sealedVideo = MissProtocol.sealRaw(key, hevcPlain)
        val videoFrame = ByteBuffer.allocate(32 + sealedVideo.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0) // flags
            putInt(MissProtocol.CODEC_HEVC) // codec at offset 4
            putInt(1234) // tsMs at offset 8
            position(32)
            put(sealedVideo)
        }.array()
        val parsedVideo = MissProtocol.parseMediaFrame(videoFrame, key)
        assertNotNull(parsedVideo)
        assertTrue(parsedVideo!!.isVideo)
        assertFalse(parsedVideo.isAudio)
        assertEquals(1_234_000L, parsedVideo.ptsUs)
        assertArrayEquals(hevcPlain, parsedVideo.plainBytes)

        // Audio frame (non-video codec, non-Annex-B plaintext)
        val audioPlain = byteArrayOf(0x12, 0x34, 0x56, 0x78, 0x09)
        val sealedAudio = MissProtocol.sealRaw(key, audioPlain)
        val audioFrame = ByteBuffer.allocate(32 + sealedAudio.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0)
            putInt(2) // audio codec
            putInt(500)
            position(32)
            put(sealedAudio)
        }.array()
        val parsedAudio = MissProtocol.parseMediaFrame(audioFrame, key)
        assertNotNull(parsedAudio)
        assertFalse(parsedAudio!!.isVideo)
        assertTrue(parsedAudio.isAudio)
        assertArrayEquals(audioPlain, parsedAudio.plainBytes)
    }

    @Test
    fun surfaceTracker_detachIfSameEnforcesReferenceIdentity() {
        data class FakeSurface(val tag: String)
        val tracker = SurfaceTracker<FakeSurface>()
        val mainSurface = FakeSurface("same")
        val overlaySurface = FakeSurface("same") // equal by value, distinct by reference!

        tracker.attach("cam0", mainSurface)
        tracker.attach("cam0", overlaySurface)

        // Old MainActivity surface destroying must NOT clear the active overlay surface
        assertFalse(tracker.detachIfSame("cam0", mainSurface))
        assertSame(overlaySurface, tracker.get("cam0"))

        // Active overlay surface detaching DOES clear it
        assertTrue(tracker.detachIfSame("cam0", overlaySurface))
        assertNull(tracker.get("cam0"))
    }
}
