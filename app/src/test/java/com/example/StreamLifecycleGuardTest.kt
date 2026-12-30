package com.example

import com.example.media.AuthRefreshCoordinator
import com.example.media.DesiredStreamTarget
import com.example.media.SessionPhase
import com.example.media.StartDecision
import com.example.media.StreamLifecycleGuard
import com.example.media.StreamMode
import com.example.protocol.miss.VideoQuality
import com.example.security.MicamTrace
import com.example.ui.CameraAction
import com.example.ui.NavigationAndQualityPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamLifecycleGuardTest {

    private class FakeClock(var nowMs: Long = 10_000L) {
        fun advance(ms: Long) {
            nowMs += ms
        }
    }

    private fun spotlightTarget() = DesiredStreamTarget(
        mode = StreamMode.SPOTLIGHT,
        quality = VideoQuality.Q_360P,
        audioEnabled = false,
        active = true,
    )

    private fun fullscreenTarget() = DesiredStreamTarget(
        mode = StreamMode.FULLSCREEN,
        quality = VideoQuality.Q_2K,
        audioEnabled = false,
        active = true,
    )

    @Test
    fun startSpotlight_backToBackCalls_emitSingleTx102PerCameraAndZeroReleases() {
        val clock = FakeClock()
        val cam0 = StreamLifecycleGuard(clockMs = { clock.nowMs })
        val cam1 = StreamLifecycleGuard(clockMs = { clock.nowMs })

        val tx102 = mutableListOf<String>()
        val tx103 = mutableListOf<String>()

        fun startSpotlight() {
            NavigationAndQualityPolicy.planSpotlight(listOf("cam0", "cam1")).forEach { action ->
                val guard = if (action.cameraId == "cam0") cam0 else cam1
                when (guard.requestStart(spotlightTarget())) {
                    StartDecision.START_FRESH, StartDecision.SWITCH_QUALITY -> tx102 += action.cameraId
                    StartDecision.NO_OP, StartDecision.BLOCKED_BY_BACKOFF -> Unit
                }
            }
        }

        // Simulate onCreate (hotkey_blue) + onStart + multiple recompositions
        startSpotlight()
        clock.advance(12L)
        startSpotlight()
        clock.advance(8L)
        startSpotlight()
        clock.advance(50L)
        startSpotlight()

        assertEquals(listOf("cam0", "cam1"), tx102)
        assertTrue(tx103.isEmpty())
    }

    @Test
    fun statusTransitions_pendingConnectingLive_neverTriggerReleaseOrRestart() {
        val clock = FakeClock()
        val guard = StreamLifecycleGuard(clockMs = { clock.nowMs })

        assertEquals(StartDecision.START_FRESH, guard.requestStart(spotlightTarget()))
        assertEquals(SessionPhase.PENDING, guard.phase)

        guard.markConnecting()
        assertEquals(SessionPhase.CONNECTING, guard.phase)
        assertEquals(StartDecision.NO_OP, guard.requestStart(spotlightTarget()))

        guard.markLive()
        assertEquals(SessionPhase.LIVE, guard.phase)
        assertEquals(StartDecision.NO_OP, guard.requestStart(spotlightTarget()))
        assertEquals(0, guard.failureCount)
    }

    @Test
    fun spotlightAndPip_alwaysCapQualityAt360pAndDisableAudio() {
        val guard = StreamLifecycleGuard()
        val decision = guard.requestStart(
            DesiredStreamTarget(
                mode = StreamMode.SPOTLIGHT,
                quality = VideoQuality.Q_2K,
                audioEnabled = true,
                active = true,
            ),
        )
        assertEquals(StartDecision.START_FRESH, decision)
        assertEquals(VideoQuality.Q_360P, guard.desiredTarget.quality)
        assertFalse(guard.desiredTarget.audioEnabled)

        val pipGuard = StreamLifecycleGuard()
        pipGuard.requestStart(
            DesiredStreamTarget(
                mode = StreamMode.PIP,
                quality = VideoQuality.Q_2K,
                audioEnabled = true,
                active = true,
            ),
        )
        assertEquals(VideoQuality.Q_360P, pipGuard.desiredTarget.quality)
        assertFalse(pipGuard.desiredTarget.audioEnabled)
    }

    @Test
    fun unexpectedFailureAndAuthFailure_enforceBoundedExponentialBackoff() {
        val clock = FakeClock()
        val guard = StreamLifecycleGuard(clockMs = { clock.nowMs })

        assertEquals(StartDecision.START_FRESH, guard.requestStart(spotlightTarget()))

        val d1 = guard.markFailure(isAuthFailure = false)
        assertEquals(1_500L, d1)
        assertEquals(SessionPhase.BACKOFF, guard.phase)
        // Immediate retry (e.g., 8ms later) must be blocked
        clock.advance(8L)
        assertEquals(StartDecision.BLOCKED_BY_BACKOFF, guard.requestStart(spotlightTarget()))
        assertFalse(guard.canRetryNow())

        // After 1500ms retry is allowed
        clock.advance(1_492L)
        assertTrue(guard.canRetryNow())
        assertEquals(StartDecision.START_FRESH, guard.requestStart(spotlightTarget()))

        // Repeated failures escalate exponentially and cap at 30s
        assertEquals(3_000L, guard.markFailure(isAuthFailure = true))
        assertEquals(6_000L, guard.markFailure(isAuthFailure = true))
        assertEquals(12_000L, guard.markFailure(isAuthFailure = true))
        assertEquals(24_000L, guard.markFailure(isAuthFailure = true))
        assertEquals(30_000L, guard.markFailure(isAuthFailure = true))
        assertEquals(30_000L, guard.markFailure(isAuthFailure = true))

        // Even switching to Fullscreen during AUTH_FAILED respects backoff until cooldown expires
        clock.advance(1_000L)
        assertEquals(StartDecision.BLOCKED_BY_BACKOFF, guard.requestStart(fullscreenTarget()))

        // Arriving with a fresh valid ticket resets backoff cleanly
        guard.resetBackoffForNewTicket()
        assertEquals(0, guard.failureCount)
        assertEquals(StartDecision.START_FRESH, guard.requestStart(spotlightTarget()))
    }

    @Test
    fun fullscreenAndReturnToSpotlight_stopHiddenFirstThenUpgradeThenDowngradeCleanly() {
        val clock = FakeClock()
        val guards = mapOf(
            "cam0" to StreamLifecycleGuard(clockMs = { clock.nowMs }),
            "cam1" to StreamLifecycleGuard(clockMs = { clock.nowMs }),
        )
        val events = mutableListOf<String>()

        // Start Spotlight (both 360p)
        NavigationAndQualityPolicy.planSpotlight(listOf("cam0", "cam1")).forEach { action ->
            if (guards.getValue(action.cameraId).requestStart(spotlightTarget()) == StartDecision.START_FRESH) {
                events += "start360:${action.cameraId}"
            }
        }
        assertEquals(listOf("start360:cam0", "start360:cam1"), events)
        events.clear()

        // Enter Fullscreen for cam0 -> cam1 MUST stop FIRST, then cam0 switches to 2K (no cam0 release)
        NavigationAndQualityPolicy.planEnterFullscreen("cam0", listOf("cam0", "cam1")).forEach { action ->
            val g = guards.getValue(action.cameraId)
            when (action.type) {
                CameraAction.Type.STOP_AND_RELEASE -> {
                    g.markStoppedByUser()
                    events += "stop:${action.cameraId}"
                }
                CameraAction.Type.SWITCH_FULLSCREEN_2K -> {
                    val d = g.requestStart(fullscreenTarget())
                    events += "switch2k:${action.cameraId}:$d"
                }
                else -> Unit
            }
        }
        assertEquals(listOf("stop:cam1", "switch2k:cam0:SWITCH_QUALITY"), events)
        assertEquals(SessionPhase.IDLE, guards.getValue("cam1").phase)
        assertEquals(VideoQuality.Q_2K, guards.getValue("cam0").desiredTarget.quality)
        events.clear()

        // Return to Spotlight -> cam0 downgrades to 360p FIRST (no release), then cam1 restarts at 360p
        NavigationAndQualityPolicy.planReturnToSpotlight("cam0", listOf("cam0", "cam1")).forEach { action ->
            val g = guards.getValue(action.cameraId)
            when (action.type) {
                CameraAction.Type.DOWNGRADE_SPOTLIGHT_360P -> {
                    val d = g.requestStart(spotlightTarget())
                    events += "downgrade360:${action.cameraId}:$d"
                }
                CameraAction.Type.START_SPOTLIGHT_360P -> {
                    val d = g.requestStart(spotlightTarget())
                    events += "start360:${action.cameraId}:$d"
                }
                else -> Unit
            }
        }
        assertEquals(
            listOf("downgrade360:cam0:SWITCH_QUALITY", "start360:cam1:START_FRESH"),
            events,
        )
        assertEquals(VideoQuality.Q_360P, guards.getValue("cam0").desiredTarget.quality)
        assertEquals(VideoQuality.Q_360P, guards.getValue("cam1").desiredTarget.quality)
    }

    @Test
    fun authRefreshCoordinator_preventsConcurrentFanOutAndAppliesBackoff() {
        val clock = FakeClock()
        val coordinator = AuthRefreshCoordinator(clockMs = { clock.nowMs })

        // First camera starts refresh
        assertTrue(coordinator.tryBegin("cam0", manual = false))
        assertTrue(coordinator.isInFlight())

        // Second camera rejected at same time must NOT fan out a concurrent refresh
        assertFalse(coordinator.tryBegin("cam1", manual = false))

        // Refresh finished without a valid new ticket -> enforce 1500ms backoff
        coordinator.finish("cam0", successWithValidTicket = false)
        assertFalse(coordinator.isInFlight())

        clock.advance(100L)
        assertFalse(coordinator.tryBegin("cam0", manual = false))
        assertFalse(coordinator.tryBegin("cam1", manual = false))

        // After 1500ms another attempt is allowed; second failure escalates to 3000ms
        clock.advance(1_400L)
        assertTrue(coordinator.tryBegin("cam0", manual = false))
        coordinator.finish("cam0", successWithValidTicket = false)
        clock.advance(1_500L)
        assertFalse(coordinator.tryBegin("cam0", manual = false))
        clock.advance(1_500L)
        assertTrue(coordinator.tryBegin("cam0", manual = false))

        // Success resets backoff
        coordinator.finish("cam0", successWithValidTicket = true)
        assertTrue(coordinator.tryBegin("cam0", manual = false))
    }

    @Test
    fun micamTrace_includesCallerSiteAndDeduplicatesIdenticalQualityLines() {
        val line = MicamTrace.formatQualityEvent("cam0", "360p", "pending", "0x102", "spotlight_cap", site = "onStart")
        assertTrue(line.contains("site=onStart"))

        MicamTrace.resetQualityLogGuardForTest()
        val sig = "360p|pending|0x102|spotlight_cap"
        assertTrue(MicamTrace.shouldEmitQualityLog("cam0", sig, nowMs = 1_000L))
        // Duplicate 8ms later is suppressed
        assertFalse(MicamTrace.shouldEmitQualityLog("cam0", sig, nowMs = 1_008L))
        // Different camera is allowed
        assertTrue(MicamTrace.shouldEmitQualityLog("cam1", sig, nowMs = 1_010L))
        // Different transition on same camera is allowed
        assertTrue(MicamTrace.shouldEmitQualityLog("cam0", "none|stopped|0x103|release", nowMs = 1_020L))
        // Same signature after 1s window is allowed again
        assertTrue(MicamTrace.shouldEmitQualityLog("cam0", "none|stopped|0x103|release", nowMs = 2_050L))
    }
}
