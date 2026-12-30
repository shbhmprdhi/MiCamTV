package com.example.ui.screens

import android.view.Surface
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.SettingsRemote
import androidx.compose.material.icons.rounded.VideocamOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.example.R
import com.example.data.vault.CameraRecord
import com.example.media.CameraStreamUiState
import com.example.media.StreamStatus
import com.example.ui.theme.CinemaTextMuted
import com.example.ui.theme.CinemaTextPrimary
import com.example.ui.theme.GoogleTvFocusBlue
import com.example.ui.theme.JetBrainsMonoFamily
import com.example.ui.theme.LiveGreen
import com.example.ui.theme.OledCanvas
import com.example.ui.theme.OledPillDark
import com.example.ui.theme.OledSurface
import com.example.ui.theme.ReconnectingAmber

/**
 * Asymmetric dual-camera TV Spotlight View.
 * Keys every camera's TextureView stably by cameraId (`key(cam.did)`) and animates
 * swap transitions via GPU-accelerated graphicsLayer so decoders never detach or flicker.
 */
@Composable
fun SpotlightScreen(
    cameras: List<CameraRecord>,
    primaryIndex: Int,
    streamStates: Map<String, CameraStreamUiState>,
    isRefreshing: Boolean,
    loadError: String? = null,
    accessibilityEnabled: Boolean = true,
    onOpenAccessibilitySetup: () -> Unit = {},
    onSwapCameras: () -> Unit,
    onOpenFullscreen: (cameraId: String) -> Unit,
    onOpenUtilityMenu: () -> Unit,
    onSurfaceChanged: (cameraId: String, surface: Surface?) -> Unit,
    onSurfaceDestroyed: ((cameraId: String) -> Unit)? = null,
    onSurfaceDetached: ((cameraId: String, surface: Surface) -> Unit)? = null,
) {
    val spotlightFocus = remember { FocusRequester() }
    val reminderFocus = remember { FocusRequester() }
    val menuFocus = remember { FocusRequester() }
    var spotlightFocused by remember { mutableStateOf(true) }
    var reminderFocused by remember { mutableStateOf(false) }
    var menuFocused by remember { mutableStateOf(false) }

    LaunchedEffect(cameras.size) {
        if (cameras.isNotEmpty()) {
            runCatching { spotlightFocus.requestFocus() }
        } else {
            runCatching { menuFocus.requestFocus() }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(OledCanvas)
            .padding(horizontal = 48.dp, vertical = 27.dp),
    ) {
        if (!accessibilityEnabled) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .zIndex(10f)
                    .widthIn(max = 680.dp)
                    .minimumInteractiveComponentSize()
                    .focusRequester(reminderFocus)
                    .onFocusChanged { reminderFocused = it.isFocused }
                    .onPreviewKeyEvent { ev ->
                        if (ev.type == KeyEventType.KeyDown) {
                            when (ev.key) {
                                Key.DirectionRight -> {
                                    runCatching { menuFocus.requestFocus() }
                                    true
                                }
                                Key.DirectionDown -> {
                                    if (cameras.isNotEmpty()) {
                                        runCatching { spotlightFocus.requestFocus() }
                                        true
                                    } else {
                                        false
                                    }
                                }
                                else -> false
                            }
                        } else if (ev.type == KeyEventType.KeyUp &&
                            (ev.key == Key.DirectionCenter || ev.key == Key.Enter || ev.key == Key.NumPadEnter)
                        ) {
                            onOpenAccessibilitySetup()
                            true
                        } else {
                            false
                        }
                    }
                    .clip(RoundedCornerShape(50))
                    .background(if (reminderFocused) GoogleTvFocusBlue else OledPillDark)
                    .border(
                        width = 1.dp,
                        color = if (reminderFocused) GoogleTvFocusBlue else ReconnectingAmber.copy(alpha = 0.5f),
                        shape = RoundedCornerShape(50),
                    )
                    .focusable()
                    .clickable(onClick = onOpenAccessibilitySetup)
                    .padding(horizontal = 16.dp, vertical = 10.dp)
                    .testTag("accessibility_reminder_pill"),
            ) {
                Icon(
                    imageVector = Icons.Rounded.SettingsRemote,
                    contentDescription = null,
                    tint = if (reminderFocused) Color.White else ReconnectingAmber,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = stringResource(R.string.accessibility_reminder_pill),
                    style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.sp),
                    color = if (reminderFocused) Color.White else CinemaTextPrimary.copy(alpha = 0.92f),
                    maxLines = 1,
                )
            }
        }

        // Subtle top-right escape hatch icon button (accessible via DPAD_UP)
        IconButton(
            onClick = onOpenUtilityMenu,
            modifier = Modifier
                .align(Alignment.TopEnd)
                .zIndex(10f)
                .focusRequester(menuFocus)
                .onFocusChanged { menuFocused = it.isFocused }
                .onPreviewKeyEvent { ev ->
                    if (ev.type == KeyEventType.KeyDown) {
                        when (ev.key) {
                            Key.DirectionDown -> {
                                if (cameras.isNotEmpty()) {
                                    runCatching { spotlightFocus.requestFocus() }
                                    true
                                } else {
                                    false
                                }
                            }
                            Key.DirectionLeft -> {
                                if (!accessibilityEnabled) {
                                    runCatching { reminderFocus.requestFocus() }
                                    true
                                } else {
                                    false
                                }
                            }
                            else -> false
                        }
                    } else {
                        false
                    }
                }
                .clip(CircleShape)
                .background(if (menuFocused) GoogleTvFocusBlue else Color.Transparent)
                .testTag("spotlight_menu_button"),
        ) {
            Icon(
                imageVector = Icons.Rounded.MoreVert,
                contentDescription = stringResource(R.string.cd_options_menu),
                tint = if (menuFocused) Color.White else CinemaTextMuted.copy(alpha = 0.65f),
                modifier = Modifier.size(22.dp),
            )
        }

        if (cameras.isEmpty()) {
            Column(
                modifier = Modifier.align(Alignment.Center),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (isRefreshing) {
                    CircularProgressIndicator(color = GoogleTvFocusBlue, modifier = Modifier.size(36.dp))
                } else {
                    Icon(
                        imageVector = Icons.Rounded.VideocamOff,
                        contentDescription = null,
                        tint = CinemaTextMuted,
                        modifier = Modifier.size(48.dp),
                    )
                    Text(
                        text = stringResource(R.string.empty_cameras_title),
                        style = MaterialTheme.typography.headlineMedium,
                        color = CinemaTextPrimary,
                    )
                    Text(
                        text = loadError ?: stringResource(R.string.empty_cameras_subtitle),
                        style = MaterialTheme.typography.bodyLarge,
                        color = if (loadError != null) ReconnectingAmber else CinemaTextMuted,
                    )
                }
            }
            return@Box
        }

        // Single stable BoxWithConstraints so swapping slots only animates graphicsLayer transforms.
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = if (!accessibilityEnabled && cameras.size < 2) 52.dp else 8.dp)
                .focusRequester(spotlightFocus)
                .onFocusChanged { spotlightFocused = it.isFocused }
                .onPreviewKeyEvent { ev ->
                    if (ev.type == KeyEventType.KeyDown) {
                        when (ev.key) {
                            Key.DirectionLeft, Key.DirectionRight -> {
                                if (cameras.size >= 2) onSwapCameras()
                                true
                            }
                            Key.DirectionUp -> {
                                runCatching {
                                    if (!accessibilityEnabled) reminderFocus.requestFocus() else menuFocus.requestFocus()
                                }
                                true
                            }
                            else -> false
                        }
                    } else if (ev.type == KeyEventType.KeyUp &&
                        (ev.key == Key.DirectionCenter || ev.key == Key.Enter || ev.key == Key.NumPadEnter)
                    ) {
                        val primary = cameras.getOrNull(primaryIndex % cameras.size)
                        if (primary != null) onOpenFullscreen(primary.did)
                        true
                    } else {
                        false
                    }
                }
                .focusable()
                .testTag("spotlight_stage"),
        ) {
            val density = LocalDensity.current
            val totalW = constraints.maxWidth.toFloat()
            val totalH = constraints.maxHeight.toFloat()
            val gapPx = with(density) { 20.dp.toPx() }

            val visibleCameras = cameras.take(2)
            val hasSecondary = visibleCameras.size >= 2

            // Primary slot: ~72% width (or 90% centered if single camera), 16:9 framed
            val primaryW = if (hasSecondary) (totalW - gapPx) * 0.72f else minOf(totalW, totalH * 16f / 9f)
            val primaryH = minOf(totalH, primaryW * 9f / 16f)
            val primaryEffectiveW = primaryH * 16f / 9f
            val primaryX = if (hasSecondary) 0f else (totalW - primaryEffectiveW) / 2f
            val primaryY = (totalH - primaryH) / 2f

            // Secondary slot: ~26% width, vertically centered on right
            val secondaryW = if (hasSecondary) (totalW - gapPx) * 0.28f else 0f
            val secondaryH = secondaryW * 9f / 16f
            val secondaryX = totalW - secondaryW
            val secondaryY = (totalH - secondaryH) / 2f

            visibleCameras.forEachIndexed { idx, cam ->
                key(cam.did) {
                    val isPrimary = idx == (primaryIndex % visibleCameras.size)
                    val targetScale = if (isPrimary) 1f else if (primaryEffectiveW > 0f) secondaryW / primaryEffectiveW else 0.36f
                    val targetTx = if (isPrimary) primaryX else secondaryX
                    val targetTy = if (isPrimary) primaryY else secondaryY
                    val targetAlpha = if (isPrimary) 1f else 0.88f

                    val springSpec = spring<Float>(stiffness = 380f, dampingRatio = 0.86f)
                    val animScale by animateFloatAsState(targetScale, springSpec, label = "cam_scale")
                    val animTx by animateFloatAsState(targetTx, springSpec, label = "cam_tx")
                    val animTy by animateFloatAsState(targetTy, springSpec, label = "cam_ty")
                    val animAlpha by animateFloatAsState(targetAlpha, springSpec, label = "cam_alpha")

                    val slotWdp = with(density) { primaryEffectiveW.toDp() }
                    val slotHdp = with(density) { primaryH.toDp() }
                    val st = streamStates[cam.did] ?: CameraStreamUiState(cam.did, cam.name)

                    Box(
                        modifier = Modifier
                            .zIndex(if (isPrimary) 2f else 1f)
                            .graphicsLayer {
                                transformOrigin = androidx.compose.ui.graphics.TransformOrigin(0f, 0f)
                                translationX = animTx
                                translationY = animTy
                                scaleX = animScale
                                scaleY = animScale
                                alpha = animAlpha
                            }
                            .size(width = slotWdp, height = slotHdp)
                            .clip(RoundedCornerShape(18.dp))
                            .background(OledSurface)
                            .border(
                                width = if (isPrimary && spotlightFocused) 3.dp else 1.dp,
                                color = if (isPrimary && spotlightFocused) GoogleTvFocusBlue else Color.White.copy(alpha = 0.12f),
                                shape = RoundedCornerShape(18.dp),
                            )
                            .clickable {
                                if (isPrimary) onOpenFullscreen(cam.did) else onSwapCameras()
                            },
                    ) {
                        CameraVideoSurface(
                            cameraId = cam.did,
                            cameraName = cam.name,
                            onSurfaceChanged = onSurfaceChanged,
                            onSurfaceDestroyed = onSurfaceDestroyed,
                            onSurfaceDetached = onSurfaceDetached,
                            modifier = Modifier.fillMaxSize(),
                        )

                        // Minimal bottom-left status pill
                        CameraStatusPill(
                            name = cam.name,
                            status = st.status,
                            qualityLabel = st.activeQuality.label,
                            compact = !isPrimary,
                            modifier = Modifier
                                .align(Alignment.BottomStart)
                                .padding(14.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CameraStatusPill(
    name: String,
    status: StreamStatus,
    qualityLabel: String,
    compact: Boolean,
    modifier: Modifier = Modifier,
) {
    val dotColor = when (status) {
        StreamStatus.LIVE -> LiveGreen
        StreamStatus.RECONNECTING, StreamStatus.CONNECTING -> ReconnectingAmber
        else -> CinemaTextMuted
    }
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(50))
            .background(OledPillDark)
            .padding(horizontal = if (compact) 12.dp else 16.dp, vertical = if (compact) 6.dp else 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier
                .size(if (compact) 7.dp else 8.dp)
                .clip(CircleShape)
                .background(dotColor),
        )
        Text(
            text = name,
            style = MaterialTheme.typography.titleMedium.copy(
                fontWeight = FontWeight.Medium,
                fontSize = if (compact) 14.sp else 15.sp,
            ),
            color = CinemaTextPrimary,
        )
        Spacer(modifier = Modifier.height(1.dp))
        Text(
            text = qualityLabel,
            fontFamily = JetBrainsMonoFamily,
            fontSize = if (compact) 11.sp else 12.sp,
            color = CinemaTextPrimary.copy(alpha = 0.85f),
        )
    }
}
