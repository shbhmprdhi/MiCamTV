package com.example

import com.example.protocol.miss.VideoQuality
import com.example.security.LogSanitizer
import com.example.security.MicamTrace
import com.example.ui.BackOutcome
import com.example.ui.CameraAction
import com.example.ui.NavigationAndQualityPolicy
import com.example.ui.TvScreen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NavigationQualityAndTraceTest {

    @Test
    fun spotlightPlan_capsMaxTwoCamerasStrictlyAt360pAndNever2K() {
        val actions = NavigationAndQualityPolicy.planSpotlight(listOf("cam-a", "cam-b", "cam-c"))

        assertEquals(2, actions.size)
        assertEquals(listOf("cam-a", "cam-b"), actions.map { it.cameraId })
        actions.forEach { action ->
            assertEquals(CameraAction.Type.START_SPOTLIGHT_360P, action.type)
            assertEquals(VideoQuality.Q_360P, action.quality)
            assertEquals(1, action.quality.wireValue)
        }
        assertFalse(actions.any { it.type == CameraAction.Type.SWITCH_FULLSCREEN_2K })
    }

    @Test
    fun enterFullscreenPlan_stopsHiddenCamerasStrictlyBeforeUpgradingActiveTo2K() {
        val actions = NavigationAndQualityPolicy.planEnterFullscreen(
            activeCameraId = "cam-b",
            allCameraIds = listOf("cam-a", "cam-b", "cam-c"),
        )

        assertEquals(3, actions.size)
        assertEquals(CameraAction.Type.STOP_AND_RELEASE, actions[0].type)
        assertEquals("cam-a", actions[0].cameraId)
        assertEquals(CameraAction.Type.STOP_AND_RELEASE, actions[1].type)
        assertEquals("cam-c", actions[1].cameraId)
        assertEquals(CameraAction.Type.SWITCH_FULLSCREEN_2K, actions[2].type)
        assertEquals("cam-b", actions[2].cameraId)
        assertEquals(VideoQuality.Q_2K, actions[2].quality)
        assertEquals(3, actions[2].quality.wireValue)
    }

    @Test
    fun returnToSpotlightPlan_downgradesActiveTo360pStrictlyBeforeReconnectingSecondary() {
        val actions = NavigationAndQualityPolicy.planReturnToSpotlight(
            activeCameraId = "cam-b",
            visibleCameraIds = listOf("cam-a", "cam-b", "cam-c"),
        )

        assertEquals(2, actions.size)
        assertEquals(CameraAction.Type.DOWNGRADE_SPOTLIGHT_360P, actions[0].type)
        assertEquals("cam-b", actions[0].cameraId)
        assertEquals(VideoQuality.Q_360P, actions[0].quality)
        assertEquals(CameraAction.Type.START_SPOTLIGHT_360P, actions[1].type)
        assertEquals("cam-a", actions[1].cameraId)
        assertEquals(VideoQuality.Q_360P, actions[1].quality)
    }

    @Test
    fun resolveBack_routesPtzFullscreenQrLoginSpotlightAndWelcomeCorrectly() {
        assertEquals(
            BackOutcome.NavigateTo(TvScreen.Fullscreen("cam-a"), "back_ptz_to_fullscreen"),
            NavigationAndQualityPolicy.resolveBack(TvScreen.Ptz("cam-a")),
        )
        assertEquals(
            BackOutcome.NavigateTo(TvScreen.Spotlight, "back_fullscreen_to_spotlight"),
            NavigationAndQualityPolicy.resolveBack(TvScreen.Fullscreen("cam-a")),
        )
        assertEquals(
            BackOutcome.NavigateTo(TvScreen.Welcome, "back_qr_to_welcome"),
            NavigationAndQualityPolicy.resolveBack(TvScreen.QrLogin),
        )
        assertEquals(
            BackOutcome.ExitToLauncher,
            NavigationAndQualityPolicy.resolveBack(TvScreen.Spotlight),
        )
        assertEquals(
            BackOutcome.ExitToLauncher,
            NavigationAndQualityPolicy.resolveBack(TvScreen.Welcome),
        )
    }

    @Test
    fun micamTrace_formatsEventsAndSanitizesSyntheticSecretsDidsUidsAndLanIps() {
        val fakeIp = listOf("192", "168", "43", "55").joinToString(".")
        val fakeToken = "syntheticServiceTokenValue1234567890"
        val fakeSsec = "synthSsecBase64=="
        val fakeDid = "1029384756"
        val fakeUid = "9988776655"

        val back = MicamTrace.formatBackEvent("Fullscreen", "to_spotlight", true, 12L)
        assertTrue(back.contains("event=back"))
        assertTrue(back.contains("screen=Fullscreen"))
        assertTrue(back.contains("consumed=true"))
        assertTrue(back.contains("durMs=12"))

        val quality = MicamTrace.formatQualityEvent("cam0", "360p", "360p", "0x102", "spotlight_cap")
        assertTrue(quality.contains("event=quality"))
        assertTrue(quality.contains("cam=cam0"))
        assertTrue(quality.contains("tx=0x102"))

        val perf = MicamTrace.formatPerfEvent(
            camLabel = "cam0",
            resolution = "640x360",
            codecName = "c2.mtk.hevc.decoder",
            isHw = true,
            fps = 19.5f,
            droppedFrames = 2L,
            idrDrops = 1L,
            avgMs = 6.2f,
            maxMs = 14.8f,
            queueDepth = 3,
            heapMb = 28.4f,
            nativeHeapMb = 42.1f,
        )
        assertTrue(perf.contains("event=perf"))
        assertTrue(perf.contains("codec=c2.mtk.hevc.decoder(HW)"))
        assertTrue(perf.contains("fps=19.5"))
        assertTrue(perf.contains("drop=2"))
        assertTrue(perf.contains("idrDrop=1"))
        assertTrue(perf.contains("qDepth=3"))

        val lifecycle = MicamTrace.formatLifecycleEvent(
            "onStart",
            "host=$fakeIp serviceToken=$fakeToken ssecurity=$fakeSsec did=$fakeDid uid=$fakeUid",
        )
        assertFalse(lifecycle.contains(fakeIp))
        assertFalse(lifecycle.contains(fakeToken))
        assertFalse(lifecycle.contains(fakeSsec))
        assertFalse(lifecycle.contains(fakeDid))
        assertFalse(lifecycle.contains(fakeUid))
        assertTrue(lifecycle.contains("[REDACTED_IP]"))
        assertTrue(lifecycle.contains("serviceToken=[REDACTED]"))
        assertTrue(lifecycle.contains("ssecurity=[REDACTED]"))
        assertTrue(lifecycle.contains("did=[REDACTED]"))
        assertTrue(lifecycle.contains("uid=[REDACTED]"))

        val hotkey = MicamTrace.formatHotkeyEvent("stop_all", "p2p_id=P2P_SYNTHETIC_01 userId=12345678")
        assertFalse(hotkey.contains("P2P_SYNTHETIC_01"))
        assertFalse(hotkey.contains("12345678"))
        assertTrue(hotkey.contains("p2p_id=[REDACTED]"))
        assertTrue(hotkey.contains("userId=[REDACTED]"))
    }

    @Test
    fun micamTrace_sanitizeCamLabel_stripsNumericIdsAndIps() {
        val fakeIp = listOf("10", "0", "0", "9").joinToString(".")
        assertEquals("cam0", MicamTrace.sanitizeCamLabel("sensitive_12345678", index = 0))
        val scrubbed = MicamTrace.sanitizeCamLabel("cam_$fakeIp")
        assertFalse(scrubbed.contains(fakeIp))
        assertFalse(MicamTrace.sanitizeCamLabel("9876543210").contains("9876543210"))
    }

    @Test
    fun logSanitizer_scrubsNewlyAddedKeyValueSecrets() {
        val raw = "PassportDeviceId=DEV123 init_string=INITABC license=LICXYZ cUserId=99112233 crc_key=ABCD"
        val cleaned = LogSanitizer.sanitize(raw)
        assertFalse(cleaned.contains("DEV123"))
        assertFalse(cleaned.contains("INITABC"))
        assertFalse(cleaned.contains("LICXYZ"))
        assertFalse(cleaned.contains("99112233"))
        assertFalse(cleaned.contains("ABCD"))
        assertTrue(cleaned.contains("PassportDeviceId=[REDACTED]"))
        assertTrue(cleaned.contains("init_string=[REDACTED]"))
        assertTrue(cleaned.contains("license=[REDACTED]"))
        assertTrue(cleaned.contains("cUserId=[REDACTED]"))
        assertTrue(cleaned.contains("crc_key=[REDACTED]"))
    }

    @Test
    fun micamTrace_formatsCs2MissHevcAndSurfaceMilestonesSafely() {
        val fakeIp = listOf("192", "168", "1", "77").joinToString(".")
        val cs2Ok = MicamTrace.formatCs2Event("cam0", "ticket_ok", code = "ok", durMs = 142L)
        assertTrue(cs2Ok.contains("event=cs2 step=ticket_ok cam=cam0 code=ok durMs=142"))

        val cs2Err = MicamTrace.formatCs2Event("cam1", "connect_err", durMs = 750L, err = "ip=$fakeIp")
        assertFalse(cs2Err.contains(fakeIp))
        assertTrue(cs2Err.contains("[REDACTED_IP]"))

        val miss = MicamTrace.formatMissEvent("cam0", "rx_first_idr", bytes = 18420, durMs = 910L)
        assertTrue(miss.contains("event=miss step=rx_first_idr cam=cam0 bytes=18420 durMs=910"))

        val hevc = MicamTrace.formatHevcEvent(
            camLabel = "cam0",
            step = "config",
            codec = "c2.mtk.hevc.decoder",
            hw = true,
            w = 640,
            h = 360,
        )
        assertTrue(hevc.contains("event=hevc step=config cam=cam0 codec=c2.mtk.hevc.decoder hw=true w=640 h=360"))

        val surface = MicamTrace.formatSurfaceEvent("cam0", "destroyed")
        assertEquals("event=surface step=destroyed cam=cam0", surface)
    }
}
