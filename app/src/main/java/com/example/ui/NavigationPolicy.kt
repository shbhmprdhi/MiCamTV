package com.example.ui

import com.example.protocol.miss.VideoQuality

/**
 * Pure-Kotlin navigation & quality transition rules for MiCamTV (unit-testable on JVM).
 */
sealed interface BackOutcome {
    data class NavigateTo(val screen: TvScreen, val reason: String) : BackOutcome
    data object ExitToLauncher : BackOutcome
}

data class CameraAction(
    val cameraId: String,
    val type: Type,
    val quality: VideoQuality = VideoQuality.Q_360P,
    val reason: String,
) {
    enum class Type {
        STOP_AND_RELEASE,
        START_SPOTLIGHT_360P,
        DOWNGRADE_SPOTLIGHT_360P,
        SWITCH_FULLSCREEN_2K,
    }
}

object NavigationAndQualityPolicy {

    /**
     * Exact BACK button routing contract:
     * - PTZ -> Fullscreen (bottom button bar)
     * - Fullscreen -> Spotlight (360p dual view)
     * - QR Login -> Welcome (cancels polling off main thread)
     * - Spotlight / Welcome -> Exit cleanly to launcher
     */
    fun resolveBack(screen: TvScreen): BackOutcome = when (screen) {
        is TvScreen.Ptz -> BackOutcome.NavigateTo(TvScreen.Fullscreen(screen.cameraId), "back_ptz_to_fullscreen")
        is TvScreen.Fullscreen -> BackOutcome.NavigateTo(TvScreen.Spotlight, "back_fullscreen_to_spotlight")
        TvScreen.QrLogin -> BackOutcome.NavigateTo(TvScreen.Welcome, "back_qr_to_welcome")
        TvScreen.Spotlight, TvScreen.Welcome -> BackOutcome.ExitToLauncher
    }

    /**
     * Spotlight always opens visible cameras (max 2) strictly in 360p (`videoquality=1, enableaudio=0`).
     */
    fun planSpotlight(visibleCameraIds: List<String>): List<CameraAction> =
        visibleCameraIds.take(2).map { id ->
            CameraAction(
                cameraId = id,
                type = CameraAction.Type.START_SPOTLIGHT_360P,
                quality = VideoQuality.Q_360P,
                reason = "spotlight_cap",
            )
        }

    /**
     * Entering Fullscreen FIRST sends TX 0x103 / releases the hidden secondary camera's decoder,
     * THEN switches the active camera to 2K (`videoquality=3`).
     */
    fun planEnterFullscreen(activeCameraId: String, allCameraIds: List<String>): List<CameraAction> {
        val stops = allCameraIds.filter { it != activeCameraId }.map { id ->
            CameraAction(
                cameraId = id,
                type = CameraAction.Type.STOP_AND_RELEASE,
                reason = "fullscreen_free_decoder",
            )
        }
        val upgrade = CameraAction(
            cameraId = activeCameraId,
            type = CameraAction.Type.SWITCH_FULLSCREEN_2K,
            quality = VideoQuality.Q_2K,
            reason = "fullscreen_upgrade",
        )
        return stops + upgrade
    }

    /**
     * Exiting Fullscreen back to Spotlight FIRST downgrades the active camera to 360p (and stops audio),
     * THEN reconnects secondary visible camera(s) at 360p.
     */
    fun planReturnToSpotlight(activeCameraId: String?, visibleCameraIds: List<String>): List<CameraAction> {
        val actions = mutableListOf<CameraAction>()
        val visible = visibleCameraIds.take(2)
        if (activeCameraId != null) {
            actions += CameraAction(
                cameraId = activeCameraId,
                type = CameraAction.Type.DOWNGRADE_SPOTLIGHT_360P,
                quality = VideoQuality.Q_360P,
                reason = "return_spotlight_downgrade",
            )
        }
        visible.filter { it != activeCameraId }.forEach { id ->
            actions += CameraAction(
                cameraId = id,
                type = CameraAction.Type.START_SPOTLIGHT_360P,
                quality = VideoQuality.Q_360P,
                reason = "spotlight_cap",
            )
        }
        return actions
    }
}
