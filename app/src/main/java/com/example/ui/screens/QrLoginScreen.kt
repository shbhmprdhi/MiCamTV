package com.example.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.security.MicamTrace
import com.example.ui.QrUiState
import com.example.ui.theme.FrostedCardBg
import com.example.ui.theme.GoogleTvFocusBlue
import com.example.ui.theme.JetBrainsMonoFamily
import com.example.ui.theme.PlusJakartaSansFamily
import com.example.ui.theme.PureWhite
import com.example.ui.theme.StepBadgeBg
import com.example.ui.theme.WarmCharcoal
import com.example.ui.theme.WarmCharcoalMuted

@Composable
fun QrLoginScreen(
    qrState: QrUiState,
    onRefreshClick: () -> Unit,
    onBack: () -> Unit,
) {
    BackHandler {
        val t0 = System.nanoTime()
        MicamTrace.section("ui.back") { onBack() }
        val durMs = (System.nanoTime() - t0) / 1_000_000L
        MicamTrace.logBack("QrLogin", "KEYCODE_BACK", consumed = true, durationMs = durMs)
    }

    val refreshFocus = remember { FocusRequester() }
    var refreshFocused by remember { mutableStateOf(false) }

    LaunchedEffect(qrState.expired, qrState.errorMessage) {
        if (qrState.expired || qrState.errorMessage != null) {
            runCatching { refreshFocus.requestFocus() }
        }
    }

    val refreshScale by animateFloatAsState(
        targetValue = if (refreshFocused) 1.05f else 1.0f,
        animationSpec = spring(stiffness = 380f, dampingRatio = 0.85f),
        label = "qr_refresh_scale",
    )

    Box(modifier = Modifier.fillMaxSize()) {
        Image(
            painter = painterResource(id = R.drawable.bg_welcome_minimal),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )

        Surface(
            shape = RoundedCornerShape(28.dp),
            color = FrostedCardBg,
            shadowElevation = 20.dp,
            modifier = Modifier
                .align(Alignment.Center)
                .padding(horizontal = 48.dp, vertical = 27.dp)
                .widthIn(max = 780.dp),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 36.dp, vertical = 32.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(36.dp),
            ) {
                // Left side: Xiaomi returned PNG QR + countdown + Refresh QR button
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(216.dp)
                            .shadow(6.dp, RoundedCornerShape(20.dp), ambientColor = Color.Black.copy(alpha = 0.1f))
                            .clip(RoundedCornerShape(20.dp))
                            .background(PureWhite),
                        contentAlignment = Alignment.Center,
                    ) {
                        when {
                            qrState.loading -> {
                                CircularProgressIndicator(
                                    color = WarmCharcoal,
                                    strokeWidth = 3.dp,
                                    modifier = Modifier.size(36.dp),
                                )
                            }
                            qrState.qrBitmap != null -> {
                                Image(
                                    bitmap = qrState.qrBitmap.asImageBitmap(),
                                    contentDescription = stringResource(R.string.cd_qr_code),
                                    contentScale = ContentScale.Fit,
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .padding(12.dp)
                                        .graphicsLayer { alpha = if (qrState.expired) 0.2f else 1f },
                                )
                                if (qrState.expired) {
                                    Text(
                                        text = stringResource(R.string.qr_expired_message),
                                        style = MaterialTheme.typography.titleMedium,
                                        color = WarmCharcoal,
                                    )
                                }
                            }
                            else -> {
                                Text(
                                    text = qrState.errorMessage ?: stringResource(R.string.qr_expired_message),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = WarmCharcoalMuted,
                                    modifier = Modifier.padding(16.dp),
                                )
                            }
                        }
                    }

                    if (!qrState.expired && qrState.remainingSec > 0 && qrState.qrBitmap != null) {
                        val mins = qrState.remainingSec / 60
                        val secs = qrState.remainingSec % 60
                        Text(
                            text = "%02d:%02d".format(mins, secs),
                            fontFamily = JetBrainsMonoFamily,
                            fontSize = 13.sp,
                            color = WarmCharcoalMuted,
                        )
                    } else if (!qrState.loading) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier
                                .graphicsLayer {
                                    scaleX = refreshScale
                                    scaleY = refreshScale
                                }
                                .clip(RoundedCornerShape(50))
                                .background(if (refreshFocused) GoogleTvFocusBlue else WarmCharcoal)
                                .focusRequester(refreshFocus)
                                .onFocusChanged { refreshFocused = it.isFocused }
                                .onPreviewKeyEvent { ev ->
                                    if (ev.type == KeyEventType.KeyUp &&
                                        (ev.key == Key.DirectionCenter || ev.key == Key.Enter || ev.key == Key.NumPadEnter)
                                    ) {
                                        onRefreshClick()
                                        true
                                    } else {
                                        false
                                    }
                                }
                                .focusable()
                                .clickable(onClick = onRefreshClick)
                                .padding(horizontal = 20.dp, vertical = 10.dp)
                                .testTag("qr_refresh_button"),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Refresh,
                                contentDescription = null,
                                tint = PureWhite,
                                modifier = Modifier.size(18.dp),
                            )
                            Text(
                                text = stringResource(R.string.qr_refresh_button),
                                style = MaterialTheme.typography.labelLarge,
                                color = PureWhite,
                            )
                        }
                    }
                }

                // Right side: Compact numbered sign-in steps
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(18.dp),
                ) {
                    Text(
                        text = stringResource(R.string.qr_login_title),
                        fontFamily = PlusJakartaSansFamily,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 26.sp,
                        color = WarmCharcoal,
                    )

                    QrStepRow(number = "1", text = stringResource(R.string.qr_login_step_1))
                    QrStepRow(number = "2", text = stringResource(R.string.qr_login_step_2))
                    QrStepRow(number = "3", text = stringResource(R.string.qr_login_step_3))

                    if (qrState.errorMessage != null) {
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = qrState.errorMessage,
                            style = MaterialTheme.typography.bodyMedium,
                            color = Color(0xFFB91C1C),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun QrStepRow(number: String, text: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Box(
            modifier = Modifier
                .size(28.dp)
                .clip(CircleShape)
                .background(StepBadgeBg),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = number,
                fontFamily = JetBrainsMonoFamily,
                fontSize = 12.sp,
                color = PureWhite,
            )
        }
        Text(
            text = text,
            style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
            color = WarmCharcoal,
        )
    }
}
