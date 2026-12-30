package com.example.protocol.miss

import com.example.crypto.ChaCha20
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

enum class VideoQuality(val wireValue: Int, val label: String, val targetWidth: Int, val targetHeight: Int) {
    Q_360P(1, "360p", 640, 360),
    Q_2K(3, "2K", 2304, 1296),
}

enum class PtzDirection(val operation: Int) {
    LEFT(1),
    RIGHT(2),
    UP(3),
    DOWN(4),
}

/**
 * MISS 3.2.7.0 protocol codec with hard anti-brick opcode allowlist and PTZ cooldown guard.
 */
object MissProtocol {
    const val CMD_AUTH_REQ = 0x100
    const val CMD_AUTH_RESP = 0x101
    const val CMD_VIDEO_START = 0x102
    const val CMD_VIDEO_STOP = 0x103
    const val CMD_AUDIO_START = 0x104
    const val CMD_AUDIO_STOP = 0x105
    const val CMD_PTZ_REQ = 0x112
    const val CMD_PTZ_RESP = 0x113
    const val CMD_ENC_WRAPPER = 0x1001

    const val CODEC_H264 = 4
    const val CODEC_HEVC = 5

    const val PTZ_COOLDOWN_MS = 350L

    /** Strict anti-brick allowlist: all RDT, MIoT write, OTA, reboot, reset, format commands rejected. */
    val ALLOWED_COMMANDS: Set<Int> = setOf(
        CMD_AUTH_REQ,
        CMD_AUTH_RESP,
        CMD_VIDEO_START,
        CMD_VIDEO_STOP,
        CMD_AUDIO_START,
        CMD_AUDIO_STOP,
        CMD_PTZ_REQ,
        CMD_PTZ_RESP,
    )

    data class UnwrappedCommand(val opcode: Int, val payload: ByteArray)

    data class ParsedMediaFrame(
        val codec: Int,
        val ptsUs: Long,
        val plainBytes: ByteArray,
        val isVideo: Boolean,
        val isAudio: Boolean,
    )

    private val random = SecureRandom()

    fun enforceAllowlist(cmd: Int) {
        if (cmd !in ALLOWED_COMMANDS) {
            throw SecurityException("Blocked disallowed MISS command: 0x${cmd.toString(16)}")
        }
    }

    fun buildAuthReqJson(clientPublicKeyHex: String, signHex: String): String =
        """{"public_key":"$clientPublicKeyHex","sign":"$signHex","uuid":"","support_encrypt":0}"""

    fun buildVideoStartJson(quality: VideoQuality): String =
        """{"videoquality":${quality.wireValue},"subtype":${quality.wireValue},"enableaudio":1}"""

    fun buildEmptyJson(): String = "{}"

    fun buildPtzJson(direction: PtzDirection): String =
        """{"operation":${direction.operation}}"""

    /**
     * Exact MISS ChaCha20 seal (RFC 8439, counter = 0, iv = [0,0,0,0] + nonce8).
     * Wire layout: nonce8 || ciphertext.
     */
    fun sealRaw(
        sessionKey: ByteArray,
        plaintext: ByteArray,
        explicitNonce8: ByteArray? = null,
    ): ByteArray {
        val nonce8 = explicitNonce8?.copyOf() ?: ByteArray(8).also { random.nextBytes(it) }
        require(nonce8.size == 8) { "MISS nonce must be 8 bytes" }
        val iv12 = ChaCha20.buildMissIv(nonce8)
        val ciphertext = ChaCha20.process(sessionKey, iv12, initialCounter = 0, input = plaintext)
        return ByteArray(8 + ciphertext.size).apply {
            System.arraycopy(nonce8, 0, this, 0, 8)
            System.arraycopy(ciphertext, 0, this, 8, ciphertext.size)
        }
    }

    /**
     * Exact MISS ChaCha20 unseal (RFC 8439, counter = 0, iv = [0,0,0,0] + sealed[0..7]).
     */
    fun unsealRaw(
        sessionKey: ByteArray,
        wirePayload: ByteArray,
    ): ByteArray {
        require(wirePayload.size >= 8) { "MISS encrypted payload shorter than 8-byte nonce" }
        val nonce8 = wirePayload.copyOfRange(0, 8)
        val ciphertext = wirePayload.copyOfRange(8, wirePayload.size)
        val iv12 = ChaCha20.buildMissIv(nonce8)
        return ChaCha20.process(sessionKey, iv12, initialCounter = 0, input = ciphertext)
    }

    fun seal(
        cmd: Int,
        sessionKey: ByteArray,
        plaintext: ByteArray,
        explicitNonce8: ByteArray? = null,
    ): ByteArray {
        enforceAllowlist(cmd)
        return sealRaw(sessionKey, plaintext, explicitNonce8)
    }

    fun unseal(
        cmd: Int,
        sessionKey: ByteArray,
        wirePayload: ByteArray,
    ): ByteArray {
        enforceAllowlist(cmd)
        return unsealRaw(sessionKey, wirePayload)
    }

    /**
     * Wraps a post-auth command inside MISS outer opcode `0x1001`:
     * `plain = [BE32 op][jsonBodyBytes]`, `sealed = sealRaw(sessionKey, plain)`.
     */
    fun wrapEncryptedCommand(
        op: Int,
        sessionKey: ByteArray,
        jsonBodyBytes: ByteArray,
        explicitNonce8: ByteArray? = null,
    ): ByteArray {
        enforceAllowlist(op)
        val plain = ByteArray(4 + jsonBodyBytes.size)
        plain[0] = ((op ushr 24) and 0xFF).toByte()
        plain[1] = ((op ushr 16) and 0xFF).toByte()
        plain[2] = ((op ushr 8) and 0xFF).toByte()
        plain[3] = (op and 0xFF).toByte()
        System.arraycopy(jsonBodyBytes, 0, plain, 4, jsonBodyBytes.size)
        return sealRaw(sessionKey, plain, explicitNonce8)
    }

    fun unwrapEncryptedCommand(
        sessionKey: ByteArray,
        sealedPayload: ByteArray,
    ): UnwrappedCommand {
        val plain = unsealRaw(sessionKey, sealedPayload)
        require(plain.size >= 4) { "Unwrapped MISS command shorter than 4 bytes" }
        val op = readCommandOpcode(plain)
        return UnwrappedCommand(op, plain.copyOfRange(4, plain.size))
    }

    fun readCommandOpcode(frame: ByteArray): Int {
        if (frame.size < 4) return -1
        var cmd = readLe32(frame, 0)
        if ((cmd.toLong() and 0xFFFFFFFFL) > 0xFFFFL) {
            cmd = readBe32(frame, 0)
        }
        return cmd
    }

    fun isAuthOk(cmd: Int, responseJson: String): Boolean {
        if (cmd != CMD_AUTH_RESP) return false
        return Regex(""""result"\s*:\s*"success"""", RegexOption.IGNORE_CASE)
            .containsMatchIn(responseJson)
    }

    /**
     * Parses and decrypts a Channel 2 (`CH_MEDIA_RX`) reassembled frame:
     * `hdr = frame[0..31]`, `plain = unsealRaw(sessionKey, frame[32..size])`,
     * `codec = LE32(hdr, 4)`, `tsMs = LE32(hdr, 8)`.
     * Decrypts BEFORE checking Annex-B start codes.
     */
    fun parseMediaFrame(
        frame: ByteArray,
        sessionKey: ByteArray,
        fallbackPtsUs: Long = System.nanoTime() / 1000L,
    ): ParsedMediaFrame? {
        if (frame.size < 32 + 8) return null
        val codec = readLe32(frame, 4)
        val tsMs = readLe32(frame, 8).toLong() and 0xFFFFFFFFL
        val ptsUs = if (tsMs > 0L) tsMs * 1000L else fallbackPtsUs
        val sealedPayload = frame.copyOfRange(32, frame.size)
        val plain = unsealRaw(sessionKey, sealedPayload)
        if (plain.isEmpty()) return null
        val isVideo = codec == CODEC_HEVC || hasHevcAnnexBStartCode(plain)
        val isAudio = codec != CODEC_HEVC && codec != CODEC_H264 && !isVideo
        return ParsedMediaFrame(
            codec = codec,
            ptsUs = ptsUs,
            plainBytes = plain,
            isVideo = isVideo,
            isAudio = isAudio,
        )
    }

    fun hasHevcAnnexBStartCode(data: ByteArray): Boolean {
        if (data.size < 5) return false
        val nalOffset = when {
            data[0].toInt() == 0 && data[1].toInt() == 0 && data[2].toInt() == 1 -> 3
            data[0].toInt() == 0 && data[1].toInt() == 0 && data[2].toInt() == 0 && data[3].toInt() == 1 -> 4
            else -> return false
        }
        val nalHeader = data[nalOffset].toInt() and 0xFF
        val nalType = (nalHeader ushr 1) and 0x3F
        // HEVC VCL (0..31) or parameter sets / AUD / SEI (32..40)
        return (nalHeader and 0x80) == 0 && nalType in 0..40
    }

    private fun readLe32(data: ByteArray, offset: Int): Int =
        (data[offset].toInt() and 0xFF) or
            ((data[offset + 1].toInt() and 0xFF) shl 8) or
            ((data[offset + 2].toInt() and 0xFF) shl 16) or
            ((data[offset + 3].toInt() and 0xFF) shl 24)

    private fun readBe32(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 24) or
            ((data[offset + 1].toInt() and 0xFF) shl 16) or
            ((data[offset + 2].toInt() and 0xFF) shl 8) or
            (data[offset + 3].toInt() and 0xFF)
}

/**
 * Enforces 1-in-flight + 350ms cooldown per camera for MISS 0x112 PTZ commands.
 */
class PtzRateLimiter(
    private val cooldownMs: Long = MissProtocol.PTZ_COOLDOWN_MS,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private class CameraGate {
        val inFlight = AtomicBoolean(false)
        val lastCompletedAtMs = AtomicLong(0L)
    }

    private val gates = ConcurrentHashMap<String, CameraGate>()

    fun tryAcquire(cameraId: String): Boolean {
        val gate = gates.computeIfAbsent(cameraId) { CameraGate() }
        val now = clockMs()
        val last = gate.lastCompletedAtMs.get()
        if (last != 0L && now - last < cooldownMs) {
            return false
        }
        return gate.inFlight.compareAndSet(false, true)
    }

    fun release(cameraId: String) {
        val gate = gates[cameraId] ?: return
        gate.lastCompletedAtMs.set(clockMs())
        gate.inFlight.set(false)
    }

    fun reset(cameraId: String) {
        gates.remove(cameraId)
    }
}
