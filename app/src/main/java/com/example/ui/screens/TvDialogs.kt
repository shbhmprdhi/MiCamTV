package com.example.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Logout
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.SettingsRemote
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.example.R
import com.example.ui.UpdateDialogState
import com.example.ui.theme.CinemaTextMuted
import com.example.ui.theme.CinemaTextPrimary
import com.example.ui.theme.ErrorRed
import com.example.ui.theme.GoogleTvFocusBlue
import com.example.ui.theme.OledSurfaceElevated
import com.example.ui.theme.PureWhite
import com.example.ui.theme.ReconnectingAmber

@Composable
fun UtilityMenuDialog(
    showAccessibilitySetup: Boolean = false,
    onOpenAccessibilitySetup: () -> Unit = {},
    onRefreshCameras: () -> Unit,
    onCheckUpdates: () -> Unit,
    onSignOut: () -> Unit,
    onDismiss: () -> Unit,
) {
    val firstFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { firstFocus.requestFocus() } }

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = OledSurfaceElevated,
            tonalElevation = 12.dp,
            modifier = Modifier.widthIn(min = 320.dp, max = 380.dp),
        ) {
            Column(
                modifier = Modifier.padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = stringResource(R.string.menu_title),
                    style = MaterialTheme.typography.titleLarge,
                    color = CinemaTextPrimary,
                    modifier = Modifier.padding(bottom = 6.dp),
                )
                if (showAccessibilitySetup) {
                    TvMenuRow(
                        icon = Icons.Rounded.SettingsRemote,
                        label = stringResource(R.string.menu_enable_remote_buttons),
                        onClick = onOpenAccessibilitySetup,
                        testTag = "menu_enable_remote_buttons",
                        accentColor = ReconnectingAmber,
                        modifier = Modifier.focusRequester(firstFocus),
                    )
                }
                TvMenuRow(
                    icon = Icons.Rounded.Refresh,
                    label = stringResource(R.string.menu_refresh_cameras),
                    onClick = onRefreshCameras,
                    testTag = "menu_refresh_cameras",
                    modifier = if (!showAccessibilitySetup) Modifier.focusRequester(firstFocus) else Modifier,
                )
                TvMenuRow(
                    icon = Icons.Rounded.SystemUpdate,
                    label = stringResource(R.string.menu_check_updates),
                    onClick = onCheckUpdates,
                    testTag = "menu_check_updates",
                )
                TvMenuRow(
                    icon = Icons.AutoMirrored.Rounded.Logout,
                    label = stringResource(R.string.menu_sign_out),
                    onClick = onSignOut,
                    testTag = "menu_sign_out",
                    isDestructive = true,
                )
                Text(
                    text = stringResource(R.string.accessibility_force_stop_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = CinemaTextMuted,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        }
    }
}

@Composable
private fun TvMenuRow(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    testTag: String,
    modifier: Modifier = Modifier,
    isDestructive: Boolean = false,
    accentColor: Color? = null,
) {
    var focused by remember { mutableStateOf(false) }
    val bg = when {
        focused && isDestructive -> ErrorRed
        focused -> GoogleTvFocusBlue
        else -> Color.White.copy(alpha = 0.06f)
    }
    val tint = when {
        focused -> PureWhite
        isDestructive -> ErrorRed
        accentColor != null -> accentColor
        else -> PureWhite
    }

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        modifier = modifier
            .fillMaxWidth()
            .minimumInteractiveComponentSize()
            .clip(RoundedCornerShape(14.dp))
            .background(bg)
            .onFocusChanged { focused = it.isFocused }
            .onPreviewKeyEvent { ev ->
                if (ev.type == KeyEventType.KeyUp &&
                    (ev.key == Key.DirectionCenter || ev.key == Key.Enter || ev.key == Key.NumPadEnter)
                ) {
                    onClick()
                    true
                } else {
                    false
                }
            }
            .focusable()
            .clickable(onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 14.dp)
            .testTag(testTag),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(22.dp),
        )
        Text(
            text = label,
            style = MaterialTheme.typography.titleMedium,
            color = if (focused) PureWhite else if (isDestructive) ErrorRed else PureWhite,
        )
    }
}

@Composable
fun UpdateAvailableDialog(
    state: UpdateDialogState,
    onDownloadAndInstall: () -> Unit,
    onLater: () -> Unit,
    onSkip: () -> Unit,
) {
    val primaryFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { primaryFocus.requestFocus() } }

    Dialog(onDismissRequest = onLater) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = OledSurfaceElevated,
            modifier = Modifier.widthIn(min = 380.dp, max = 480.dp),
        ) {
            Column(
                modifier = Modifier.padding(28.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Text(
                    text = stringResource(R.string.update_title_format, state.manifest.versionName),
                    style = MaterialTheme.typography.titleLarge,
                    color = CinemaTextPrimary,
                )
                if (state.manifest.releaseNotes.isNotBlank()) {
                    Text(
                        text = state.manifest.releaseNotes,
                        style = MaterialTheme.typography.bodyMedium,
                        color = CinemaTextMuted,
                    )
                }
                if (state.downloading) {
                    LinearProgressIndicator(
                        progress = { state.progress },
                        color = GoogleTvFocusBlue,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (state.errorMessage != null) {
                    Text(
                        text = state.errorMessage,
                        style = MaterialTheme.typography.bodyMedium,
                        color = ErrorRed,
                    )
                }
                Spacer(modifier = Modifier.height(4.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    DialogPillButton(
                        text = stringResource(R.string.update_download_install),
                        onClick = onDownloadAndInstall,
                        enabled = !state.downloading,
                        modifier = Modifier.focusRequester(primaryFocus),
                    )
                    DialogPillButton(
                        text = stringResource(R.string.update_later),
                        onClick = onLater,
                    )
                    DialogPillButton(
                        text = stringResource(R.string.update_skip),
                        onClick = onSkip,
                    )
                }
            }
        }
    }
}

@Composable
fun AccessibilitySetupDialog(
    onOpenSettings: () -> Unit,
    onDismiss: () -> Unit,
) {
    val primaryFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { primaryFocus.requestFocus() } }

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = OledSurfaceElevated,
            modifier = Modifier.widthIn(min = 420.dp, max = 520.dp),
        ) {
            Column(
                modifier = Modifier.padding(28.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.SettingsRemote,
                        contentDescription = null,
                        tint = ReconnectingAmber,
                        modifier = Modifier.size(26.dp),
                    )
                    Text(
                        text = stringResource(R.string.accessibility_dialog_title),
                        style = MaterialTheme.typography.titleLarge,
                        color = CinemaTextPrimary,
                    )
                }
                Text(
                    text = stringResource(R.string.accessibility_dialog_subtitle),
                    style = MaterialTheme.typography.bodyMedium,
                    color = CinemaTextMuted,
                )
                Column(
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color.White.copy(alpha = 0.05f))
                        .padding(16.dp),
                ) {
                    AccessibilityStepRow("1", stringResource(R.string.accessibility_step_1))
                    AccessibilityStepRow("2", stringResource(R.string.accessibility_step_2))
                    AccessibilityStepRow("3", stringResource(R.string.accessibility_step_3))
                }
                Text(
                    text = stringResource(R.string.accessibility_legend),
                    style = MaterialTheme.typography.bodySmall,
                    color = CinemaTextMuted,
                )
                Text(
                    text = stringResource(R.string.accessibility_force_stop_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = ReconnectingAmber,
                )
                Spacer(modifier = Modifier.height(2.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    DialogPillButton(
                        text = stringResource(R.string.accessibility_open_settings),
                        onClick = onOpenSettings,
                        modifier = Modifier
                            .focusRequester(primaryFocus)
                            .testTag("accessibility_open_settings_button"),
                    )
                    DialogPillButton(
                        text = stringResource(R.string.accessibility_later),
                        onClick = onDismiss,
                        modifier = Modifier.testTag("accessibility_later_button"),
                    )
                }
            }
        }
    }
}

@Composable
private fun AccessibilityStepRow(number: String, text: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(26.dp)
                .clip(CircleShape)
                .background(GoogleTvFocusBlue.copy(alpha = 0.25f)),
        ) {
            Text(
                text = number,
                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                color = PureWhite,
            )
        }
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = CinemaTextPrimary,
        )
    }
}

@Composable
private fun DialogPillButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    var focused by remember { mutableStateOf(false) }
    Text(
        text = text,
        style = MaterialTheme.typography.labelLarge,
        color = if (enabled) PureWhite else CinemaTextMuted,
        modifier = modifier
            .minimumInteractiveComponentSize()
            .clip(RoundedCornerShape(50))
            .background(if (focused) GoogleTvFocusBlue else Color.White.copy(alpha = 0.1f))
            .onFocusChanged { focused = it.isFocused }
            .onPreviewKeyEvent { ev ->
                if (enabled && ev.type == KeyEventType.KeyUp &&
                    (ev.key == Key.DirectionCenter || ev.key == Key.Enter || ev.key == Key.NumPadEnter)
                ) {
                    onClick()
                    true
                } else {
                    false
                }
            }
            .focusable(enabled)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 12.dp),
    )
}
