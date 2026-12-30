package com.example

import com.example.media.HevcParser
import com.example.media.IdrGateStateMachine
import com.example.media.OpusAudioPlayer
import com.example.media.VideoDimensions
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class MediaParserTest {

    @Test
    fun annexB_normalizes3ByteStartCodesTo4Byte() {
        val input = byteArrayOf(
            0, 0, 1, 0x40, 0x01, 0xAA.toByte(),
            0, 0, 1, 0x42, 0x01, 0xBB.toByte(),
        )
        val normalized = HevcParser.normalizeTo4ByteAnnexB(input)
        val expected = byteArrayOf(
            0, 0, 0, 1, 0x40, 0x01, 0xAA.toByte(),
            0, 0, 0, 1, 0x42, 0x01, 0xBB.toByte(),
        )
        assertArrayEquals(expected, normalized)
    }

    @Test
    fun spsParser_parses640x360And2304x1296WithCroppingAndEmulationPrevention() {
        val sps360 = buildSyntheticHevcSps(width = 640, height = 368, cropBottom = 4) // 368 - 2*4 = 360
        val parsed360 = HevcParser.parseSpsDimensions(sps360)
        assertNotNull(parsed360)
        assertEquals(640, parsed360!!.width)
        assertEquals(360, parsed360.height)

        val sps2k = buildSyntheticHevcSps(width = 2304, height = 1296, cropBottom = 0)
        val parsed2k = HevcParser.parseSpsDimensions(sps2k)
        assertNotNull(parsed2k)
        assertEquals(2304, parsed2k!!.width)
        assertEquals(1296, parsed2k.height)
    }

    @Test
    fun idrGate_dropsPFramesAndWrongResolutionUntilKeyframeQueuedOk() {
        val gate = IdrGateStateMachine(targetDimensions = VideoDimensions(2304, 1296))
        val pFrame = byteArrayOf(0, 0, 0, 1, 0x02, 0x01, 0x55) // TRAIL_R (type 1)
        assertEquals(IdrGateStateMachine.Decision.DROP_AWAITING_IDR, gate.evaluate(pFrame))

        // 360p keyframe during 2K transition must be rejected
        val sps360 = buildSyntheticHevcSps(640, 368, cropBottom = 4)
        val idr360 = concatAnnexB(
            byteArrayOf(0x40, 0x01), // VPS (32)
            sps360,                  // SPS (33)
            byteArrayOf(0x44, 0x01), // PPS (34)
            byteArrayOf(0x26, 0x01), // IDR_W_RADL (19)
        )
        assertEquals(IdrGateStateMachine.Decision.DROP_WRONG_RESOLUTION, gate.evaluate(idr360))

        // Valid 2K keyframe with inline VPS+SPS+PPS opens the gate after queue OK
        val sps2k = buildSyntheticHevcSps(2304, 1296, cropBottom = 0)
        val idr2k = concatAnnexB(
            byteArrayOf(0x40, 0x01),
            sps2k,
            byteArrayOf(0x44, 0x01),
            byteArrayOf(0x26, 0x01),
        )
        assertEquals(IdrGateStateMachine.Decision.QUEUE_OK_KEYFRAME, gate.evaluate(idr2k))
        // Gate stays closed until markKeyframeQueuedOk() is explicitly called
        assertTrue(gate.awaitingIdr)
        assertEquals(IdrGateStateMachine.Decision.DROP_AWAITING_IDR, gate.evaluate(pFrame))

        gate.markKeyframeQueuedOk()
        assertEquals(IdrGateStateMachine.Decision.QUEUE_OK_INTERFRAME, gate.evaluate(pFrame))
    }

    @Test
    fun opusHead_buildsExact19ByteRfc7845Header() {
        val head = OpusAudioPlayer.buildOpusHead(sampleRate = 16_000, channels = 1)
        assertEquals(19, head.size)
        assertEquals("OpusHead", String(head, 0, 8, Charsets.US_ASCII))
        assertEquals(1, head[8].toInt())
        assertEquals(1, head[9].toInt())
        val buf = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(16_000, buf.getInt(12))
        assertEquals(0, head[18].toInt())
    }

    private fun concatAnnexB(vararg nals: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        for (nal in nals) {
            out.write(byteArrayOf(0, 0, 0, 1))
            out.write(nal)
        }
        return out.toByteArray()
    }

    private fun buildSyntheticHevcSps(width: Int, height: Int, cropBottom: Int): ByteArray {
        val bw = BitWriter()
        bw.writeBits(0, 4) // vps_id
        bw.writeBits(0, 3) // max_sub_layers_minus1
        bw.writeBits(1, 1) // temporal_id_nesting_flag
        // profile_tier_level (12 bytes = 96 bits)
        bw.writeBits(0, 2)
        bw.writeBits(0, 1)
        bw.writeBits(1, 5) // Main profile
        repeat(4) { bw.writeBits(0, 8) } // profile_compatibility_flag[32]
        bw.writeBits(0, 4)
        repeat(5) { bw.writeBits(0, 8) } // reserved_zero_44bits (40)
        bw.writeBits(0, 4)               // remaining 4 bits
        bw.writeBits(120, 8) // level_idc = 4.0

        bw.writeUe(0) // sps_id
        bw.writeUe(1) // chroma_format_idc = 4:2:0
        bw.writeUe(width)
        bw.writeUe(height)
        if (cropBottom > 0) {
            bw.writeBits(1, 1) // conformance_window_flag
            bw.writeUe(0)
            bw.writeUe(0)
            bw.writeUe(0)
            bw.writeUe(cropBottom)
        } else {
            bw.writeBits(0, 1)
        }

        val rbsp = bw.toByteArray()
        // Add emulation prevention bytes (00 00 00/01/02/03 -> 00 00 03 xx)
        val out = ByteArrayOutputStream()
        out.write(0x42) // NAL_SPS (33 << 1)
        out.write(0x01)
        var zeros = 0
        for (b in rbsp) {
            val v = b.toInt() and 0xFF
            if (zeros == 2 && v in 0..3) {
                out.write(0x03)
                zeros = 0
            }
            out.write(v)
            zeros = if (v == 0) zeros + 1 else 0
        }
        return out.toByteArray()
    }

    private class BitWriter {
        private val bytes = ArrayList<Int>()
        private var current = 0
        private var bitsInCurrent = 0

        fun writeBits(value: Int, count: Int) {
            for (i in count - 1 downTo 0) {
                current = (current shl 1) or ((value ushr i) and 1)
                bitsInCurrent++
                if (bitsInCurrent == 8) {
                    bytes.add(current)
                    current = 0
                    bitsInCurrent = 0
                }
            }
        }

        fun writeUe(value: Int) {
            val codeNum = value + 1
            val len = 32 - Integer.numberOfLeadingZeros(codeNum)
            writeBits(0, len - 1)
            writeBits(codeNum, len)
        }

        fun toByteArray(): ByteArray {
            if (bitsInCurrent > 0) {
                bytes.add(current shl (8 - bitsInCurrent))
            }
            return ByteArray(bytes.size) { bytes[it].toByte() }
        }
    }
}
