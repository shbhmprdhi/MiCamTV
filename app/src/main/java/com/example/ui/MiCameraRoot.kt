package com.example.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import com.example.ui.screens.AccessibilitySetupDialog
import com.example.ui.screens.FullscreenOrPtzScreen
import com.example.ui.screens.QrLoginScreen
import com.example.ui.screens.SpotlightScreen
import com.example.ui.screens.UpdateAvailableDialog
import com.example.ui.screens.UtilityMenuDialog
import com.example.ui.screens.WelcomeScreen
import com.example.ui.theme.CinemaTextPrimary
import com.example.ui.theme.OledOverlayScrim
import kotlinx.coroutines.delay

@Composable
fun MiCameraRoot(
    uiState: MainUiState,
    viewModel: MiCameraViewModel,
) {
    Box(modifier = Modifier.fillMaxSize()) {
        when (val screen = uiState.screen) {
            TvScreen.Welcome -> {
                WelcomeScreen(onLoginClick = viewModel::onLoginClicked)
            }

            TvScreen.QrLogin -> {
                QrLoginScreen(
                    qrState = uiState.qrState,
                    onRefreshClick = viewModel::onRefreshQrClicked,
                    onBack = viewModel::onBackFromQrLogin,
                )
            }

            TvScreen.Spotlight -> {
                SpotlightScreen(
                    cameras = uiState.cameras,
                    primaryIndex = uiState.primaryCameraIndex,
                    streamStates = uiState.streamStates,
                    isRefreshing = uiState.isRefreshingCameras,
                    loadError = uiState.cameraLoadError,
                    accessibilityEnabled = uiState.accessibilityEnabled,
                    onOpenAccessibilitySetup = viewModel::openAccessibilityDialog,
                    onSwapCameras = viewModel::swapSpotlightCameras,
                    onOpenFullscreen = viewModel::openFullscreen,
                    onOpenUtilityMenu = viewModel::openUtilityMenu,
                    onSurfaceChanged = viewModel::attachCameraSurface,
                    onSurfaceDestroyed = viewModel::markCameraSurfaceDestroyed,
                    onSurfaceDetached = viewModel::detachCameraSurface,
                )
            }

            is TvScreen.Fullscreen -> {
                val cam = uiState.cameras.firstOrNull { it.did == screen.cameraId }
                FullscreenOrPtzScreen(
                    cameraId = screen.cameraId,
                    cameraName = cam?.name ?: "Mi Camera",
                    streamState = uiState.streamStates[screen.cameraId],
                    isPtzMode = false,
                    isInPipMode = uiState.isInPipMode,
                    suppressControls = uiState.suppressControlsForDirectPip,
                    onEnterPtz = { viewModel.enterPtzMode(screen.cameraId) },
                    onExitPtz = {},
                    onToggleMute = { viewModel.toggleAudio(screen.cameraId) },
                    onEnterPip = { viewModel.requestEnterPip(screen.cameraId) },
                    onAllCameras = viewModel::returnToSpotlight,
                    onSendPtz = { dir -> viewModel.sendPtz(screen.cameraId, dir) },
                    onSurfaceChanged = viewModel::attachCameraSurface,
                    onSurfaceDestroyed = viewModel::markCameraSurfaceDestroyed,
                    onSurfaceDetached = viewModel::detachCameraSurface,
                )
            }

            is TvScreen.Ptz -> {
                val cam = uiState.cameras.firstOrNull { it.did == screen.cameraId }
                FullscreenOrPtzScreen(
                    cameraId = screen.cameraId,
                    cameraName = cam?.name ?: "Mi Camera",
                    streamState = uiState.streamStates[screen.cameraId],
                    isPtzMode = true,
                    isInPipMode = uiState.isInPipMode,
                    onEnterPtz = {},
                    onExitPtz = { viewModel.exitPtzMode(screen.cameraId) },
                    onToggleMute = { viewModel.toggleAudio(screen.cameraId) },
                    onEnterPip = { viewModel.requestEnterPip(screen.cameraId) },
                    onAllCameras = viewModel::returnToSpotlight,
                    onSendPtz = { dir -> viewModel.sendPtz(screen.cameraId, dir) },
                    onSurfaceChanged = viewModel::attachCameraSurface,
                    onSurfaceDestroyed = viewModel::markCameraSurfaceDestroyed,
                    onSurfaceDetached = viewModel::detachCameraSurface,
                )
            }
        }

        if (uiState.utilityMenuOpen && !uiState.isInPipMode) {
            UtilityMenuDialog(
                showAccessibilitySetup = !uiState.accessibilityEnabled,
                onOpenAccessibilitySetup = viewModel::openAccessibilityDialog,
                onRefreshCameras = viewModel::refreshCamerasManual,
                onCheckUpdates = viewModel::checkUpdatesManual,
                onSignOut = viewModel::signOut,
                onDismiss = viewModel::closeUtilityMenu,
            )
        }

        if (uiState.accessibilityDialogOpen && !uiState.isInPipMode) {
            AccessibilitySetupDialog(
                onOpenSettings = viewModel::openAccessibilitySettings,
                onDismiss = viewModel::closeAccessibilityDialog,
            )
        }

        val updateDlg = uiState.updateDialog
        if (updateDlg != null && !uiState.isInPipMode) {
            UpdateAvailableDialog(
                state = updateDlg,
                onDownloadAndInstall = { viewModel.downloadAndInstallUpdate(updateDlg.manifest) },
                onLater = viewModel::dismissUpdateDialog,
                onSkip = { viewModel.skipUpdate(updateDlg.manifest) },
            )
        }

        val toast = uiState.toastMessage
        if (toast != null && !uiState.isInPipMode) {
            LaunchedEffect(toast) {
                delay(3_000L)
                viewModel.clearToast()
            }
        }
        AnimatedVisibility(
            visible = toast != null && !uiState.isInPipMode,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 32.dp),
        ) {
            Text(
                text = toast.orEmpty(),
                style = MaterialTheme.typography.bodyMedium,
                color = CinemaTextPrimary,
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(OledOverlayScrim)
                    .padding(horizontal = 20.dp, vertical = 10.dp),
            )
        }
    }
}
