package com.example.media

import android.util.Log
import android.view.Surface
import com.example.crypto.HexCodec
import com.example.data.vault.CameraRecord
import com.example.protocol.cs2.Cs2Framing
import com.example.protocol.cs2.Cs2LanTransport
import com.example.protocol.miss.MissProtocol
import com.example.protocol.miss.PtzDirection
import com.example.protocol.miss.PtzRateLimiter
import com.example.protocol.miss.VideoQuality
import com.example.security.LogSanitizer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

enum class StreamStatus {
    IDLE,
    CONNECTING,
    LIVE,
    RECONNECTING,
    AUTH_EXPIRED,
    OFFLINE,
}

data class CameraStreamUiState(
    val cameraId: String,
    val name: String,
    val status: StreamStatus = StreamStatus.IDLE,
    val activeQuality: VideoQuality = VideoQuality.Q_2K,
    val isMuted: Boolean = true,
    val lastPtzPulse: PtzDirection? = null,
)

/**
 * Manages one Xiaomi MJSXJ18CM camera's local-LAN CS2 transport, MISS crypto auth,
 * 2K-first HEVC decoder ladder (auto-fallback to 360p + 15s upgrade cooldown),
 * lazy Opus audio (muted by default), anti-overheat 3s transition guard,
 * 8s zero-video watchdog, and PTZ 350ms rate limiter.
 */
class CameraStreamSession(
    val camera: CameraRecord,
    private val ptzLimiter: PtzRateLimiter = PtzRateLimiter(),
    private val onAuthRejected: (String) -> Unit,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(
        CameraStreamUiState(cameraId = camera.did, name = camera.name),
    )
    val state: StateFlow<CameraStreamUiState> = _state.asStateFlow()

    private val opusPlayer = OpusAudioPlayer()
    private val decoder = HevcDecoderLadder(
        cameraId = camera.did,
        onFirstFrameRendered = { renderedQuality ->
            _state.value = _state.value.copy(
                status = StreamStatus.LIVE,
                activeQuality = renderedQuality,
            )
            if (renderedQuality == VideoQuality.Q_360P && !pipForced360p) {
                scheduleUpgradeBackTo2K()
            }
        },
        onQualityStalled = { stalledQuality ->
            if (stalledQuality == VideoQuality.Q_2K) {
                switchQuality(VideoQuality.Q_360P)
            } else {
                triggerReconnect()
            }
        },
    )

    @Volatile
    private var transport: Cs2LanTransport? = null

    @Volatile
    private var sessionKey: ByteArray? = camera.ticket?.sessionKeyHex?.takeIf { it.length == 64 }?.let {
        runCatching { HexCodec.decode(it) }.getOrNull()
    }

    @Volatile
    private var authed = false

    @Volatile
    private var pipForced360p = false

    @Volatile
    private var currentQuality = VideoQuality.Q_2K

    @Volatile
    private var lastQualitySwitchAtMs = 0L

    private val lastVideoFrameAtMs = AtomicLong(0L)
    private val watchdogRetried = AtomicBoolean(false)

    private var connectJob: Job? = null
    private var watchdogJob: Job? = null
    private var upgradeJob: Job? = null
    private var ptzPulseJob: Job? = null

    fun attachSurface(surface: Surface?) {
        decoder.attachSurface(surface)
    }

    fun start(preferredQuality: VideoQuality = VideoQuality.Q_2K) {
        currentQuality = preferredQuality
        pipForced360p = false
        if (connectJob?.isActive == true && authed) {
            if (_state.value.activeQuality != preferredQuality) {
                switchQuality(preferredQuality)
            }
            return
        }
        connectAndStream(preferredQuality)
    }

    fun forcePip360p() {
        pipForced360p = true
        upgradeJob?.cancel()
        setMuted(true)
        switchQuality(VideoQuality.Q_360P)
    }

    /**
     * Cold-start / direct-PiP entry: dials ONLY 360p (videoquality=1, enableaudio=0)
     * without ever opening 2K first. Idempotent if already connecting or live in 360p PiP.
     */
    fun startPip360pOnly() {
        pipForced360p = true
        upgradeJob?.cancel()
        currentQuality = VideoQuality.Q_360P
        setMuted(true)
        if (connectJob?.isActive == true || (authed && transport?.isConnected == true)) {
            if (_state.value.activeQuality != VideoQuality.Q_360P) {
                switchQuality(VideoQuality.Q_360P)
            }
            return
        }
        connectAndStream(VideoQuality.Q_360P)
    }

    fun exitPipTo2K() {
        pipForced360p = false
        switchQuality(VideoQuality.Q_2K)
    }

    fun switchQuality(target: VideoQuality) {
        val now = System.currentTimeMillis()
        // Anti-overheat rule: enforce clean replacement and avoid overlapping transitions > 3s
        if (currentQuality == target && now - lastQualitySwitchAtMs < TRANSITION_GUARD_MS) return
        lastQualitySwitchAtMs = now
        currentQuality = target
        decoder.setTargetQuality(target)
        _state.value = _state.value.copy(activeQuality = target)

        val tx = transport
        val key = sessionKey
        if (tx != null && tx.isConnected && key != null && authed) {
            scope.launch {
                val startJson = MissProtocol.buildVideoStartJson(target).toByteArray(Charsets.UTF_8)
                val sealed = MissProtocol.seal(MissProtocol.CMD_VIDEO_START, key, startJson)
                tx.sendMissCommand(MissProtocol.CMD_VIDEO_START, sealed)
                lastVideoFrameAtMs.set(System.currentTimeMillis())
            }
        }
    }

    fun setMuted(muted: Boolean) {
        if (_state.value.isMuted == muted && opusPlayer.isActive == !muted) return
        _state.value = _state.value.copy(isMuted = muted)
        val tx = transport
        val key = sessionKey
        if (muted) {
            opusPlayer.stopAndRelease()
            if (tx != null && tx.isConnected && key != null && authed) {
                scope.launch {
                    val sealed = MissProtocol.seal(
                        MissProtocol.CMD_AUDIO_STOP,
                        key,
                        MissProtocol.buildEmptyJson().toByteArray(Charsets.UTF_8),
                    )
                    tx.sendMissCommand(MissProtocol.CMD_AUDIO_STOP, sealed)
                }
            }
        } else {
            opusPlayer.start()
            if (tx != null && tx.isConnected && key != null && authed) {
                scope.launch {
                    val sealed = MissProtocol.seal(
                        MissProtocol.CMD_AUDIO_START,
                        key,
                        MissProtocol.buildEmptyJson().toByteArray(Charsets.UTF_8),
                    )
                    tx.sendMissCommand(MissProtocol.CMD_AUDIO_START, sealed)
                }
            }
        }
    }

    fun sendPtz(direction: PtzDirection) {
        val tx = transport ?: return
        val key = sessionKey ?: return
        if (!authed || !tx.isConnected) return
        if (!ptzLimiter.tryAcquire(camera.did)) return

        ptzPulseJob?.cancel()
        _state.value = _state.value.copy(lastPtzPulse = direction)
        ptzPulseJob = scope.launch {
            delay(320L)
            _state.value = _state.value.copy(lastPtzPulse = null)
        }

        scope.launch {
            try {
                val payload = MissProtocol.buildPtzJson(direction).toByteArray(Charsets.UTF_8)
                val sealed = MissProtocol.seal(MissProtocol.CMD_PTZ_REQ, key, payload)
                tx.sendMissCommand(MissProtocol.CMD_PTZ_REQ, sealed)
            } finally {
                ptzLimiter.release(camera.did)
            }
        }
    }

    fun stopStreaming(sendStopCommand: Boolean = true) {
        connectJob?.cancel()
        watchdogJob?.cancel()
        upgradeJob?.cancel()
        ptzPulseJob?.cancel()
        authed = false
        opusPlayer.stopAndRelease()
        decoder.stopCodec()
        val tx = transport
        transport = null
        val keyCopy = sessionKey?.copyOf()
        if (tx != null) {
            if (sendStopCommand && tx.isConnected && keyCopy != null) {
                Thread({
                    try {
                        runCatching {
                            val stopAudio = MissProtocol.seal(
                                MissProtocol.CMD_AUDIO_STOP,
                                keyCopy,
                                MissProtocol.buildEmptyJson().toByteArray(Charsets.UTF_8),
                            )
                            tx.sendMissCommand(MissProtocol.CMD_AUDIO_STOP, stopAudio)
                            val stopVideo = MissProtocol.seal(
                                MissProtocol.CMD_VIDEO_STOP,
                                keyCopy,
                                MissProtocol.buildEmptyJson().toByteArray(Charsets.UTF_8),
                            )
                            tx.sendMissCommand(MissProtocol.CMD_VIDEO_STOP, stopVideo)
                        }
                    } finally {
                        keyCopy.fill(0)
                        runCatching { tx.close() }
                    }
                }, "cs2-stop-${camera.did.takeLast(4)}").apply {
                    isDaemon = true
                    start()
                }
            } else {
                keyCopy?.fill(0)
                runCatching { tx.close() }
            }
        } else {
            keyCopy?.fill(0)
        }
        _state.value = _state.value.copy(status = StreamStatus.IDLE, isMuted = true, lastPtzPulse = null)
    }

    fun release() {
        stopStreaming(sendStopCommand = true)
        decoder.release()
        sessionKey?.fill(0)
        sessionKey = null
        scope.cancel()
    }

    private fun connectAndStream(targetQuality: VideoQuality) {
        val ticket = camera.ticket
        val key = sessionKey
        if (ticket == null || key == null) {
            _state.value = _state.value.copy(status = StreamStatus.AUTH_EXPIRED)
            onAuthRejected(camera.did)
            return
        }

        connectJob?.cancel()
        watchdogJob?.cancel()
        connectJob = scope.launch {
            _state.value = _state.value.copy(
                status = if (watchdogRetried.get()) StreamStatus.RECONNECTING else StreamStatus.CONNECTING,
                activeQuality = targetQuality,
            )
            runCatching { transport?.close() }
            val tx = Cs2LanTransport(
                expectedUid = ticket.p2pId,
                cachedLocalIp = camera.localIp.ifBlank { null },
                fallbackPort = ticket.port,
            )
            transport = tx
            val connected = tx.connect(object : Cs2LanTransport.FrameListener {
                override fun onFrame(generation: Long, frame: Cs2Framing.DecodedDrwFrame) {
                    if (generation != tx.currentGeneration) return
                    handleIncomingFrame(frame, tx, key)
                }

                override fun onDisconnected(generation: Long, reason: String) {
                    if (generation != tx.currentGeneration) return
                    authed = false
                    Log.d(TAG, LogSanitizer.sanitize("Stream disconnected: $reason"))
                    if (_state.value.status != StreamStatus.IDLE) {
                        _state.value = _state.value.copy(status = StreamStatus.RECONNECTING)
                    }
                }
            })

            if (!connected) {
                _state.value = _state.value.copy(status = StreamStatus.OFFLINE)
                return@launch
            }

            // Send MISS 0x100 auth handshake
            val authJson = MissProtocol.buildAuthReqJson(ticket.clientPublicKeyHex, ticket.signHex)
                .toByteArray(Charsets.UTF_8)
            val sealedAuth = MissProtocol.seal(MissProtocol.CMD_AUTH_REQ, key, authJson)
            tx.sendMissCommand(MissProtocol.CMD_AUTH_REQ, sealedAuth)
            startZeroVideoWatchdog()
        }
    }

    private fun handleIncomingFrame(
        frame: Cs2Framing.DecodedDrwFrame,
        tx: Cs2LanTransport,
        key: ByteArray,
    ) {
        when (frame.channel) {
            Cs2Framing.CH_CMD -> {
                if (frame.cmd !in MissProtocol.ALLOWED_COMMANDS) return
                val plaintext = runCatching {
                    MissProtocol.unseal(frame.cmd, key, frame.payload)
                }.getOrNull() ?: return
                val jsonStr = String(plaintext, Charsets.UTF_8)
                when (frame.cmd) {
                    MissProtocol.CMD_AUTH_RESP -> {
                        if (MissProtocol.isAuthOk(frame.cmd, jsonStr)) {
                            authed = true
                            lastVideoFrameAtMs.set(System.currentTimeMillis())
                            decoder.setTargetQuality(currentQuality)
                            val startJson = MissProtocol.buildVideoStartJson(currentQuality)
                                .toByteArray(Charsets.UTF_8)
                            val sealed = MissProtocol.seal(MissProtocol.CMD_VIDEO_START, key, startJson)
                            tx.sendMissCommand(MissProtocol.CMD_VIDEO_START, sealed)
                        } else {
                            authed = false
                            _state.value = _state.value.copy(status = StreamStatus.AUTH_EXPIRED)
                            onAuthRejected(camera.did)
                        }
                    }
                    MissProtocol.CMD_PTZ_RESP -> {
                        ptzLimiter.release(camera.did)
                    }
                }
            }

            Cs2Framing.CH_VIDEO -> {
                val payload = parseMediaPayload(frame.payload) ?: return
                lastVideoFrameAtMs.set(System.currentTimeMillis())
                watchdogRetried.set(false)
                decoder.submitFrame(payload.bytes, payload.ptsUs)
            }

            Cs2Framing.CH_AUDIO -> {
                if (_state.value.isMuted || !opusPlayer.isActive) return
                val payload = parseMediaPayload(frame.payload) ?: return
                opusPlayer.submitOpusPacket(payload.bytes, payload.ptsUs)
            }
        }
    }

    private data class MediaPayload(val bytes: ByteArray, val ptsUs: Long)

    private fun parseMediaPayload(raw: ByteArray): MediaPayload? {
        if (raw.isEmpty()) return null
        // MISS media frames often begin with a 16-byte header (codec/len/flags/timestamp)
        // or carry raw Annex-B directly starting with 00 00 00 01 / 00 00 01.
        if (raw.size >= 4 && raw[0].toInt() == 0 && raw[1].toInt() == 0 &&
            (raw[2].toInt() == 1 || (raw[2].toInt() == 0 && raw[3].toInt() == 1))
        ) {
            return MediaPayload(raw, System.nanoTime() / 1000L)
        }
        return if (raw.size > 16) {
            val ptsUs = runCatching {
                ByteBuffer.wrap(raw, 8, 8).long.takeIf { it > 0L } ?: (System.nanoTime() / 1000L)
            }.getOrDefault(System.nanoTime() / 1000L)
            MediaPayload(raw.copyOfRange(16, raw.size), ptsUs)
        } else {
            MediaPayload(raw, System.nanoTime() / 1000L)
        }
    }

    private fun startZeroVideoWatchdog() {
        watchdogJob?.cancel()
        lastVideoFrameAtMs.set(System.currentTimeMillis())
        watchdogJob = scope.launch {
            while (true) {
                delay(1_000L)
                val st = _state.value.status
                if (st == StreamStatus.IDLE || st == StreamStatus.AUTH_EXPIRED || st == StreamStatus.OFFLINE) {
                    break
                }
                val elapsed = System.currentTimeMillis() - lastVideoFrameAtMs.get()
                if (elapsed >= ZERO_VIDEO_WATCHDOG_MS) {
                    if (watchdogRetried.compareAndSet(false, true)) {
                        Log.w(TAG, "Zero-video watchdog triggered (8s); reconnecting locally once")
                        connectAndStream(currentQuality)
                    } else {
                        _state.value = _state.value.copy(status = StreamStatus.RECONNECTING)
                    }
                    break
                }
            }
        }
    }

    private fun scheduleUpgradeBackTo2K() {
        upgradeJob?.cancel()
        upgradeJob = scope.launch {
            delay(UPGRADE_COOLDOWN_MS)
            if (!pipForced360p && _state.value.status == StreamStatus.LIVE && currentQuality == VideoQuality.Q_360P) {
                switchQuality(VideoQuality.Q_2K)
            }
        }
    }

    private fun triggerReconnect() {
        if (watchdogRetried.compareAndSet(false, true)) {
            connectAndStream(currentQuality)
        }
    }

    companion object {
        private const val TAG = "CameraStreamSession"
        private const val ZERO_VIDEO_WATCHDOG_MS = 8_000L
        private const val UPGRADE_COOLDOWN_MS = 15_000L
        private const val TRANSITION_GUARD_MS = 3_000L
    }
}
