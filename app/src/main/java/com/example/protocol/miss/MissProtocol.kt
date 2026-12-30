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

    const val CODEC_HEVC = 1006
    const val CODEC_OPUS = 1032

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

    private val random = SecureRandom()

    fun enforceAllowlist(cmd: Int) {
        if (cmd !in ALLOWED_COMMANDS) {
            throw SecurityException("Blocked disallowed MISS command: 0x${cmd.toString(16)}")
        }
    }

    fun buildAuthReqJson(clientPublicKeyHex: String, signHex: String): String =
        """{"public_key":"$clientPublicKeyHex","sign":"$signHex","uuid":"","support_encrypt":0}"""

    fun buildVideoStartJson(quality: VideoQuality): String =
        """{"videoquality":${quality.wireValue},"subtype":1,"enableaudio":0}"""

    fun buildEmptyJson(): String = "{}"

    fun buildPtzJson(direction: PtzDirection): String =
        """{"operation":${direction.operation}}"""

    /**
     * Seals a MISS payload using ChaCha20 with 12-byte IV [0,0,0,0,nonce0..nonce7]
     * and wire layout: nonce8 + ciphertext.
     */
    fun seal(
        cmd: Int,
        sessionKey: ByteArray,
        plaintext: ByteArray,
        explicitNonce8: ByteArray? = null,
    ): ByteArray {
        enforceAllowlist(cmd)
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
     * Unseals a MISS frame with wire layout nonce8 + ciphertext.
     */
    fun unseal(
        cmd: Int,
        sessionKey: ByteArray,
        wirePayload: ByteArray,
    ): ByteArray {
        enforceAllowlist(cmd)
        require(wirePayload.size >= 8) { "MISS encrypted payload shorter than 8-byte nonce" }
        val nonce8 = wirePayload.copyOfRange(0, 8)
        val ciphertext = wirePayload.copyOfRange(8, wirePayload.size)
        val iv12 = ChaCha20.buildMissIv(nonce8)
        return ChaCha20.process(sessionKey, iv12, initialCounter = 0, input = ciphertext)
    }

    fun isAuthOk(cmd: Int, responseJson: String): Boolean {
        if (cmd != CMD_AUTH_RESP) return false
        val normalized = responseJson.lowercase()
        return normalized.contains("\"result\":0") ||
            normalized.contains("\"result\":\"0\"") ||
            normalized.contains("\"code\":0") ||
            normalized.contains("\"status\":0") ||
            normalized.contains("ok")
    }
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
