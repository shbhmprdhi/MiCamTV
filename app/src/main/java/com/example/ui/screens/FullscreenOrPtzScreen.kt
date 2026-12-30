package com.example.ui.screens

import android.view.Surface
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.ControlCamera
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.PictureInPictureAlt
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.media.CameraStreamUiState
import com.example.protocol.miss.PtzDirection
import com.example.security.MicamTrace
import com.example.ui.theme.CinemaTextPrimary
import com.example.ui.theme.GoogleTvFocusBlue
import com.example.ui.theme.OledCanvas
import com.example.ui.theme.OledOverlayScrim
import com.example.ui.theme.PureWhite
import kotlinx.coroutines.delay

/**
 * Shared edge-to-edge Fullscreen & PTZ screen so switching between Fullscreen, PTZ, and PiP
 * never detaches or recreates the active camera's TextureView / MediaCodec.
 */
@Composable
fun FullscreenOrPtzScreen(
    cameraId: String,
    cameraName: String,
    streamState: CameraStreamUiState?,
    isPtzMode: Boolean,
    isInPipMode: Boolean,
    suppressControls: Boolean = false,
    onEnterPtz: () -> Unit,
    onExitPtz: () -> Unit,
    onToggleMute: () -> Unit,
    onEnterPip: () -> Unit,
    onAllCameras: () -> Unit,
    onSendPtz: (PtzDirection) -> Unit,
    onSurfaceChanged: (cameraId: String, surface: Surface?) -> Unit,
    onSurfaceDestroyed: ((cameraId: String) -> Unit)? = null,
    onSurfaceDetached: ((cameraId: String, surface: Surface) -> Unit)? = null,
) {
    BackHandler {
        val t0 = System.nanoTime()
        val screenName = if (isPtzMode) "Ptz" else "Fullscreen"
        MicamTrace.section("ui.back") {
            if (isPtzMode) onExitPtz() else onAllCameras()
        }
        val durMs = (System.nanoTime() - t0) / 1_000_000L
        MicamTrace.logBack(screenName, "KEYCODE_BACK", consumed = true, durationMs = durMs)
    }

    val rootFocus = remember { FocusRequester() }
    var controlsVisible by remember { mutableStateOf(!suppressControls) }
    var focusedButtonIndex by remember { mutableIntStateOf(0) }
    var interactionTick by remember { mutableIntStateOf(0) }

    LaunchedEffect(isPtzMode, isInPipMode, suppressControls) {
        if (!isInPipMode && !suppressControls) {
            controlsVisible = true
            interactionTick++
            runCatching { rootFocus.requestFocus() }
        } else {
            controlsVisible = false
        }
    }

    // Auto-hide 4-button circular bar after 4.5s idle in Fullscreen
    LaunchedEffect(controlsVisible, interactionTick, isPtzMode, isInPipMode, suppressControls) {
        if (!isPtzMode && !isInPipMode && !suppressControls && controlsVisible) {
            delay(4_500L)
            controlsVisible = false
        }
    }

    val isMuted = streamState?.isMuted ?: true

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(OledCanvas)
            .focusRequester(rootFocus)
            .focusable()
            .onPreviewKeyEvent { ev ->
                // Never swallow BACK/ESCAPE so BackHandler always responds immediately.
                if (ev.key == Key.Back || ev.key == Key.Escape) return@onPreviewKeyEvent false
                if (isInPipMode) return@onPreviewKeyEvent false
                if (isPtzMode) {
                    if (ev.type == KeyEventType.KeyDown) {
                        when (ev.key) {
                            Key.DirectionLeft -> { onSendPtz(PtzDirection.LEFT); true }
                            Key.DirectionRight -> { onSendPtz(PtzDirection.RIGHT); true }
                            Key.DirectionUp -> { onSendPtz(PtzDirection.UP); true }
                            Key.DirectionDown -> { onSendPtz(PtzDirection.DOWN); true }
                            else -> false
                        }
                    } else if (ev.type == KeyEventType.KeyUp &&
                        (ev.key == Key.DirectionCenter || ev.key == Key.Enter || ev.key == Key.NumPadEnter)
                    ) {
                        onExitPtz()
                        true
                    } else {
                        false
                    }
                } else {
                    if (ev.type == KeyEventType.KeyDown) {
                        if (!controlsVisible) {
                            controlsVisible = true
                            interactionTick++
                            return@onPreviewKeyEvent true
                        }
                        interactionTick++
                        when (ev.key) {
                            Key.DirectionLeft -> {
                                focusedButtonIndex = (focusedButtonIndex + 3) % 4
                                true
                            }
                            Key.DirectionRight -> {
                                focusedButtonIndex = (focusedButtonIndex + 1) % 4
                                true
                            }
                            Key.DirectionUp, Key.DirectionDown -> {
                                controlsVisible = true
                                true
                            }
                            else -> false
                        }
                    } else if (ev.type == KeyEventType.KeyUp &&
                        (ev.key == Key.DirectionCenter || ev.key == Key.Enter || ev.key == Key.NumPadEnter)
                    ) {
                        if (!controlsVisible) {
                            controlsVisible = true
                            interactionTick++
                        } else {
                            interactionTick++
                            when (focusedButtonIndex) {
                                0 -> onEnterPtz()
                                1 -> onToggleMute()
                                2 -> onEnterPip()
                                3 -> onAllCameras()
                            }
                        }
                        true
                    } else {
                        false
                    }
                }
            },
    ) {
        key(cameraId) {
            CameraVideoSurface(
                cameraId = cameraId,
                cameraName = cameraName,
                onSurfaceChanged = onSurfaceChanged,
                onSurfaceDestroyed = onSurfaceDestroyed,
                onSurfaceDetached = onSurfaceDetached,
                modifier = Modifier.fillMaxSize(),
            )
        }

        if (!isInPipMode && !suppressControls) {
            // Subtle directional pulse indicator during PTZ pan/tilt
            val pulse = streamState?.lastPtzPulse
            AnimatedVisibility(
                visible = isPtzMode && pulse != null,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier.align(Alignment.Center),
            ) {
                val icon = when (pulse) {
                    PtzDirection.LEFT -> Icons.AutoMirrored.Rounded.KeyboardArrowLeft
                    PtzDirection.RIGHT -> Icons.AutoMirrored.Rounded.KeyboardArrowRight
                    PtzDirection.UP -> Icons.Rounded.KeyboardArrowUp
                    PtzDirection.DOWN -> Icons.Rounded.KeyboardArrowDown
                    null -> Icons.Rounded.ControlCamera
                }
                Box(
                    modifier = Modifier
                        .size(72.dp)
                        .clip(CircleShape)
                        .background(OledOverlayScrim),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = PureWhite,
                        modifier = Modifier.size(40.dp),
                    )
                }
            }

            // Screen 3: PTZ hint pill matching Google TV reference screenshot
            AnimatedVisibility(
                visible = isPtzMode,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 36.dp),
            ) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(Color(0xB8181D24))
                        .padding(horizontal = 28.dp, vertical = 14.dp)
                        .testTag("ptz_hint_pill"),
                ) {
                    Text(
                        text = stringResource(R.string.ptz_hint),
                        style = MaterialTheme.typography.titleMedium.copy(
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Normal,
                        ),
                        color = PureWhite,
                    )
                }
            }

            // Screen 2: Auto-hiding 4-button circular bottom overlay
            AnimatedVisibility(
                visible = !isPtzMode && controlsVisible,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 28.dp),
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(28.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    CircularTvActionButton(
                        icon = Icons.Rounded.ControlCamera,
                        label = stringResource(R.string.action_camera_view),
                        focused = focusedButtonIndex == 0,
                        testTag = "fs_btn_camera_view",
                        onClick = { focusedButtonIndex = 0; onEnterPtz() },
                    )
                    CircularTvActionButton(
                        icon = if (isMuted) Icons.AutoMirrored.Rounded.VolumeOff else Icons.AutoMirrored.Rounded.VolumeUp,
                        label = if (isMuted) stringResource(R.string.action_unmute) else stringResource(R.string.action_mute),
                        focused = focusedButtonIndex == 1,
                        testTag = "fs_btn_audio",
                        onClick = { focusedButtonIndex = 1; onToggleMute() },
                    )
                    CircularTvActionButton(
                        icon = Icons.Rounded.PictureInPictureAlt,
                        label = stringResource(R.string.action_pip),
                        focused = focusedButtonIndex == 2,
                        testTag = "fs_btn_pip",
                        onClick = { focusedButtonIndex = 2; onEnterPip() },
                    )
                    CircularTvActionButton(
                        icon = Icons.Rounded.GridView,
                        label = stringResource(R.string.action_all_cameras),
                        focused = focusedButtonIndex == 3,
                        testTag = "fs_btn_all_cameras",
                        onClick = { focusedButtonIndex = 3; onAllCameras() },
                    )
                }
            }
        }
    }
}

@Composable
private fun CircularTvActionButton(
    icon: ImageVector,
    label: String,
    focused: Boolean,
    testTag: String,
    onClick: () -> Unit,
) {
    val scale by animateFloatAsState(
        targetValue = if (focused) 1.08f else 1.0f,
        animationSpec = spring(stiffness = 400f, dampingRatio = 0.82f),
        label = "tv_circle_scale",
    )

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier
            .widthIn(min = 96.dp, max = 180.dp)
            .clickable(onClick = onClick)
            .testTag(testTag),
    ) {
        Box(
            modifier = Modifier
                .size(64.dp)
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                }
                .clip(CircleShape)
                .background(if (focused) GoogleTvFocusBlue else OledOverlayScrim),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = PureWhite,
                modifier = Modifier.size(28.dp),
            )
        }
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium.copy(
                fontWeight = if (focused) FontWeight.Medium else FontWeight.Normal,
                fontSize = 14.sp,
            ),
            color = if (focused) CinemaTextPrimary else CinemaTextPrimary.copy(alpha = 0.8f),
            textAlign = TextAlign.Center,
            maxLines = 2,
        )
    }
}
