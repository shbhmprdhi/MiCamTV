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
import com.example.security.MicamTrace
import kotlinx.coroutines.CancellationException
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
    val activeQuality: VideoQuality = VideoQuality.Q_360P,
    val isMuted: Boolean = true,
    val lastPtzPulse: PtzDirection? = null,
)

/**
 * Manages one Xiaomi MJSXJ18CM camera's local-LAN CS2 transport, MISS crypto auth,
 * quality policy (strictly 360p in dual-camera Spotlight and PiP; 2K only in single-camera
 * Fullscreen with auto-fallback to 360p + 15s retry cooldown), lazy Opus audio,
 * anti-overheat 3s transition guard, 8s zero-video watchdog, and PTZ 350ms rate limiter.
 *
 * All socket I/O, Opus start/release, and MediaCodec work stay strictly off the main thread.
 */
class CameraStreamSession(
    val camera: CameraRecord,
    val camLabel: String,
    private val ptzLimiter: PtzRateLimiter = PtzRateLimiter(),
    private val onAuthRejected: (String) -> Unit,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(
        CameraStreamUiState(cameraId = camera.did, name = camera.name),
    )
    val state: StateFlow<CameraStreamUiState> = _state.asStateFlow()

    private val guard = StreamLifecycleGuard()

    private val opusPlayer = OpusAudioPlayer()
    private val decoder = HevcDecoderLadder(
        camLabel = camLabel,
        onFirstFrameRendered = { renderedQuality ->
            guard.markLive()
            emitState(
                _state.value.copy(
                    status = StreamStatus.LIVE,
                    activeQuality = renderedQuality,
                ),
            )
            MicamTrace.logQuality(
                camLabel = camLabel,
                requested = currentQuality.label,
                actual = renderedQuality.label,
                txCmd = "rx_video",
                reason = "first_frame",
                site = "decoder",
            )
            if (renderedQuality == VideoQuality.Q_360P && allow2KUpgrade && !pipForced360p) {
                scheduleUpgradeBackTo2K()
            }
        },
        onQualityStalled = { stalledQuality ->
            if (stalledQuality == VideoQuality.Q_2K) {
                MicamTrace.logQuality(
                    camLabel = camLabel,
                    requested = VideoQuality.Q_2K.label,
                    actual = VideoQuality.Q_360P.label,
                    txCmd = "0x102",
                    reason = "hw_stall_fallback",
                    site = "decoder",
                )
                switchQuality(VideoQuality.Q_360P, reason = "hw_stall_fallback", site = "decoder")
            } else {
                triggerReconnect()
            }
        },
        onFirstIdrSeen = { bytes ->
            if (firstIdrLogged.compareAndSet(false, true)) {
                val dur = (System.currentTimeMillis() - connectStartedAtMs.get()).coerceAtLeast(0L)
                MicamTrace.logMiss(camLabel, "rx_first_idr", bytes = bytes, durMs = dur)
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
    private var allow2KUpgrade = false

    @Volatile
    private var currentQuality = VideoQuality.Q_360P

    @Volatile
    private var lastQualitySwitchAtMs = 0L

    private val lastVideoFrameAtMs = AtomicLong(0L)
    private val connectStartedAtMs = AtomicLong(0L)
    private val firstPacketLogged = AtomicBoolean(false)
    private val firstIdrLogged = AtomicBoolean(false)
    private val watchdogRetried = AtomicBoolean(false)

    private var connectJob: Job? = null
    private var reconnectJob: Job? = null
    private var watchdogJob: Job? = null
    private var upgradeJob: Job? = null
    private var ptzPulseJob: Job? = null

    fun attachSurface(surface: Surface?, step: String = if (surface != null) "available" else "null") {
        MicamTrace.logSurface(camLabel, step)
        decoder.attachSurface(surface)
    }

    fun logSurfaceDestroyed() {
        MicamTrace.logSurface(camLabel, "destroyed")
    }

    fun isRunningOrPending(): Boolean = guard.isRunningOrPending()

    /**
     * Spotlight dual-camera policy: strictly 360p (`videoquality=1, enableaudio=0`) with
     * zero automatic 2K upgrade so two 2K streams never contend on 32-bit TV hardware.
     * Strictly idempotent: repeated calls with the same target while pending/connecting/live
     * or inside backoff return immediately without emitting 0x102 or 0x103.
     */
    fun startSpotlight360p(site: String = "policy") {
        val target = DesiredStreamTarget(
            mode = StreamMode.SPOTLIGHT,
            quality = VideoQuality.Q_360P,
            audioEnabled = false,
            active = true,
        )
        when (guard.requestStart(target)) {
            StartDecision.NO_OP, StartDecision.BLOCKED_BY_BACKOFF -> return
            StartDecision.SWITCH_QUALITY -> {
                pipForced360p = false
                allow2KUpgrade = false
                upgradeJob?.cancel()
                reconnectJob?.cancel()
                setMuted(true)
                switchQuality(VideoQuality.Q_360P, reason = "spotlight_cap", site = site, bypassGuard = true)
            }
            StartDecision.START_FRESH -> {
                pipForced360p = false
                allow2KUpgrade = false
                upgradeJob?.cancel()
                reconnectJob?.cancel()
                setMuted(true)
                currentQuality = VideoQuality.Q_360P
                MicamTrace.logQuality(camLabel, "360p", "pending", "0x102", "spotlight_cap", site = site)
                connectAndStream(VideoQuality.Q_360P)
            }
        }
    }

    /**
     * Exiting Fullscreen back to Spotlight: downgrade active camera to 360p and release audio
     * BEFORE reconnecting the secondary camera at 360p.
     */
    fun downgradeToSpotlight360p(site: String = "policy") {
        val target = DesiredStreamTarget(
            mode = StreamMode.SPOTLIGHT,
            quality = VideoQuality.Q_360P,
            audioEnabled = false,
            active = true,
        )
        when (guard.requestStart(target)) {
            StartDecision.NO_OP, StartDecision.BLOCKED_BY_BACKOFF -> return
            StartDecision.SWITCH_QUALITY -> {
                pipForced360p = false
                allow2KUpgrade = false
                upgradeJob?.cancel()
                reconnectJob?.cancel()
                setMuted(true)
                if (authed && transport?.isConnected == true) {
                    switchQuality(VideoQuality.Q_360P, reason = "return_spotlight_downgrade", site = site, bypassGuard = true)
                } else {
                    currentQuality = VideoQuality.Q_360P
                    decoder.setTargetQuality(VideoQuality.Q_360P)
                    emitState(_state.value.copy(activeQuality = VideoQuality.Q_360P))
                    if (connectJob?.isActive != true) {
                        MicamTrace.logQuality(camLabel, "360p", "pending", "0x102", "return_spotlight_downgrade", site = site)
                        connectAndStream(VideoQuality.Q_360P)
                    }
                }
            }
            StartDecision.START_FRESH -> {
                pipForced360p = false
                allow2KUpgrade = false
                upgradeJob?.cancel()
                reconnectJob?.cancel()
                setMuted(true)
                currentQuality = VideoQuality.Q_360P
                decoder.setTargetQuality(VideoQuality.Q_360P)
                emitState(_state.value.copy(activeQuality = VideoQuality.Q_360P))
                MicamTrace.logQuality(camLabel, "360p", "pending", "0x102", "return_spotlight_downgrade", site = site)
                connectAndStream(VideoQuality.Q_360P)
            }
        }
    }

    /**
     * Single-camera Fullscreen policy: enables 2K (`videoquality=3`) with automatic HW stall
     * fallback to 360p and 15s retry cooldown only while in Fullscreen.
     */
    fun startFullscreen2K(site: String = "policy") {
        val target = DesiredStreamTarget(
            mode = StreamMode.FULLSCREEN,
            quality = VideoQuality.Q_2K,
            audioEnabled = false,
            active = true,
        )
        when (guard.requestStart(target)) {
            StartDecision.NO_OP, StartDecision.BLOCKED_BY_BACKOFF -> return
            StartDecision.SWITCH_QUALITY -> {
                pipForced360p = false
                allow2KUpgrade = true
                reconnectJob?.cancel()
                if (authed && transport?.isConnected == true) {
                    switchQuality(VideoQuality.Q_2K, reason = "fullscreen_upgrade", site = site, bypassGuard = true)
                } else {
                    currentQuality = VideoQuality.Q_2K
                    decoder.setTargetQuality(VideoQuality.Q_2K)
                    emitState(_state.value.copy(activeQuality = VideoQuality.Q_2K))
                    if (connectJob?.isActive != true) {
                        MicamTrace.logQuality(camLabel, "2K", "pending", "0x102", "fullscreen_upgrade", site = site)
                        connectAndStream(VideoQuality.Q_2K)
                    }
                }
            }
            StartDecision.START_FRESH -> {
                pipForced360p = false
                allow2KUpgrade = true
                reconnectJob?.cancel()
                currentQuality = VideoQuality.Q_2K
                MicamTrace.logQuality(camLabel, "2K", "pending", "0x102", "fullscreen_upgrade", site = site)
                connectAndStream(VideoQuality.Q_2K)
            }
        }
    }

    fun forcePip360p(site: String = "policy") {
        startPip360pOnly(site = site)
    }

    /**
     * Cold-start / direct-PiP entry: dials ONLY 360p (videoquality=1, enableaudio=0)
     * without ever opening 2K first. Idempotent if already connecting or live in 360p PiP.
     */
    fun startPip360pOnly(site: String = "policy") {
        val target = DesiredStreamTarget(
            mode = StreamMode.PIP,
            quality = VideoQuality.Q_360P,
            audioEnabled = false,
            active = true,
        )
        when (guard.requestStart(target)) {
            StartDecision.NO_OP, StartDecision.BLOCKED_BY_BACKOFF -> return
            StartDecision.SWITCH_QUALITY -> {
                pipForced360p = true
                allow2KUpgrade = false
                upgradeJob?.cancel()
                reconnectJob?.cancel()
                setMuted(true)
                if (authed && transport?.isConnected == true) {
                    switchQuality(VideoQuality.Q_360P, reason = "pip_360p", site = site, bypassGuard = true)
                } else {
                    currentQuality = VideoQuality.Q_360P
                    decoder.setTargetQuality(VideoQuality.Q_360P)
                    emitState(_state.value.copy(activeQuality = VideoQuality.Q_360P))
                    if (connectJob?.isActive != true) {
                        MicamTrace.logQuality(camLabel, "360p", "pending", "0x102", "pip_360p", site = site)
                        connectAndStream(VideoQuality.Q_360P)
                    }
                }
            }
            StartDecision.START_FRESH -> {
                pipForced360p = true
                allow2KUpgrade = false
                upgradeJob?.cancel()
                reconnectJob?.cancel()
                currentQuality = VideoQuality.Q_360P
                setMuted(true)
                MicamTrace.logQuality(camLabel, "360p", "pending", "0x102", "pip_360p", site = site)
                connectAndStream(VideoQuality.Q_360P)
            }
        }
    }

    fun exitPipTo2K(site: String = "policy") {
        startFullscreen2K(site = site)
    }

    fun switchQuality(
        target: VideoQuality,
        reason: String = "manual",
        site: String = "policy",
        bypassGuard: Boolean = false,
    ) {
        val now = System.currentTimeMillis()
        // Anti-overheat rule: avoid overlapping duplicate transitions within 3s
        if (!bypassGuard && currentQuality == target && now - lastQualitySwitchAtMs < TRANSITION_GUARD_MS) return
        if (target == VideoQuality.Q_2K && (!allow2KUpgrade || pipForced360p)) return
        lastQualitySwitchAtMs = now
        currentQuality = target
        decoder.setTargetQuality(target)
        emitState(_state.value.copy(activeQuality = target))
        MicamTrace.logQuality(camLabel, target.label, "switching", "0x102", reason, site = site)

        val tx = transport
        val key = sessionKey
        if (tx != null && tx.isConnected && key != null && authed) {
            scope.launch {
                MicamTrace.section("miss.tx_102") {
                    val startJson = MissProtocol.buildVideoStartJson(target).toByteArray(Charsets.UTF_8)
                    val sealed = MissProtocol.seal(MissProtocol.CMD_VIDEO_START, key, startJson)
                    val ok = tx.sendMissCommand(MissProtocol.CMD_VIDEO_START, sealed)
                    val dur = (System.currentTimeMillis() - connectStartedAtMs.get()).coerceAtLeast(0L)
                    MicamTrace.logMiss(
                        camLabel,
                        "tx_102_sent",
                        bytes = sealed.size,
                        durMs = dur,
                        err = if (ok) "" else "tx_failed",
                    )
                    lastVideoFrameAtMs.set(System.currentTimeMillis())
                }
            }
        }
    }

    fun setMuted(muted: Boolean) {
        if (_state.value.isMuted == muted && opusPlayer.isActive == !muted) return
        emitState(_state.value.copy(isMuted = muted))
        val tx = transport
        val key = sessionKey
        if (muted) {
            scope.launch {
                opusPlayer.stopAndRelease()
                if (tx != null && tx.isConnected && key != null && authed) {
                    val sealed = MissProtocol.seal(
                        MissProtocol.CMD_AUDIO_STOP,
                        key,
                        MissProtocol.buildEmptyJson().toByteArray(Charsets.UTF_8),
                    )
                    tx.sendMissCommand(MissProtocol.CMD_AUDIO_STOP, sealed)
                }
            }
        } else {
            scope.launch {
                opusPlayer.start()
                if (tx != null && tx.isConnected && key != null && authed) {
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
        emitState(_state.value.copy(lastPtzPulse = direction))
        ptzPulseJob = scope.launch {
            delay(320L)
            emitState(_state.value.copy(lastPtzPulse = null))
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

    /**
     * Non-blocking teardown: cancels coroutines, schedules MediaCodec & Opus release off the main
     * thread, and sends TX 0x103/0x105 + bounded socket close on a daemon thread.
     */
    fun stopStreaming(sendStopCommand: Boolean = true, reason: String = "stop", site: String = "policy") {
        val hadWork = guard.desiredTarget.active ||
            guard.isRunningOrPending() ||
            connectJob?.isActive == true ||
            reconnectJob?.isActive == true ||
            transport != null ||
            opusPlayer.isActive
        guard.markStoppedByUser()
        connectJob?.cancel()
        reconnectJob?.cancel()
        watchdogJob?.cancel()
        upgradeJob?.cancel()
        ptzPulseJob?.cancel()
        authed = false
        if (!hadWork) {
            emitState(_state.value.copy(status = StreamStatus.IDLE, isMuted = true, lastPtzPulse = null))
            return
        }
        decoder.stopCodec()
        val tx = transport
        transport = null
        val keyCopy = sessionKey?.copyOf()
        val hadAudio = opusPlayer.isActive
        MicamTrace.logQuality(camLabel, "none", "stopped", "0x103", reason, site = site)
        if (tx != null || hadAudio) {
            Thread({
                MicamTrace.section("miss.tx_103") {
                    try {
                        opusPlayer.stopAndRelease()
                        if (tx != null && sendStopCommand && tx.isConnected && keyCopy != null) {
                            runCatching {
                                if (hadAudio) {
                                    val stopAudio = MissProtocol.seal(
                                        MissProtocol.CMD_AUDIO_STOP,
                                        keyCopy,
                                        MissProtocol.buildEmptyJson().toByteArray(Charsets.UTF_8),
                                    )
                                    tx.sendMissCommand(MissProtocol.CMD_AUDIO_STOP, stopAudio)
                                }
                                val stopVideo = MissProtocol.seal(
                                    MissProtocol.CMD_VIDEO_STOP,
                                    keyCopy,
                                    MissProtocol.buildEmptyJson().toByteArray(Charsets.UTF_8),
                                )
                                tx.sendMissCommand(MissProtocol.CMD_VIDEO_STOP, stopVideo)
                            }
                        }
                    } finally {
                        keyCopy?.fill(0)
                        runCatching { tx?.close() }
                    }
                }
            }, "cs2-stop-$camLabel").apply {
                isDaemon = true
                start()
            }
        } else {
            keyCopy?.fill(0)
        }
        emitState(_state.value.copy(status = StreamStatus.IDLE, isMuted = true, lastPtzPulse = null))
    }

    fun release(site: String = "dispose") {
        stopStreaming(sendStopCommand = true, reason = "release", site = site)
        decoder.release()
        sessionKey?.fill(0)
        sessionKey = null
        scope.cancel()
    }

    private fun emitState(next: CameraStreamUiState) {
        if (_state.value != next) {
            _state.value = next
        }
    }

    private fun connectAndStream(targetQuality: VideoQuality) {
        val startMs = System.currentTimeMillis()
        connectStartedAtMs.set(startMs)
        firstPacketLogged.set(false)
        firstIdrLogged.set(false)

        val ticket = camera.ticket
        val key = sessionKey
        if (ticket == null || key == null) {
            val code = if (ticket == null) "null_ticket" else "bad_key"
            MicamTrace.logCs2(camLabel, "ticket_err", code = code, durMs = 0L)
            guard.markFailure(isAuthFailure = true)
            emitState(_state.value.copy(status = StreamStatus.AUTH_EXPIRED))
            onAuthRejected(camera.did)
            return
        }

        connectJob?.cancel()
        watchdogJob?.cancel()
        guard.markConnecting()
        MicamTrace.logCs2(camLabel, "connect_start", durMs = 0L)
        connectJob = scope.launch {
            try {
                emitState(
                    _state.value.copy(
                        status = if (watchdogRetried.get()) StreamStatus.RECONNECTING else StreamStatus.CONNECTING,
                        activeQuality = targetQuality,
                    ),
                )
                runCatching { transport?.close() }
                val tx = Cs2LanTransport(
                    expectedUid = ticket.p2pId,
                    cachedLocalIp = camera.localIp.ifBlank { null },
                    fallbackPort = ticket.port,
                    onTraceStep = { step, detail ->
                        val dur = (System.currentTimeMillis() - connectStartedAtMs.get()).coerceAtLeast(0L)
                        if (step == "connect_ok") {
                            MicamTrace.logCs2(camLabel, "connect_ok", code = detail, durMs = dur)
                        } else {
                            MicamTrace.logCs2(camLabel, "connect_err", durMs = dur, err = detail)
                        }
                    },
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
                        val dur = (System.currentTimeMillis() - connectStartedAtMs.get()).coerceAtLeast(0L)
                        MicamTrace.logCs2(camLabel, "connect_err", durMs = dur, err = reason)
                        Log.d(TAG, LogSanitizer.sanitize("Stream disconnected: $reason"))
                        if (guard.desiredTarget.active && _state.value.status != StreamStatus.IDLE) {
                            emitState(_state.value.copy(status = StreamStatus.RECONNECTING))
                            scheduleReconnectWithBackoff("disconnected")
                        }
                    }
                })

                if (!connected) {
                    emitState(_state.value.copy(status = StreamStatus.OFFLINE))
                    if (guard.desiredTarget.active) {
                        scheduleReconnectWithBackoff("connect_failed")
                    }
                    return@launch
                }

                // Send MISS 0x100 auth handshake
                MicamTrace.section("miss.auth") {
                    val authJson = MissProtocol.buildAuthReqJson(ticket.clientPublicKeyHex, ticket.signHex)
                        .toByteArray(Charsets.UTF_8)
                    val sealedAuth = MissProtocol.seal(MissProtocol.CMD_AUTH_REQ, key, authJson)
                    val ok = tx.sendMissCommand(MissProtocol.CMD_AUTH_REQ, sealedAuth)
                    if (!ok) {
                        val dur = (System.currentTimeMillis() - connectStartedAtMs.get()).coerceAtLeast(0L)
                        MicamTrace.logMiss(camLabel, "auth_err", durMs = dur, err = "tx_100_failed")
                    }
                }
                startZeroVideoWatchdog()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                val dur = (System.currentTimeMillis() - connectStartedAtMs.get()).coerceAtLeast(0L)
                val err = t.javaClass.simpleName
                MicamTrace.logCs2(camLabel, "connect_err", durMs = dur, err = err)
                Log.w(TAG, LogSanitizer.sanitize("Stream connect failed: $err"))
                emitState(_state.value.copy(status = StreamStatus.OFFLINE))
                if (guard.desiredTarget.active) {
                    scheduleReconnectWithBackoff("connect_exception")
                }
            }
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
                val plaintext = try {
                    MissProtocol.unseal(frame.cmd, key, frame.payload)
                } catch (e: Exception) {
                    if (frame.cmd == MissProtocol.CMD_AUTH_RESP) {
                        val dur = (System.currentTimeMillis() - connectStartedAtMs.get()).coerceAtLeast(0L)
                        MicamTrace.logMiss(camLabel, "auth_err", durMs = dur, err = "unseal_${e.javaClass.simpleName}")
                    }
                    return
                }
                val jsonStr = String(plaintext, Charsets.UTF_8)
                when (frame.cmd) {
                    MissProtocol.CMD_AUTH_RESP -> {
                        val dur = (System.currentTimeMillis() - connectStartedAtMs.get()).coerceAtLeast(0L)
                        if (MissProtocol.isAuthOk(frame.cmd, jsonStr)) {
                            authed = true
                            lastVideoFrameAtMs.set(System.currentTimeMillis())
                            MicamTrace.logMiss(camLabel, "auth_ok", durMs = dur)
                            decoder.setTargetQuality(currentQuality)
                            MicamTrace.section("miss.tx_102") {
                                val startJson = MissProtocol.buildVideoStartJson(currentQuality)
                                    .toByteArray(Charsets.UTF_8)
                                val sealed = MissProtocol.seal(MissProtocol.CMD_VIDEO_START, key, startJson)
                                val ok = tx.sendMissCommand(MissProtocol.CMD_VIDEO_START, sealed)
                                MicamTrace.logMiss(
                                    camLabel,
                                    "tx_102_sent",
                                    bytes = sealed.size,
                                    durMs = (System.currentTimeMillis() - connectStartedAtMs.get()).coerceAtLeast(0L),
                                    err = if (ok) "" else "tx_failed",
                                )
                            }
                        } else {
                            authed = false
                            MicamTrace.logMiss(camLabel, "auth_err", durMs = dur, err = "rejected")
                            guard.markFailure(isAuthFailure = true)
                            emitState(_state.value.copy(status = StreamStatus.AUTH_EXPIRED))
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
                if (firstPacketLogged.compareAndSet(false, true)) {
                    val dur = (System.currentTimeMillis() - connectStartedAtMs.get()).coerceAtLeast(0L)
                    MicamTrace.logMiss(camLabel, "rx_first_packet", bytes = payload.bytes.size, durMs = dur)
                }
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
                        Log.w(TAG, "Zero-video watchdog triggered (8s); scheduling backoff reconnect")
                        scheduleReconnectWithBackoff("zero_video_watchdog")
                    } else {
                        emitState(_state.value.copy(status = StreamStatus.RECONNECTING))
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
            if (allow2KUpgrade && !pipForced360p && _state.value.status == StreamStatus.LIVE && currentQuality == VideoQuality.Q_360P) {
                switchQuality(VideoQuality.Q_2K, reason = "fullscreen_upgrade", site = "retry_2k")
            }
        }
    }

    private fun scheduleReconnectWithBackoff(reason: String) {
        if (!guard.desiredTarget.active) return
        val delayMs = guard.markFailure(isAuthFailure = false)
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            MicamTrace.logQuality(camLabel, currentQuality.label, "backoff_${delayMs}ms", "wait", reason, site = "backoff")
            delay(delayMs)
            if (guard.desiredTarget.active && guard.canRetryNow() &&
                guard.requestStart(guard.desiredTarget) == StartDecision.START_FRESH
            ) {
                connectAndStream(currentQuality)
            }
        }
    }

    private fun triggerReconnect() {
        if (watchdogRetried.compareAndSet(false, true)) {
            scheduleReconnectWithBackoff("stall_reconnect")
        }
    }

    companion object {
        private const val TAG = "CameraStreamSession"
        private const val ZERO_VIDEO_WATCHDOG_MS = 8_000L
        private const val UPGRADE_COOLDOWN_MS = 15_000L
        private const val TRANSITION_GUARD_MS = 3_000L
    }
}
