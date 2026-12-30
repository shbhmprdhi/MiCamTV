package com.example.media

import com.example.protocol.miss.VideoQuality

enum class StreamMode {
    IDLE,
    SPOTLIGHT,
    FULLSCREEN,
    PIP,
}

data class DesiredStreamTarget(
    val mode: StreamMode,
    val quality: VideoQuality,
    val audioEnabled: Boolean,
    val active: Boolean,
) {
    companion object {
        val IDLE = DesiredStreamTarget(
            mode = StreamMode.IDLE,
            quality = VideoQuality.Q_360P,
            audioEnabled = false,
            active = false,
        )
    }
}

enum class SessionPhase {
    IDLE,
    PENDING,
    CONNECTING,
    LIVE,
    BACKOFF,
    AUTH_FAILED,
}

enum class StartDecision {
    NO_OP,
    START_FRESH,
    SWITCH_QUALITY,
    BLOCKED_BY_BACKOFF,
}

/**
 * Pure-Kotlin, thread-safe idempotency and backoff state machine for a single camera session.
 *
 * Ensures duplicate `start()` calls (e.g., `onCreate` + `onStart` + recomposition) with the
 * same desired target become immediate no-ops (no `TX 0x103`, no `TX 0x102`, no duplicate logs),
 * and unexpected failures/auth rejections enforce bounded exponential backoff (>= 1500ms).
 */
class StreamLifecycleGuard(
    private val baseBackoffMs: Long = DEFAULT_BASE_BACKOFF_MS,
    private val maxBackoffMs: Long = DEFAULT_MAX_BACKOFF_MS,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    var desiredTarget: DesiredStreamTarget = DesiredStreamTarget.IDLE
        private set

    var phase: SessionPhase = SessionPhase.IDLE
        private set

    var failureCount: Int = 0
        private set

    var nextRetryAllowedAtMs: Long = 0L
        private set

    @Synchronized
    fun requestStart(target: DesiredStreamTarget): StartDecision {
        if (!target.active) {
            return StartDecision.NO_OP
        }
        val enforcedTarget = enforceQualityCap(target)
        val sameTarget = desiredTarget == enforcedTarget

        if (sameTarget && (phase == SessionPhase.PENDING || phase == SessionPhase.CONNECTING || phase == SessionPhase.LIVE)) {
            return StartDecision.NO_OP
        }

        if (phase == SessionPhase.AUTH_FAILED && clockMs() < nextRetryAllowedAtMs) {
            return StartDecision.BLOCKED_BY_BACKOFF
        }

        if (sameTarget && phase == SessionPhase.BACKOFF && clockMs() < nextRetryAllowedAtMs) {
            return StartDecision.BLOCKED_BY_BACKOFF
        }

        if (desiredTarget.active &&
            (phase == SessionPhase.PENDING || phase == SessionPhase.CONNECTING || phase == SessionPhase.LIVE)
        ) {
            val qualityChanged = desiredTarget.quality != enforcedTarget.quality
            desiredTarget = enforcedTarget
            return if (qualityChanged) StartDecision.SWITCH_QUALITY else StartDecision.NO_OP
        }

        desiredTarget = enforcedTarget
        phase = SessionPhase.PENDING
        return StartDecision.START_FRESH
    }

    @Synchronized
    fun markConnecting() {
        if (desiredTarget.active && phase != SessionPhase.LIVE) {
            phase = SessionPhase.CONNECTING
        }
    }

    @Synchronized
    fun markLive() {
        if (desiredTarget.active) {
            phase = SessionPhase.LIVE
            failureCount = 0
            nextRetryAllowedAtMs = 0L
        }
    }

    @Synchronized
    fun markFailure(isAuthFailure: Boolean): Long {
        failureCount++
        val delayMs = computeBackoffMs(failureCount)
        nextRetryAllowedAtMs = clockMs() + delayMs
        phase = if (isAuthFailure) SessionPhase.AUTH_FAILED else SessionPhase.BACKOFF
        return delayMs
    }

    @Synchronized
    fun markStoppedByUser() {
        desiredTarget = DesiredStreamTarget.IDLE
        phase = SessionPhase.IDLE
        failureCount = 0
        nextRetryAllowedAtMs = 0L
    }

    @Synchronized
    fun resetBackoffForNewTicket() {
        failureCount = 0
        nextRetryAllowedAtMs = 0L
        if (phase == SessionPhase.BACKOFF || phase == SessionPhase.AUTH_FAILED) {
            phase = SessionPhase.IDLE
        }
    }

    @Synchronized
    fun canRetryNow(): Boolean =
        desiredTarget.active &&
            (phase == SessionPhase.BACKOFF || phase == SessionPhase.AUTH_FAILED) &&
            clockMs() >= nextRetryAllowedAtMs

    @Synchronized
    fun isRunningOrPending(): Boolean =
        phase == SessionPhase.PENDING || phase == SessionPhase.CONNECTING || phase == SessionPhase.LIVE

    fun computeBackoffMs(attempt: Int): Long {
        if (attempt <= 1) return baseBackoffMs
        val shift = (attempt - 1).coerceAtMost(10)
        val scaled = baseBackoffMs * (1L shl shift)
        return scaled.coerceAtMost(maxBackoffMs)
    }

    private fun enforceQualityCap(target: DesiredStreamTarget): DesiredStreamTarget =
        when (target.mode) {
            StreamMode.SPOTLIGHT, StreamMode.PIP -> target.copy(
                quality = VideoQuality.Q_360P,
                audioEnabled = false,
            )
            StreamMode.FULLSCREEN -> target
            StreamMode.IDLE -> DesiredStreamTarget.IDLE
        }

    companion object {
        const val DEFAULT_BASE_BACKOFF_MS = 1_500L
        const val DEFAULT_MAX_BACKOFF_MS = 30_000L
    }
}

/**
 * Pure-Kotlin coordinator that prevents concurrent cloud refresh fan-out and enforces
 * bounded exponential backoff when MISS ticket refresh or 0x100 auth keeps failing.
 */
class AuthRefreshCoordinator(
    private val baseBackoffMs: Long = StreamLifecycleGuard.DEFAULT_BASE_BACKOFF_MS,
    private val maxBackoffMs: Long = StreamLifecycleGuard.DEFAULT_MAX_BACKOFF_MS,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private var inFlight = false
    private var consecutiveFailures = 0
    private var nextAllowedAtMs = 0L
    private val perCameraNextAllowedMs = HashMap<String, Long>()

    @Synchronized
    fun tryBegin(cameraId: String?, manual: Boolean): Boolean {
        if (inFlight) return false
        if (!manual) {
            val now = clockMs()
            if (now < nextAllowedAtMs) return false
            if (cameraId != null) {
                val camAllowed = perCameraNextAllowedMs[cameraId] ?: 0L
                if (now < camAllowed) return false
            }
        }
        inFlight = true
        return true
    }

    @Synchronized
    fun finish(cameraId: String?, successWithValidTicket: Boolean) {
        inFlight = false
        val now = clockMs()
        if (successWithValidTicket) {
            consecutiveFailures = 0
            nextAllowedAtMs = 0L
            if (cameraId != null) {
                perCameraNextAllowedMs.remove(cameraId)
            } else {
                perCameraNextAllowedMs.clear()
            }
        } else {
            consecutiveFailures++
            val shift = (consecutiveFailures - 1).coerceAtMost(10)
            val delay = (baseBackoffMs * (1L shl shift)).coerceAtMost(maxBackoffMs)
            nextAllowedAtMs = now + delay
            if (cameraId != null) {
                perCameraNextAllowedMs[cameraId] = now + delay
            }
        }
    }

    @Synchronized
    fun reset() {
        inFlight = false
        consecutiveFailures = 0
        nextAllowedAtMs = 0L
        perCameraNextAllowedMs.clear()
    }

    @Synchronized
    fun isInFlight(): Boolean = inFlight
}
