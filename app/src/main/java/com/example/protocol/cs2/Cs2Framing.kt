package com.example.protocol.cs2

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pure-Kotlin CS2 / P2P framing helpers matching verified Xiaomi MJSXJ18CM wire format.
 *
 * Frame layout:
 *   F1 D0 <len_be16> D1 <ch_u8> <seq_be16> <bodyLen_be32> <cmd_be32> <payload>
 * TCP wrapper prepends 8 bytes:
 *   <frameLen_be16> 68 00 00 00 00 00
 * DRW ACK:
 *   F1 D1 00 06 D1 <ch_u8> 00 01 <seq_be16>
 */
object Cs2Framing {
    const val MAGIC_F1: Byte = 0xF1.toByte()
    const val MSG_LAN_SEARCH: Byte = 0x30.toByte()
    const val MSG_PUNCH_PKT: Byte = 0x41.toByte()
    const val MSG_P2P_RDY: Byte = 0x42.toByte()
    const val MSG_P2P_RDY_TCP: Byte = 0x43.toByte()
    const val MSG_DRW: Byte = 0xD0.toByte()
    const val MSG_DRW_ACK: Byte = 0xD1.toByte()
    const val MSG_ALIVE: Byte = 0xE0.toByte()
    const val MSG_ALIVE_ACK: Byte = 0xE1.toByte()
    const val MSG_CLOSE: Byte = 0xF0.toByte()
    const val MSG_CLOSE_ALT: Byte = 0xF1.toByte()
    const val TCP_WRAPPER_MAGIC: Byte = 0x68.toByte()

    const val CH_CMD = 0
    const val CH_VIDEO = 1
    const val CH_MEDIA_RX = 2
    const val LAN_SEARCH_PORT = 32108

    data class DecodedDrwFrame(
        val channel: Int,
        val seq: Int,
        val cmd: Int,
        val payload: ByteArray,
    )

    data class PunchResponse(
        val uid: String,
        val rawReply24: ByteArray,
        val ipBytes: ByteArray?,
        val tcpPort: Int?,
        val isReadyTcp: Boolean,
    )

    fun buildLanSearchPacket(): ByteArray = byteArrayOf(MAGIC_F1, MSG_LAN_SEARCH, 0x00, 0x00)

    fun buildDrwAck(channel: Int, seq: Int): ByteArray = byteArrayOf(
        MAGIC_F1,
        MSG_DRW_ACK,
        0x00, 0x06,
        MSG_DRW_ACK,
        (channel and 0xFF).toByte(),
        0x00, 0x01,
        ((seq ushr 8) and 0xFF).toByte(),
        (seq and 0xFF).toByte(),
    )

    fun buildAlivePacket(): ByteArray = byteArrayOf(MAGIC_F1, MSG_ALIVE, 0x00, 0x00)

    fun buildAliveAckPacket(): ByteArray = byteArrayOf(MAGIC_F1, MSG_ALIVE_ACK, 0x00, 0x00)

    fun buildClosePacket(): ByteArray = byteArrayOf(MAGIC_F1, MSG_CLOSE, 0x00, 0x00)

    /**
     * Exact CS2 DRW command wire layout:
     * `[0xF1][0xD0][BE16 (12 + payload.size)][0xD1][ch][BE16 seq][BE32 (4 + payload.size)][BE32 cmd][payload]`
     */
    fun marshalCmd(channel: Int = CH_CMD, seq: Int, cmd: Int, payload: ByteArray): ByteArray {
        val innerLen = 12 + payload.size
        val cmdLen = 4 + payload.size
        val buf = ByteBuffer.allocate(4 + innerLen).order(ByteOrder.BIG_ENDIAN)
        buf.put(MAGIC_F1)
        buf.put(MSG_DRW)
        buf.putShort(innerLen.toShort())
        buf.put(MSG_DRW_ACK)
        buf.put((channel and 0xFF).toByte())
        buf.putShort((seq and 0xFFFF).toShort())
        buf.putInt(cmdLen)
        buf.putInt(cmd)
        buf.put(payload)
        return buf.array()
    }

    fun encodeDrwFrame(channel: Int, seq: Int, cmd: Int, payload: ByteArray): ByteArray =
        marshalCmd(channel, seq, cmd, payload)

    fun wrapTcp(cs2Frame: ByteArray): ByteArray {
        val wrapped = ByteArray(8 + cs2Frame.size)
        wrapped[0] = ((cs2Frame.size ushr 8) and 0xFF).toByte()
        wrapped[1] = (cs2Frame.size and 0xFF).toByte()
        wrapped[2] = TCP_WRAPPER_MAGIC
        // bytes 3..7 are 0x00
        System.arraycopy(cs2Frame, 0, wrapped, 8, cs2Frame.size)
        return wrapped
    }

    fun decodeDrwFrame(raw: ByteArray): DecodedDrwFrame? {
        if (raw.size < 16) return null
        if (raw[0] != MAGIC_F1 || raw[1] != MSG_DRW) return null
        val innerLen = readBe16(raw, 2)
        if (raw.size < 4 + innerLen || innerLen < 12) return null
        if (raw[4] != MSG_DRW_ACK) return null
        val channel = raw[5].toInt() and 0xFF
        val seq = readBe16(raw, 6)
        val cmdLen = readBe32(raw, 8)
        val cmd = readBe32(raw, 12)
        if (cmdLen < 4 || 12 + cmdLen > raw.size) return null
        val payload = raw.copyOfRange(16, 12 + cmdLen)
        return DecodedDrwFrame(channel, seq, cmd, payload)
    }

    /**
     * Decodes a 20-byte CS2 binary UID layout: `[8B prefix]-[BE32 serial]-[8B check]`.
     */
    fun decodeBinaryUid(bytes20: ByteArray, offset: Int = 0): String {
        if (bytes20.size < offset + 20) return ""
        val prefix = extractAsciiClean(bytes20, offset, 8)
        val serial = readBe32(bytes20, offset + 8).toLong() and 0xFFFFFFFFL
        val check = extractAsciiClean(bytes20, offset + 12, 8)
        return "$prefix-$serial-$check"
    }

    /**
     * Parses a 24-byte CS2 `PUNCH_PKT` (`0xF1 0x41 0x00 0x14 <20B UID>`) or ready reply (`0x42`/`0x43`)
     * and checks whether its decoded UID matches [expectedUid] ignoring hyphens and case.
     */
    fun parsePunchOrReady(packet: ByteArray, expectedUid: String): PunchResponse? {
        if (packet.size < 24 || packet[0] != MAGIC_F1) return null
        val type = packet[1]
        if (type != MSG_PUNCH_PKT && type != MSG_P2P_RDY && type != MSG_P2P_RDY_TCP) return null

        val decodedBinary = decodeBinaryUid(packet, 4)
        val decodedAscii = extractAsciiClean(packet, 4, 20)
        val cleanExpected = expectedUid.trim().replace("-", "").uppercase()
        val matched = if (cleanExpected.isEmpty()) {
            true
        } else {
            decodedBinary.replace("-", "").uppercase() == cleanExpected ||
                decodedAscii.replace("-", "").uppercase() == cleanExpected ||
                decodedBinary.replace("-", "").uppercase().contains(cleanExpected) ||
                decodedAscii.replace("-", "").uppercase().contains(cleanExpected)
        }
        if (!matched) return null

        var ipBytes: ByteArray? = null
        var port: Int? = null
        if (packet.size >= 32) {
            val candidatePort = readBe16(packet, 26)
            if (candidatePort in 1..65535) {
                port = candidatePort
            }
            ipBytes = packet.copyOfRange(28, 32)
        }
        return PunchResponse(
            uid = if (cleanExpected.isNotEmpty()) expectedUid.trim() else decodedBinary,
            rawReply24 = packet.copyOfRange(0, 24),
            ipBytes = ipBytes,
            tcpPort = port,
            isReadyTcp = type == MSG_P2P_RDY_TCP,
        )
    }

    fun isDrwAckMatching(packet: ByteArray, channel: Int, seq: Int): Boolean {
        if (packet.size < 10) return false
        return packet[0] == MAGIC_F1 &&
            packet[1] == MSG_DRW_ACK &&
            readBe16(packet, 2) == 6 &&
            packet[4] == MSG_DRW_ACK &&
            (packet[5].toInt() and 0xFF) == (channel and 0xFF) &&
            readBe16(packet, 6) == 1 &&
            readBe16(packet, 8) == (seq and 0xFFFF)
    }

    private fun extractAsciiClean(data: ByteArray, offset: Int, len: Int): String {
        val end = minOf(data.size, offset + len)
        val sb = StringBuilder(len)
        for (i in offset until end) {
            val b = data[i].toInt() and 0xFF
            if (b in 0x21..0x7E) sb.append(b.toChar())
        }
        return sb.toString()
    }

    fun readBe16(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)

    fun readBe32(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 24) or
            ((data[offset + 1].toInt() and 0xFF) shl 16) or
            ((data[offset + 2].toInt() and 0xFF) shl 8) or
            (data[offset + 3].toInt() and 0xFF)

    fun readLe32(data: ByteArray, offset: Int): Int =
        (data[offset].toInt() and 0xFF) or
            ((data[offset + 1].toInt() and 0xFF) shl 8) or
            ((data[offset + 2].toInt() and 0xFF) shl 16) or
            ((data[offset + 3].toInt() and 0xFF) shl 24)
}
