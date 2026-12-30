package com.example

import com.example.media.DecoderStallPolicy
import com.example.media.HevcDecoderLadder
import com.example.media.SurfaceAttachPolicy
import com.example.protocol.cs2.Cs2Framing
import com.example.protocol.cs2.GenerationDisconnectGuard
import com.example.security.MicamTrace
import com.example.ui.HotkeyTransitionPlanner
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StabilityFixesTest {

    @Test
    fun msgPingAndPongBytesMatchSpec() {
        assertArrayEquals(
            byteArrayOf(0xF1.toByte(), 0xE0.toByte(), 0x00, 0x00),
            Cs2Framing.buildAlivePacket(),
        )
        assertArrayEquals(
            byteArrayOf(0xF1.toByte(), 0xE1.toByte(), 0x00, 0x00),
            Cs2Framing.buildAliveAckPacket(),
        )
    }

    @Test
    fun disconnectGuardFiresStrictlyOncePerGenerationAndRejectsStale() {
        val guard = GenerationDisconnectGuard()
        guard.begin(1L)

        assertTrue(guard.tryAcquireFire(1L))
        assertFalse(guard.tryAcquireFire(1L))
        assertFalse(guard.tryAcquireFire(0L))

        guard.begin(2L)
        assertFalse(guard.tryAcquireFire(1L))
        assertTrue(guard.tryAcquireFire(2L))
        assertFalse(guard.tryAcquireFire(2L))
    }

    @Test
    fun peerCloseTraceEventIncludesOpcodeAndPingsSent() {
        val line = MicamTrace.formatCs2Event(
            camLabel = "cam0",
            step = "peer_close",
            code = "0xf0",
            durMs = 6177L,
            pingsSent = 6L,
        )
        assertTrue(line.contains("step=peer_close"))
        assertTrue(line.contains("code=0xf0"))
        assertTrue(line.contains("pingsSent=6"))
        assertTrue(line.contains("durMs=6177"))
    }

    @Test
    fun decoderQueueCapAndStallTimeoutMatchMediaTekTuning() {
        assertEquals(24, HevcDecoderLadder.MAX_QUEUED_FRAMES)
        assertEquals(5_000L, HevcDecoderLadder.STALL_TIMEOUT_MS)
    }

    @Test
    fun decoderStallPolicyRetriesHwOnceBeforeSoftwareFallback() {
        val policy = DecoderStallPolicy()
        assertFalse(policy.usingSoftwareFallback)

        // First stall retries HW instead of immediately dropping to SW.
        assertEquals(DecoderStallPolicy.Action.RETRY_HW, policy.onFailure())
        assertFalse(policy.usingSoftwareFallback)
        assertTrue(policy.hwStallRetried)

        // Rendering a frame clears the transient HW retry flag.
        policy.onFrameRendered()
        assertFalse(policy.hwStallRetried)

        // Two consecutive stalls without a rendered frame transition to SW.
        assertEquals(DecoderStallPolicy.Action.RETRY_HW, policy.onFailure())
        assertEquals(DecoderStallPolicy.Action.SWITCH_SW, policy.onFailure())
        assertTrue(policy.usingSoftwareFallback)

        // A further failure while already on SW escalates to quality stalled.
        assertEquals(DecoderStallPolicy.Action.QUALITY_STALLED, policy.onFailure())
    }

    @Test
    fun pipGroundTwiceInOverlayIsStrictNoOp() {
        val steps = HotkeyTransitionPlanner.planPipSwitch(
            targetCameraId = "cam_ground",
            allCameraIds = listOf("cam_ground", "cam_main"),
            overlayActive = true,
            activeOverlayCameraId = "cam_ground",
            inNativePip = false,
            activeScreenCameraId = "cam_ground",
        )
        assertTrue(steps.isEmpty())
    }

    @Test
    fun pipGroundToMainStopsOutgoingStrictlyBeforeStartingIncoming() {
        val steps = HotkeyTransitionPlanner.planPipSwitch(
            targetCameraId = "cam_main",
            allCameraIds = listOf("cam_main", "cam_ground"),
            overlayActive = true,
            activeOverlayCameraId = "cam_ground",
            inNativePip = false,
            activeScreenCameraId = "cam_ground",
        )
        assertEquals(
            listOf(
                HotkeyTransitionPlanner.Step.StopCamera("cam_ground"),
                HotkeyTransitionPlanner.Step.StartPip360p("cam_main"),
            ),
            steps,
        )
    }

    @Test
    fun openSpotlightDismissesOverlayBeforeStartingSpotlight() {
        val stepsActive = HotkeyTransitionPlanner.planOpenSpotlight(overlayActive = true)
        assertEquals(
            listOf(
                HotkeyTransitionPlanner.Step.DismissOverlay,
                HotkeyTransitionPlanner.Step.StartSpotlight360p,
            ),
            stepsActive,
        )

        val stepsInactive = HotkeyTransitionPlanner.planOpenSpotlight(overlayActive = false)
        assertEquals(
            listOf(HotkeyTransitionPlanner.Step.StartSpotlight360p),
            stepsInactive,
        )
    }

    @Test
    fun surfaceTrackerRestoresBaseSurfaceWhenOverlayDetaches() {
        data class FakeSurface(val tag: String)
        val tracker = com.example.ui.SurfaceTracker<FakeSurface>()
        val base = FakeSurface("fullscreen")
        val overlay = FakeSurface("overlay")

        assertTrue(tracker.attach("cam1", base))
        assertEquals(base, tracker.get("cam1"))

        tracker.attachOverlay("cam1", overlay)
        assertEquals(overlay, tracker.get("cam1"))

        // While overlay is active, detaching overlay must restore the still-live fullscreen surface.
        val detach = tracker.detachOverlayIfSame("cam1", overlay)
        assertTrue(detach.changed)
        assertEquals(base, detach.fallbackSurface)
        assertEquals(base, tracker.get("cam1"))
    }

    @Test
    fun surfaceAttachPolicyPrefersSeamlessSwapWithoutResettingIdrGate() {
        assertEquals(
            SurfaceAttachPolicy.Action.IGNORE,
            SurfaceAttachPolicy.decide(isSameSurface = true, isNull = false, isValid = true, hasActiveCodec = true, awaitingIdr = false),
        )
        assertEquals(
            SurfaceAttachPolicy.Action.DETACH_RELEASE,
            SurfaceAttachPolicy.decide(isSameSurface = false, isNull = true, isValid = false, hasActiveCodec = true, awaitingIdr = false),
        )
        assertEquals(
            SurfaceAttachPolicy.Action.IGNORE,
            SurfaceAttachPolicy.decide(isSameSurface = false, isNull = false, isValid = false, hasActiveCodec = true, awaitingIdr = false),
        )
        assertEquals(
            SurfaceAttachPolicy.Action.SET_OUTPUT_SURFACE,
            SurfaceAttachPolicy.decide(isSameSurface = false, isNull = false, isValid = true, hasActiveCodec = true, awaitingIdr = false),
        )
        assertEquals(
            SurfaceAttachPolicy.Action.WAIT_IDR_RESET,
            SurfaceAttachPolicy.decide(isSameSurface = false, isNull = false, isValid = true, hasActiveCodec = false, awaitingIdr = false),
        )
        assertEquals(
            SurfaceAttachPolicy.Action.STORE_ONLY,
            SurfaceAttachPolicy.decide(isSameSurface = false, isNull = false, isValid = true, hasActiveCodec = false, awaitingIdr = true),
        )
    }
}
